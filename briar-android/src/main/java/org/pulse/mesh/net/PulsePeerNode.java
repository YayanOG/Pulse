package org.pulse.mesh.net;

import org.pulse.mesh.community.CommunityCacheStore;
import org.pulse.mesh.community.PrivateNetworkFirewall;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import javax.annotation.Nullable;

import static org.pulse.mesh.net.PulseTunnelProtocol.*;

/**
 * Represents a live connection to a Pulse mesh neighbor over Bluetooth RFCOMM or Wi-Fi Direct.
 * Acts both as a client-side tunnel multiplexer (for outgoing requests) and a blind TCP relay
 * (when sharing internet with other peers, strictly firewalled against private LAN IPs).
 */
public class PulsePeerNode implements Closeable {

	public enum LinkType {
		BLUETOOTH,
		WIFI_DIRECT
	}

	public interface RelayPolicy {
		boolean canRelayNow();
		void recordRelayedBytes(long bytes);
		@Nullable
		TokenBucketRateLimiter getRateLimiter();
		@Nullable
		CommunityCacheStore getCacheStore();
		PrivateNetworkFirewall getFirewall();
		void onDtnBundleReceived(String fromNodeId, byte[] bundle);
		void onWifiUpgradeRequested(PulsePeerNode peer, HelloPayload remoteInfo);
	}

	public interface DisconnectListener {
		void onPeerDisconnected(PulsePeerNode peer);
	}

	private final String peerId;
	private volatile LinkType linkType;
	private volatile InputStream in;
	private volatile OutputStream out;
	private volatile Closeable transportCloseable;
	private volatile HelloPayload remoteHello;
	private final RelayPolicy relayPolicy;
	@Nullable
	private volatile DisconnectListener disconnectListener;

	private final AtomicBoolean closed = new AtomicBoolean(false);
	private final AtomicInteger nextStreamId = new AtomicInteger(1);
	private final Object writeLock = new Object();
	private final ExecutorService executor = Executors.newCachedThreadPool();

	// Outgoing tunnel channels (client side)
	private final Map<Integer, TunnelSocket> clientTunnels = new ConcurrentHashMap<>();
	// Incoming relay sockets (bridge/server side)
	private final Map<Integer, Socket> relaySockets = new ConcurrentHashMap<>();
	// Pending cache lookups
	private final Map<Integer, CompletableFuture<byte[]>> cacheLookups = new ConcurrentHashMap<>();

	// Telemetry for weighted RAID scheduling
	private final AtomicLong ewmaThroughputBps = new AtomicLong(250_000L);
	private final AtomicLong rttMs = new AtomicLong(80L);
	private final AtomicLong bytesTransferred = new AtomicLong(0L);
	private final AtomicLong windowBytes = new AtomicLong(0L);
	private volatile long windowStartMs = System.currentTimeMillis();
	private volatile long lastPingSentMs = 0L;

	public PulsePeerNode(String peerId, LinkType linkType,
			InputStream in, OutputStream out, Closeable transportCloseable,
			HelloPayload remoteHello, RelayPolicy relayPolicy) {
		this.peerId = peerId;
		this.linkType = linkType;
		this.in = in;
		this.out = out;
		this.transportCloseable = transportCloseable;
		this.remoteHello = remoteHello;
		this.relayPolicy = relayPolicy;
		if (linkType == LinkType.WIFI_DIRECT) {
			this.ewmaThroughputBps.set(8_000_000L);
			this.rttMs.set(18L);
		}
	}

	public void setDisconnectListener(@Nullable DisconnectListener listener) {
		this.disconnectListener = listener;
	}

	public void startReaderLoop() {
		executor.execute(() -> {
			try {
				while (!closed.get()) {
					Frame frame = readFrame(in);
					handleFrame(frame);
				}
			} catch (IOException ignored) {
			} finally {
				close();
			}
		});
	}

	public void upgradeTransport(LinkType newLinkType, InputStream newIn,
			OutputStream newOut, Closeable newCloseable) {
		Closeable old = this.transportCloseable;
		this.linkType = newLinkType;
		this.in = newIn;
		this.out = newOut;
		this.transportCloseable = newCloseable;
		if (newLinkType == LinkType.WIFI_DIRECT) {
			this.ewmaThroughputBps.set(Math.max(this.ewmaThroughputBps.get(), 8_000_000L));
			this.rttMs.set(15L);
		}
		try {
			if (old != null && old != newCloseable) old.close();
		} catch (IOException ignored) {
		}
		startReaderLoop();
	}

	private void handleFrame(Frame frame) {
		switch (frame.type) {
			case FRAME_HELLO:
			case FRAME_HELLO_ACK:
				try {
					HelloPayload hp = HelloPayload.decode(frame.payload);
					this.remoteHello = hp;
					if ((hp.nodeFlags & FLAG_WIFI_DIRECT_READY) != 0 && hp.wifiDirectPort > 0) {
						relayPolicy.onWifiUpgradeRequested(this, hp);
					}
				} catch (IOException ignored) {
				}
				break;

			case FRAME_TUNNEL_CONNECT:
				handleIncomingTunnelConnect(frame.streamId, frame.payload);
				break;

			case FRAME_TUNNEL_CONNECTED:
				TunnelSocket ts = clientTunnels.get(frame.streamId);
				if (ts != null) {
					boolean ok = frame.payload.length > 0 && frame.payload[0] == 1;
					String msg = frame.payload.length > 1
							? new String(frame.payload, 1, frame.payload.length - 1, StandardCharsets.UTF_8)
							: "";
					ts.onConnectResult(ok, msg);
				}
				break;

			case FRAME_TUNNEL_DATA:
				TunnelSocket clientTs = clientTunnels.get(frame.streamId);
				if (clientTs != null) {
					clientTs.pushIncomingData(frame.payload);
					recordTransferSample(frame.payload.length);
				} else {
					Socket relaySock = relaySockets.get(frame.streamId);
					if (relaySock != null) {
						try {
							relayPolicy.recordRelayedBytes(frame.payload.length);
							relaySock.getOutputStream().write(frame.payload);
							relaySock.getOutputStream().flush();
						} catch (IOException e) {
							closeRelaySocket(frame.streamId);
						}
					}
				}
				break;

			case FRAME_TUNNEL_CLOSE:
				TunnelSocket c = clientTunnels.remove(frame.streamId);
				if (c != null) {
					c.onRemoteClosed();
				}
				closeRelaySocket(frame.streamId);
				break;

			case FRAME_CACHE_LOOKUP:
				handleCacheLookup(frame.streamId, frame.payload);
				break;

			case FRAME_CACHE_DATA:
				CompletableFuture<byte[]> fut = cacheLookups.remove(frame.streamId);
				if (fut != null) {
					fut.complete(frame.payload.length > 0 ? frame.payload : null);
				}
				break;

			case FRAME_DTN_BUNDLE:
				relayPolicy.onDtnBundleReceived(peerId, frame.payload);
				sendFrameSafe(FRAME_DTN_ACK, frame.streamId, new byte[0]);
				break;

			case FRAME_PING:
				sendFrameSafe(FRAME_PONG, frame.streamId, frame.payload);
				break;

			case FRAME_PONG:
				if (lastPingSentMs > 0) {
					long delta = Math.max(5L, System.currentTimeMillis() - lastPingSentMs);
					rttMs.set((rttMs.get() * 3 + delta) / 4);
				}
				break;

			case FRAME_WIFI_UPGRADE:
				try {
					HelloPayload hp = HelloPayload.decode(frame.payload);
					relayPolicy.onWifiUpgradeRequested(this, hp);
				} catch (IOException ignored) {
				}
				break;
		}
	}

	private void handleIncomingTunnelConnect(int streamId, byte[] payload) {
		executor.execute(() -> {
			if (!relayPolicy.canRelayNow()) {
				sendConnectResult(streamId, false, "Relay policy disabled or daily quota reached");
				return;
			}
			try {
				ByteBuffer buf = ByteBuffer.wrap(payload);
				int hostLen = buf.getShort() & 0xFFFF;
				byte[] hb = new byte[hostLen];
				buf.get(hb);
				String host = new String(hb, StandardCharsets.UTF_8);
				int port = buf.getInt();

				Socket socket = relayPolicy.getFirewall().resolveAndConnect(host, port, 12_000);
				socket.setSoTimeout(30_000);
				relaySockets.put(streamId, socket);
				sendConnectResult(streamId, true, "OK");

				InputStream sockIn = socket.getInputStream();
				byte[] readBuf = new byte[32_768];
				while (!closed.get() && !socket.isClosed()) {
					int n = sockIn.read(readBuf);
					if (n == -1) break;
					if (!relayPolicy.canRelayNow()) break;
					TokenBucketRateLimiter limiter = relayPolicy.getRateLimiter();
					if (limiter != null) limiter.acquire(n);
					relayPolicy.recordRelayedBytes(n);
					byte[] chunk = new byte[n];
					System.arraycopy(readBuf, 0, chunk, 0, n);
					sendFrame(FRAME_TUNNEL_DATA, streamId, chunk);
				}
			} catch (Exception e) {
				sendConnectResult(streamId, false, e.getMessage());
			} finally {
				closeRelaySocket(streamId);
				sendFrameSafe(FRAME_TUNNEL_CLOSE, streamId, new byte[0]);
			}
		});
	}

	private void handleCacheLookup(int streamId, byte[] payload) {
		executor.execute(() -> {
			CommunityCacheStore cache = relayPolicy.getCacheStore();
			if (cache == null || !relayPolicy.canRelayNow()) {
				sendFrameSafe(FRAME_CACHE_DATA, streamId, new byte[0]);
				return;
			}
			String key = new String(payload, StandardCharsets.UTF_8);
			byte[] hit = cache.get(key);
			if (hit != null && hit.length <= MAX_PAYLOAD_BYTES) {
				relayPolicy.recordRelayedBytes(hit.length);
				sendFrameSafe(FRAME_CACHE_DATA, streamId, hit);
			} else {
				sendFrameSafe(FRAME_CACHE_DATA, streamId, new byte[0]);
			}
		});
	}

	private void sendConnectResult(int streamId, boolean ok, @Nullable String msg) {
		byte[] msgBytes = msg == null ? new byte[0] : msg.getBytes(StandardCharsets.UTF_8);
		byte[] outBuf = new byte[1 + msgBytes.length];
		outBuf[0] = (byte) (ok ? 1 : 0);
		System.arraycopy(msgBytes, 0, outBuf, 1, msgBytes.length);
		sendFrameSafe(FRAME_TUNNEL_CONNECTED, streamId, outBuf);
	}

	private void closeRelaySocket(int streamId) {
		Socket s = relaySockets.remove(streamId);
		if (s != null) {
			try {
				s.close();
			} catch (IOException ignored) {
			}
		}
	}

	public Socket createUnconnectedBlindTunnelSocket() throws IOException {
		if (closed.get()) throw new IOException("Peer disconnected");
		int streamId = nextStreamId.getAndIncrement();
		TunnelSocket ts = new TunnelSocket(streamId);
		clientTunnels.put(streamId, ts);
		return ts;
	}

	public Socket openBlindTunnelSocket(String host, int port, int timeoutMs) throws IOException {
		if (closed.get()) throw new IOException("Peer disconnected");
		int streamId = nextStreamId.getAndIncrement();
		TunnelSocket ts = new TunnelSocket(streamId);
		clientTunnels.put(streamId, ts);
		try {
			sendFrame(FRAME_TUNNEL_CONNECT, streamId, encodeConnectRequest(host, port));
			ts.awaitConnected(timeoutMs);
			return ts;
		} catch (IOException e) {
			clientTunnels.remove(streamId);
			ts.close();
			throw e;
		}
	}

	@Nullable
	public byte[] lookupRemoteCache(String cacheKey, int timeoutMs) {
		if (closed.get() || !isCommunityGateway()) return null;
		int streamId = nextStreamId.getAndIncrement();
		CompletableFuture<byte[]> fut = new CompletableFuture<>();
		cacheLookups.put(streamId, fut);
		sendFrameSafe(FRAME_CACHE_LOOKUP, streamId, cacheKey.getBytes(StandardCharsets.UTF_8));
		try {
			return fut.get(timeoutMs, TimeUnit.MILLISECONDS);
		} catch (Exception e) {
			cacheLookups.remove(streamId);
			return null;
		}
	}

	public boolean sendDtnBundle(byte[] bundle) {
		if (closed.get()) return false;
		int streamId = nextStreamId.getAndIncrement();
		try {
			sendFrame(FRAME_DTN_BUNDLE, streamId, bundle);
			return true;
		} catch (IOException e) {
			return false;
		}
	}

	public void sendPing() {
		lastPingSentMs = System.currentTimeMillis();
		sendFrameSafe(FRAME_PING, 0, new byte[]{1});
	}

	public void sendFrame(byte type, int streamId, byte[] payload) throws IOException {
		if (closed.get()) throw new IOException("Peer closed");
		synchronized (writeLock) {
			writeFrame(out, type, streamId, payload);
		}
	}

	public void sendFrameSafe(byte type, int streamId, byte[] payload) {
		try {
			sendFrame(type, streamId, payload);
		} catch (IOException ignored) {
		}
	}

	public void recordTransferSample(long bytes, long durationMs) {
		bytesTransferred.addAndGet(bytes);
		if (durationMs > 0 && bytes > 0) {
			long bps = (bytes * 8_000L) / durationMs;
			long prev = ewmaThroughputBps.get();
			ewmaThroughputBps.set((prev * 3 + bps) / 4);
		}
	}

	private void recordTransferSample(int bytes) {
		bytesTransferred.addAndGet(bytes);
		long wb = windowBytes.addAndGet(bytes);
		long now = System.currentTimeMillis();
		long elapsed = now - windowStartMs;
		if (elapsed >= 1_000L && wb > 0) {
			windowStartMs = now;
			windowBytes.set(0L);
			long bps = (wb * 8_000L) / elapsed;
			long prev = ewmaThroughputBps.get();
			ewmaThroughputBps.set((prev * 2 + bps * 2) / 4);
		}
	}

	public long getBytesTransferred() {
		return bytesTransferred.get();
	}

	public String getPeerId() {
		return peerId;
	}

	public LinkType getLinkType() {
		return linkType;
	}

	public HelloPayload getRemoteHello() {
		return remoteHello;
	}

	public boolean hasInternetUplink() {
		return (remoteHello.nodeFlags & FLAG_INTERNET_UPLINK) != 0;
	}

	public boolean isCommunityGateway() {
		return (remoteHello.nodeFlags & NODE_TYPE_COMMUNITY_GATEWAY) != 0;
	}

	public long getEwmaThroughputBps() {
		return ewmaThroughputBps.get();
	}

	public long getRttMs() {
		return rttMs.get();
	}

	public boolean isConnected() {
		return !closed.get();
	}

	@Override
	public void close() {
		if (!closed.compareAndSet(false, true)) return;
		for (TunnelSocket ts : clientTunnels.values()) {
			ts.onRemoteClosed();
		}
		clientTunnels.clear();
		for (Socket s : relaySockets.values()) {
			try {
				s.close();
			} catch (IOException ignored) {
			}
		}
		relaySockets.clear();
		for (CompletableFuture<byte[]> fut : cacheLookups.values()) {
			fut.complete(null);
		}
		cacheLookups.clear();
		try {
			if (transportCloseable != null) transportCloseable.close();
		} catch (IOException ignored) {
		}
		executor.shutdownNow();
		DisconnectListener dl = disconnectListener;
		if (dl != null) dl.onPeerDisconnected(this);
	}

	/**
	 * Virtual {@link Socket} multiplexed over a {@link PulsePeerNode} blind tunnel.
	 * Client-side TLS wraps this socket directly so relay nodes never decrypt HTTPS traffic.
	 */
	private final class TunnelSocket extends Socket {
		private final int streamId;
		private final CompletableFuture<Boolean> connectFuture = new CompletableFuture<>();
		private final PipedOutputStream pipeOut = new PipedOutputStream();
		private final PipedInputStream pipeIn;
		private final AtomicBoolean sockClosed = new AtomicBoolean(false);
		private final BlockingQueue<byte[]> incomingQueue = new LinkedBlockingQueue<>();

		TunnelSocket(int streamId) throws IOException {
			this.streamId = streamId;
			this.pipeIn = new PipedInputStream(pipeOut, 131_072);
			executor.execute(() -> {
				try {
					while (!sockClosed.get()) {
						byte[] data = incomingQueue.take();
						if (data.length == 0) break;
						pipeOut.write(data);
						pipeOut.flush();
					}
				} catch (Exception ignored) {
				} finally {
					try {
						pipeOut.close();
					} catch (IOException ignored) {
					}
				}
			});
		}

		void onConnectResult(boolean ok, String reason) {
			if (ok) {
				connectFuture.complete(true);
			} else {
				connectFuture.completeExceptionally(new IOException("Relay connect failed: " + reason));
			}
		}

		void awaitConnected(int timeoutMs) throws IOException {
			try {
				connectFuture.get(timeoutMs, TimeUnit.MILLISECONDS);
			} catch (Exception e) {
				throw new IOException("Tunnel connect timed out or failed", e);
			}
		}

		void pushIncomingData(byte[] data) {
			if (!sockClosed.get() && data.length > 0) {
				incomingQueue.offer(data);
			}
		}

		void onRemoteClosed() {
			if (sockClosed.compareAndSet(false, true)) {
				connectFuture.completeExceptionally(new IOException("Remote tunnel closed"));
				incomingQueue.offer(new byte[0]);
				try {
					pipeOut.close();
				} catch (IOException ignored) {
				}
			}
		}

		@Override
		public InputStream getInputStream() {
			return pipeIn;
		}

		@Override
		public OutputStream getOutputStream() {
			return new OutputStream() {
				@Override
				public void write(int b) throws IOException {
					write(new byte[]{(byte) b}, 0, 1);
				}

				@Override
				public void write(byte[] b, int off, int len) throws IOException {
					if (sockClosed.get()) throw new IOException("Tunnel socket closed");
					int pos = off;
					int remaining = len;
					while (remaining > 0) {
						int slice = Math.min(remaining, 32_768);
						byte[] buf = new byte[slice];
						System.arraycopy(b, pos, buf, 0, slice);
						sendFrame(FRAME_TUNNEL_DATA, streamId, buf);
						pos += slice;
						remaining -= slice;
					}
				}
			};
		}

		@Override
		public void connect(SocketAddress endpoint, int timeout) throws IOException {
			if (!(endpoint instanceof java.net.InetSocketAddress)) {
				throw new IOException("Unsupported SocketAddress: " + endpoint);
			}
			java.net.InetSocketAddress isa = (java.net.InetSocketAddress) endpoint;
			String host = isa.getHostString();
			int port = isa.getPort();
			int waitMs = timeout > 0 ? timeout : 12_000;
			try {
				sendFrame(FRAME_TUNNEL_CONNECT, streamId, encodeConnectRequest(host, port));
				awaitConnected(waitMs);
			} catch (IOException e) {
				clientTunnels.remove(streamId);
				close();
				throw e;
			}
		}

		@Override
		public InetAddress getInetAddress() {
			return InetAddress.getLoopbackAddress();
		}

		@Override
		public boolean isConnected() {
			return !sockClosed.get();
		}

		@Override
		public boolean isClosed() {
			return sockClosed.get();
		}

		@Override
		public void close() {
			if (sockClosed.compareAndSet(false, true)) {
				clientTunnels.remove(streamId);
				incomingQueue.offer(new byte[0]);
				try {
					pipeOut.close();
				} catch (IOException ignored) {
				}
				try {
					pipeIn.close();
				} catch (IOException ignored) {
				}
				sendFrameSafe(FRAME_TUNNEL_CLOSE, streamId, new byte[0]);
			}
		}
	}
}
