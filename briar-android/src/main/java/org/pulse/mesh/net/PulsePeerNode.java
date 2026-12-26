package org.pulse.mesh.net;

import org.pulse.mesh.community.CommunityCacheStore;
import org.pulse.mesh.community.PrivateNetworkFirewall;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

import javax.annotation.Nullable;

import static org.pulse.mesh.net.PulseTunnelProtocol.*;

/**
 * Persistent multiplexed connection to a Pulse mesh neighbor over Bluetooth Classic EDR,
 * BLE L2CAP CoC, or Wi-Fi Direct Turbo.
 *
 * Features:
 * - 64 KB buffered binary framing + optional Deflate payload compression
 * - Priority writer loop (voice/control frames preempt bulk data)
 * - Per-stream 256 KB sliding-window flow control (FRAME_WINDOW_UPDATE)
 * - Non-blocking async internet relay sockets (prevents head-of-line stalls)
 * - Seamless transport upgrade (BLE -> Classic EDR / Wi-Fi Direct) without closing streams
 */
public class PulsePeerNode implements Closeable {

	public enum LinkType {
		BLUETOOTH,
		BLUETOOTH_CLASSIC,
		BLUETOOTH_BLE,
		WIFI_LAN,
		WIFI_DIRECT;

		public boolean isBluetooth() {
			return this == BLUETOOTH || this == BLUETOOTH_CLASSIC || this == BLUETOOTH_BLE;
		}

		public boolean isWifi() {
			return this == WIFI_DIRECT || this == WIFI_LAN;
		}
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

		default boolean isTunnelCompressionEnabled() {
			return true;
		}

		default boolean canPeerRelay(PulsePeerNode peer) {
			return canRelayNow();
		}

		default int getMaxRelayStreamsPerPeer() {
			return 10;
		}

		@Nullable
		default TokenBucketRateLimiter getPeerRateLimiter(String peerId) {
			return null;
		}

		default void recordPeerRelayedBytes(String peerId, long bytes) {
			recordRelayedBytes(bytes);
		}

		default void onPeerRelaySessionOpened(String peerId) {
		}

		default void onPeerRelaySessionClosed(String peerId, int remainingStreams) {
		}

		default void onVoiceSignalFrame(PulsePeerNode peer, int streamId, byte[] payload) {
		}

		default void onVoiceOpusFrame(PulsePeerNode peer, int streamId, byte[] payload) {
		}

		default void onVoiceOpusLiveFrame(PulsePeerNode peer, int streamId, byte[] payload) {
		}

		default void onMediaChunkFrame(PulsePeerNode peer, int streamId, byte[] payload) {
		}

		default boolean canAcceptBrambleBridgeTunnel(String uuid) {
			return false;
		}

		@Nullable
		default String getBrambleBridgeRejectionReason(String uuid) {
			return canAcceptBrambleBridgeTunnel(uuid)
					? null : "No matching local Bramble UUID";
		}

		default boolean onBrambleBridgeTunnel(PulsePeerNode peer, String uuid, TunnelSocket socket) {
			return false;
		}

		default boolean canAcceptDirectBrambleBridge(PulsePeerNode peer) {
			return false;
		}

		default boolean onDirectBrambleBridgeTunnel(PulsePeerNode peer, TunnelSocket socket) {
			return false;
		}
	}

	public static final String BRAMBLE_BRIDGE_HOST_PREFIX = "__pulse_bramble__:";
	public static final String BRAMBLE_BRIDGE_DIRECT_HOST = "__pulse_bramble_direct__";

	public interface DisconnectListener {
		void onPeerDisconnected(PulsePeerNode peer);
	}

	private static final int IO_BUFFER_BYTES = 65_536;
	private static final int STREAM_WINDOW_BYTES = 262_144;
	private static final int WINDOW_UPDATE_THRESHOLD = 65_536;
	private static final int RELAY_SO_TIMEOUT_MS = 120_000;
	private static final byte[] EOF_SENTINEL = new byte[0];

	private final String peerId;
	private volatile LinkType linkType;
	private volatile BufferedInputStream in;
	private volatile BufferedOutputStream out;
	private volatile Closeable transportCloseable;
	private volatile HelloPayload remoteHello;
	private volatile boolean identityVerified = false;
	private volatile String verifiedAuthorHex = "";
	@Nullable
	private volatile byte[] linkVoiceSessionKey = null;
	private final RelayPolicy relayPolicy;
	private final CopyOnWriteArrayList<DisconnectListener> disconnectListeners =
			new CopyOnWriteArrayList<>();

	private final AtomicBoolean closed = new AtomicBoolean(false);
	private final AtomicInteger nextStreamId = new AtomicInteger(1);
	private final AtomicInteger readerGeneration = new AtomicInteger(0);
	private final AtomicInteger writerGeneration = new AtomicInteger(0);
	private final AtomicBoolean writerStarted = new AtomicBoolean(false);
	private final Object outputStreamLock = new Object();

	// Bounded executor for reader/relay workers (never uses CallerRunsPolicy on PulsePeerReader)
	private final ExecutorService executor = new ThreadPoolExecutor(
			4, 128, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(),
			r -> {
				Thread t = new Thread(r, "PulsePeerWorker");
				t.setDaemon(true);
				return t;
			},
			new ThreadPoolExecutor.AbortPolicy());

	// Priority writer queues (control preempts voice; voice preempts bulk tunnel data)
	private final ReentrantLock writerLock = new ReentrantLock();
	private final Condition writerHasWork = writerLock.newCondition();
	private final BlockingQueue<byte[]> controlQueue = new LinkedBlockingQueue<>(1024);
	private final BlockingQueue<byte[]> highPriorityQueue = new LinkedBlockingQueue<>(512);
	private final BlockingQueue<byte[]> bulkQueue = new LinkedBlockingQueue<>(512);
	private final AtomicBoolean drainingTransport = new AtomicBoolean(false);
	@Nullable
	private volatile CompletableFuture<Boolean> drainAckFuture = null;

	// Outgoing tunnel channels (client side)
	private final Map<Integer, TunnelSocket> clientTunnels = new ConcurrentHashMap<>();
	// Incoming Bramble-over-PulseMesh bridge tunnels
	private final Map<Integer, TunnelSocket> incomingBridgeTunnels = new ConcurrentHashMap<>();
	// Incoming relay sessions (gateway/server side)
	private final Map<Integer, RelaySession> relaySessions = new ConcurrentHashMap<>();
	// Pending cache lookups
	private final Map<Integer, CompletableFuture<byte[]>> cacheLookups = new ConcurrentHashMap<>();

	// Telemetry & liveness
	private final AtomicLong ewmaThroughputBps = new AtomicLong(250_000L);
	private final AtomicLong rttMs = new AtomicLong(80L);
	private final AtomicLong bytesTransferred = new AtomicLong(0L);
	private final AtomicLong windowBytes = new AtomicLong(0L);
	private volatile long windowStartMs = System.currentTimeMillis();
	private volatile long lastPingSentMs = 0L;
	private volatile long lastFrameReceivedMs = System.currentTimeMillis();
	private final AtomicInteger missedPongs = new AtomicInteger(0);

	public PulsePeerNode(String peerId, LinkType linkType,
			InputStream in, OutputStream out, Closeable transportCloseable,
			HelloPayload remoteHello, RelayPolicy relayPolicy) {
		this.peerId = peerId;
		this.linkType = linkType;
		this.in = wrapInput(in);
		this.out = wrapOutput(out);
		this.transportCloseable = transportCloseable;
		this.remoteHello = remoteHello;
		this.relayPolicy = relayPolicy;
		applyInitialLinkTelemetry(linkType);
	}

	private static BufferedInputStream wrapInput(InputStream raw) {
		return raw instanceof BufferedInputStream
				? (BufferedInputStream) raw
				: new BufferedInputStream(raw, IO_BUFFER_BYTES);
	}

	private static BufferedOutputStream wrapOutput(OutputStream raw) {
		return raw instanceof BufferedOutputStream
				? (BufferedOutputStream) raw
				: new BufferedOutputStream(raw, IO_BUFFER_BYTES);
	}

	private void applyInitialLinkTelemetry(LinkType type) {
		if (type == LinkType.WIFI_DIRECT || type == LinkType.WIFI_LAN) {
			this.ewmaThroughputBps.set(Math.max(this.ewmaThroughputBps.get(), 8_000_000L));
			this.rttMs.set(18L);
		} else if (type == LinkType.BLUETOOTH_CLASSIC) {
			this.ewmaThroughputBps.set(Math.max(this.ewmaThroughputBps.get(), 1_600_000L));
			this.rttMs.set(35L);
		} else {
			this.ewmaThroughputBps.set(Math.max(this.ewmaThroughputBps.get(), 250_000L));
			this.rttMs.set(70L);
		}
	}

	public void setDisconnectListener(@Nullable DisconnectListener listener) {
		disconnectListeners.clear();
		if (listener != null) {
			disconnectListeners.addIfAbsent(listener);
		}
	}

	public void addDisconnectListener(DisconnectListener listener) {
		if (listener != null) {
			disconnectListeners.addIfAbsent(listener);
		}
	}

	public void startReaderLoop() {
		startWriterLoopIfNeeded();
		final int gen = readerGeneration.incrementAndGet();
		final BufferedInputStream currentIn = this.in;
		Thread reader = new Thread(() -> {
			try {
				while (!closed.get()) {
					Frame frame = readFrame(currentIn);
					handleFrame(frame);
				}
			} catch (IOException ignored) {
			} finally {
				if (gen == readerGeneration.get()) {
					close();
				}
			}
		}, "PulsePeerReader-" + peerId + "-" + gen);
		reader.setDaemon(true);
		reader.start();
	}

	private void startWriterLoopIfNeeded() {
		if (!writerStarted.compareAndSet(false, true)) return;
		Thread writer = new Thread(() -> {
			while (!closed.get()) {
				int gen = writerGeneration.get();
				try {
					byte[] packet = pollNextOutgoingPacket();
					if (packet == null) continue;
					synchronized (outputStreamLock) {
						if (gen != writerGeneration.get()) {
							gen = writerGeneration.get();
						}
						BufferedOutputStream currentOut = out;
						currentOut.write(packet);
						// Batch consecutive queued packets before flushing to minimize BT radio wakeups
						int batched = 0;
						while (batched < 8 && !closed.get() && !drainingTransport.get()) {
							byte[] next = controlQueue.poll();
							if (next == null) next = highPriorityQueue.poll();
							if (next == null) next = bulkQueue.poll();
							if (next == null) break;
							currentOut.write(next);
							batched++;
						}
						currentOut.flush();
					}
				} catch (IOException e) {
					if (gen == writerGeneration.get() && !drainingTransport.get()) {
						close();
						break;
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				}
			}
		}, "PulsePeerWriter-" + peerId);
		writer.setDaemon(true);
		writer.start();
	}

	@Nullable
	private byte[] pollNextOutgoingPacket() throws InterruptedException {
		if (!drainingTransport.get()) {
			byte[] p = controlQueue.poll();
			if (p != null) return p;
			p = highPriorityQueue.poll();
			if (p != null) return p;
			p = bulkQueue.poll();
			if (p != null) return p;
		}

		writerLock.lock();
		try {
			while (!closed.get()) {
				if (!drainingTransport.get()) {
					byte[] p = controlQueue.poll();
					if (p != null) return p;
					p = highPriorityQueue.poll();
					if (p != null) return p;
					p = bulkQueue.poll();
					if (p != null) return p;
				}
				writerHasWork.await(200, TimeUnit.MILLISECONDS);
			}
			return null;
		} finally {
			writerLock.unlock();
		}
	}

	public synchronized void upgradeTransport(LinkType newLinkType, InputStream newIn,
			OutputStream newOut, Closeable newCloseable) {
		if (closed.get()) return;
		Closeable old = this.transportCloseable;
		CompletableFuture<Boolean> ackFut = new CompletableFuture<>();
		drainAckFuture = ackFut;
		drainingTransport.set(true);
		boolean drainAcked = false;
		try {
			synchronized (outputStreamLock) {
				try {
					this.out.flush();
					writeFrame(this.out, FRAME_TRANSPORT_DRAIN, 0, new byte[0], true);
				} catch (IOException ignored) {
					ackFut.complete(false);
				}
			}
			try {
				Boolean ok = ackFut.get(400, TimeUnit.MILLISECONDS);
				drainAcked = Boolean.TRUE.equals(ok);
			} catch (Exception ignored) {
			}

			// Advance reader & writer generations BEFORE closing old socket so neither loop kills the upgraded peer
			readerGeneration.incrementAndGet();
			writerGeneration.incrementAndGet();
			synchronized (outputStreamLock) {
				this.linkType = newLinkType;
				this.in = wrapInput(newIn);
				this.out = wrapOutput(newOut);
				this.transportCloseable = newCloseable;
			}
			applyInitialLinkTelemetry(newLinkType);
			startReaderLoop();
		} finally {
			drainAckFuture = null;
			drainingTransport.set(false);
			writerLock.lock();
			try {
				writerHasWork.signalAll();
			} finally {
				writerLock.unlock();
			}
		}
		if (old != null && old != newCloseable) {
			long closeDelayMs = drainAcked ? 500L : 1_000L;
			Thread closer = new Thread(() -> {
				try {
					Thread.sleep(closeDelayMs);
				} catch (InterruptedException ignored) {
					Thread.currentThread().interrupt();
				}
				try {
					old.close();
				} catch (IOException ignored) {
				}
			}, "PulseOldTransportClose");
			closer.setDaemon(true);
			closer.start();
		}
	}

	private void handleFrame(Frame frame) {
		lastFrameReceivedMs = System.currentTimeMillis();
		missedPongs.set(0);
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
				deliverTunnelData(frame.streamId, frame.payload);
				break;

			case FRAME_TUNNEL_DATA_COMPRESSED:
				try {
					byte[] raw = decompressPayload(frame.payload);
					deliverTunnelData(frame.streamId, raw);
				} catch (IOException e) {
					closeStreamBothSides(frame.streamId);
				}
				break;

			case FRAME_WINDOW_UPDATE:
				try {
					int credit = decodeWindowUpdate(frame.payload);
					if (credit > 0) {
						TunnelSocket cts = clientTunnels.get(frame.streamId);
						if (cts != null) cts.addSendCredit(credit);
						TunnelSocket bts = incomingBridgeTunnels.get(frame.streamId);
						if (bts != null) bts.addSendCredit(credit);
						RelaySession rs = relaySessions.get(frame.streamId);
						if (rs != null) rs.addSendCredit(credit);
					}
				} catch (IOException ignored) {
				}
				break;

			case FRAME_TUNNEL_CLOSE:
				TunnelSocket c = clientTunnels.remove(frame.streamId);
				if (c != null) {
					c.onRemoteClosed();
				}
				TunnelSocket b = incomingBridgeTunnels.remove(frame.streamId);
				if (b != null) {
					b.onRemoteClosed();
				}
				closeRelaySession(frame.streamId);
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

			case FRAME_VOICE_SIGNAL:
				relayPolicy.onVoiceSignalFrame(this, frame.streamId, frame.payload);
				break;

			case FRAME_VOICE_OPUS:
				relayPolicy.onVoiceOpusFrame(this, frame.streamId, frame.payload);
				break;

			case FRAME_VOICE_OPUS_LIVE:
				relayPolicy.onVoiceOpusLiveFrame(this, frame.streamId, frame.payload);
				break;

			case FRAME_MEDIA_CHUNK:
				relayPolicy.onMediaChunkFrame(this, frame.streamId, frame.payload);
				break;

			case FRAME_TRANSPORT_DRAIN:
				synchronized (outputStreamLock) {
					try {
						writeFrame(this.out, FRAME_TRANSPORT_DRAIN_ACK, frame.streamId, frame.payload, true);
					} catch (IOException ignored) {
					}
				}
				break;

			case FRAME_TRANSPORT_DRAIN_ACK:
				CompletableFuture<Boolean> ack = drainAckFuture;
				if (ack != null) {
					ack.complete(true);
				}
				break;
		}
	}

	private void deliverTunnelData(int streamId, byte[] data) {
		TunnelSocket clientTs = clientTunnels.get(streamId);
		if (clientTs != null) {
			clientTs.pushIncomingData(data);
			recordTransferSample(data.length);
		} else {
			TunnelSocket bridgeTs = incomingBridgeTunnels.get(streamId);
			if (bridgeTs != null) {
				bridgeTs.pushIncomingData(data);
				recordTransferSample(data.length);
			} else {
				RelaySession rs = relaySessions.get(streamId);
				if (rs != null) {
					relayPolicy.recordRelayedBytes(data.length);
					rs.enqueueOutbound(data);
				}
			}
		}
	}

	private void closeStreamBothSides(int streamId) {
		TunnelSocket c = clientTunnels.remove(streamId);
		if (c != null) c.onRemoteClosed();
		TunnelSocket b = incomingBridgeTunnels.remove(streamId);
		if (b != null) b.onRemoteClosed();
		closeRelaySession(streamId);
		sendFrameSafe(FRAME_TUNNEL_CLOSE, streamId, new byte[0]);
	}

	private void handleIncomingTunnelConnect(int streamId, byte[] payload) {
		try {
			executor.execute(() -> {
				boolean connectSent = false;
				boolean keepBridgeOpen = false;
				RelaySession session = null;
				try {
					ByteBuffer buf = ByteBuffer.wrap(payload);
					int hostLen = buf.getShort() & 0xFFFF;
					byte[] hb = new byte[hostLen];
					buf.get(hb);
					String host = new String(hb, StandardCharsets.UTF_8);
					int port = buf.getInt();

					if (BRAMBLE_BRIDGE_DIRECT_HOST.equals(host)) {
						if (!relayPolicy.canAcceptDirectBrambleBridge(this)) {
							sendConnectResult(streamId, false, "Direct Bramble bridge unavailable");
							return;
						}
						TunnelSocket bridgeSock = new TunnelSocket(streamId);
						incomingBridgeTunnels.put(streamId, bridgeSock);
						sendConnectResult(streamId, true, "OK");
						if (relayPolicy.onDirectBrambleBridgeTunnel(this, bridgeSock)) {
							keepBridgeOpen = true;
						} else {
							incomingBridgeTunnels.remove(streamId);
							bridgeSock.close();
						}
						return;
					}

					if (host.startsWith(BRAMBLE_BRIDGE_HOST_PREFIX)) {
						String uuid = host.substring(BRAMBLE_BRIDGE_HOST_PREFIX.length());
						String rejectReason = relayPolicy.getBrambleBridgeRejectionReason(uuid);
						if (rejectReason != null) {
							sendConnectResult(streamId, false, rejectReason);
							return;
						}
						TunnelSocket bridgeSock = new TunnelSocket(streamId);
						incomingBridgeTunnels.put(streamId, bridgeSock);
						sendConnectResult(streamId, true, "OK");
						if (relayPolicy.onBrambleBridgeTunnel(this, uuid, bridgeSock)) {
							keepBridgeOpen = true;
						} else {
							incomingBridgeTunnels.remove(streamId);
							bridgeSock.close();
						}
						return;
					}

					if (!relayPolicy.canPeerRelay(this)) {
						sendConnectResult(streamId, false, "Relay policy denied or daily quota reached");
						return;
					}
					int maxStreams = Math.max(1, relayPolicy.getMaxRelayStreamsPerPeer());
					if (relaySessions.size() >= maxStreams) {
						sendConnectResult(streamId, false, "Max concurrent streams per peer reached");
						return;
					}

					Socket socket = relayPolicy.getFirewall().resolveAndConnect(host, port, 12_000);
					socket.setSoTimeout(RELAY_SO_TIMEOUT_MS);
					socket.setTcpNoDelay(true);

					session = new RelaySession(streamId, socket);
					if (relaySessions.size() >= maxStreams) {
						socket.close();
						sendConnectResult(streamId, false, "Max concurrent streams per peer reached");
						return;
					}
					relaySessions.put(streamId, session);
					relayPolicy.onPeerRelaySessionOpened(peerId);
					session.startWriter();
					sendConnectResult(streamId, true, "OK");
					connectSent = true;

					int chunkCap = linkType == LinkType.BLUETOOTH_BLE ? 8_192 : 32_768;
					InputStream sockIn = new BufferedInputStream(socket.getInputStream(), 32_768);
					byte[] readBuf = new byte[chunkCap];
					while (!closed.get() && !socket.isClosed() && !session.isClosed()) {
						int n = sockIn.read(readBuf);
						if (n == -1) break;
						if (!relayPolicy.canPeerRelay(this)) break;
						TokenBucketRateLimiter peerLimiter = relayPolicy.getPeerRateLimiter(peerId);
						if (peerLimiter != null) peerLimiter.acquire(n);
						TokenBucketRateLimiter limiter = relayPolicy.getRateLimiter();
						if (limiter != null) limiter.acquire(n);
						relayPolicy.recordPeerRelayedBytes(peerId, n);
						byte[] chunk = new byte[n];
						System.arraycopy(readBuf, 0, chunk, 0, n);
						session.awaitSendCredit(n);
						sendTunnelDataFrame(streamId, chunk);
					}
				} catch (Exception e) {
					if (!connectSent) {
						sendConnectResult(streamId, false, e.getMessage());
					}
				} finally {
					if (!keepBridgeOpen) {
						closeRelaySession(streamId);
						sendFrameSafe(FRAME_TUNNEL_CLOSE, streamId, new byte[0]);
					}
				}
			});
		} catch (RejectedExecutionException ree) {
			sendConnectResult(streamId, false, "Relay executor busy");
		}
	}

	private void handleCacheLookup(int streamId, byte[] payload) {
		try {
			executor.execute(() -> {
				CommunityCacheStore cache = relayPolicy.getCacheStore();
				if (cache == null || !relayPolicy.canRelayNow()) {
					sendFrameSafe(FRAME_CACHE_DATA, streamId, new byte[0]);
					return;
				}
				String key = new String(payload, StandardCharsets.UTF_8);
				byte[] hit = cache.getEncodedRecord(key);
				if (hit != null && hit.length <= MAX_PAYLOAD_BYTES) {
					relayPolicy.recordPeerRelayedBytes(peerId, hit.length);
					sendFrameSafe(FRAME_CACHE_DATA, streamId, hit);
				} else {
					sendFrameSafe(FRAME_CACHE_DATA, streamId, new byte[0]);
				}
			});
		} catch (RejectedExecutionException ree) {
			sendFrameSafe(FRAME_CACHE_DATA, streamId, new byte[0]);
		}
	}

	private void sendConnectResult(int streamId, boolean ok, @Nullable String msg) {
		byte[] msgBytes = msg == null ? new byte[0] : msg.getBytes(StandardCharsets.UTF_8);
		byte[] outBuf = new byte[1 + msgBytes.length];
		outBuf[0] = (byte) (ok ? 1 : 0);
		System.arraycopy(msgBytes, 0, outBuf, 1, msgBytes.length);
		sendFrameSafe(FRAME_TUNNEL_CONNECTED, streamId, outBuf);
	}

	private void closeRelaySession(int streamId) {
		RelaySession s = relaySessions.remove(streamId);
		if (s != null) {
			s.close();
			relayPolicy.onPeerRelaySessionClosed(peerId, relaySessions.size());
		}
	}

	public Socket createUnconnectedBlindTunnelSocket() throws IOException {
		if (closed.get()) throw new IOException("Peer disconnected");
		startWriterLoopIfNeeded();
		int streamId = nextStreamId.getAndIncrement();
		TunnelSocket ts = new TunnelSocket(streamId);
		clientTunnels.put(streamId, ts);
		return ts;
	}

	public Socket openBlindTunnelSocket(String host, int port, int timeoutMs) throws IOException {
		if (closed.get()) throw new IOException("Peer disconnected");
		startWriterLoopIfNeeded();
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
		startWriterLoopIfNeeded();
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
		startWriterLoopIfNeeded();
		int streamId = nextStreamId.getAndIncrement();
		try {
			sendFrame(FRAME_DTN_BUNDLE, streamId, bundle);
			return true;
		} catch (IOException e) {
			return false;
		}
	}

	public boolean sendPing() {
		if (closed.get()) return false;
		long silentMs = System.currentTimeMillis() - lastFrameReceivedMs;
		if (silentMs > 30_000L) {
			int missed = missedPongs.incrementAndGet();
			if (missed > 4) {
				close();
				return false;
			}
		} else {
			missedPongs.set(0);
		}
		lastPingSentMs = System.currentTimeMillis();
		sendFrameSafe(FRAME_PING, 0, new byte[]{1});
		return true;
	}

	private void sendTunnelDataFrame(int streamId, byte[] raw) throws IOException {
		if (relayPolicy.isTunnelCompressionEnabled()) {
			byte[] compressed = compressPayloadIfBeneficial(raw);
			if (compressed != null) {
				sendFrame(FRAME_TUNNEL_DATA_COMPRESSED, streamId, compressed);
				return;
			}
		}
		sendFrame(FRAME_TUNNEL_DATA, streamId, raw);
	}

	public void sendFrame(byte type, int streamId, byte[] payload) throws IOException {
		if (closed.get()) throw new IOException("Peer closed");
		startWriterLoopIfNeeded();
		byte[] packet = encodeFrameBytes(type, streamId, payload);
		BlockingQueue<byte[]> targetQueue;
		if (isControlFrame(type)) {
			targetQueue = controlQueue;
		} else if (isHighPriorityFrame(type)) {
			targetQueue = highPriorityQueue;
		} else {
			targetQueue = bulkQueue;
		}
		long timeoutMs = (type == FRAME_VOICE_OPUS || type == FRAME_VOICE_OPUS_LIVE)
				? 50L : 10_000L;
		try {
			if (!targetQueue.offer(packet, timeoutMs, TimeUnit.MILLISECONDS)) {
				throw new IOException("Outgoing peer queue saturated");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted queuing outgoing frame", e);
		}
		writerLock.lock();
		try {
			writerHasWork.signal();
		} finally {
			writerLock.unlock();
		}
	}

	static boolean isControlFrame(byte type) {
		return type == FRAME_PING
				|| type == FRAME_PONG
				|| type == FRAME_WINDOW_UPDATE
				|| type == FRAME_TUNNEL_CLOSE
				|| type == FRAME_TRANSPORT_DRAIN
				|| type == FRAME_TRANSPORT_DRAIN_ACK
				|| type == FRAME_HELLO
				|| type == FRAME_HELLO_ACK
				|| type == FRAME_TUNNEL_CONNECT
				|| type == FRAME_TUNNEL_CONNECTED;
	}

	private static boolean isHighPriorityFrame(byte type) {
		return !isControlFrame(type)
				&& type != FRAME_TUNNEL_DATA
				&& type != FRAME_TUNNEL_DATA_COMPRESSED
				&& type != FRAME_MEDIA_CHUNK
				&& type != FRAME_DTN_BUNDLE;
	}

	int getControlQueueSize() {
		return controlQueue.size();
	}

	int getHighPriorityQueueSize() {
		return highPriorityQueue.size();
	}

	public boolean sendFrameSafe(byte type, int streamId, byte[] payload) {
		if (closed.get()) return false;
		try {
			sendFrame(type, streamId, payload);
			return true;
		} catch (IOException ignored) {
			return false;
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

	public boolean isIdentityVerified() {
		return identityVerified;
	}

	public String getVerifiedAuthorHex() {
		return verifiedAuthorHex;
	}

	@Nullable
	public byte[] getLinkVoiceSessionKey() {
		byte[] key = linkVoiceSessionKey;
		return key == null ? null : key.clone();
	}

	public void setAuthenticatedIdentity(String verifiedAuthorHex,
			@Nullable byte[] linkVoiceSessionKey) {
		if (verifiedAuthorHex != null && !verifiedAuthorHex.isEmpty()) {
			this.verifiedAuthorHex = verifiedAuthorHex.toLowerCase(Locale.US);
			this.linkVoiceSessionKey = linkVoiceSessionKey == null
					? null : linkVoiceSessionKey.clone();
			this.identityVerified = true;
		}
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

	public int getActiveTunnelCount() {
		return clientTunnels.size() + incomingBridgeTunnels.size() + relaySessions.size();
	}

	@Override
	public void close() {
		if (!closed.compareAndSet(false, true)) return;
		readerGeneration.incrementAndGet();
		writerLock.lock();
		try {
			writerHasWork.signalAll();
		} finally {
			writerLock.unlock();
		}
		for (TunnelSocket ts : clientTunnels.values()) {
			ts.onRemoteClosed();
		}
		clientTunnels.clear();
		for (TunnelSocket ts : incomingBridgeTunnels.values()) {
			ts.onRemoteClosed();
		}
		incomingBridgeTunnels.clear();
		for (RelaySession rs : relaySessions.values()) {
			rs.close();
		}
		relaySessions.clear();
		for (CompletableFuture<byte[]> fut : cacheLookups.values()) {
			fut.complete(null);
		}
		cacheLookups.clear();
		try {
			if (transportCloseable != null) transportCloseable.close();
		} catch (IOException ignored) {
		}
		executor.shutdownNow();
		for (DisconnectListener dl : disconnectListeners) {
			dl.onPeerDisconnected(this);
		}
	}

	/**
	 * Gateway-side relay session with async outbound writer and flow-control credits.
	 */
	private final class RelaySession {
		private final int streamId;
		private final Socket socket;
		private final BlockingQueue<byte[]> outbound = new ArrayBlockingQueue<>(256);
		private final AtomicBoolean sessionClosed = new AtomicBoolean(false);
		private final AtomicInteger sendCredit = new AtomicInteger(STREAM_WINDOW_BYTES);
		private final Object creditLock = new Object();
		private final AtomicInteger unackedReadBytes = new AtomicInteger(0);

		RelaySession(int streamId, Socket socket) {
			this.streamId = streamId;
			this.socket = socket;
		}

		void startWriter() {
			executor.execute(() -> {
				try {
					OutputStream sockOut = new BufferedOutputStream(socket.getOutputStream(), 32_768);
					while (!sessionClosed.get() && !closed.get()) {
						byte[] data = outbound.take();
						if (data.length == 0) break;
						sockOut.write(data);
						if (outbound.isEmpty()) sockOut.flush();
						int acked = unackedReadBytes.addAndGet(data.length);
						if (acked >= WINDOW_UPDATE_THRESHOLD) {
							int toSend = unackedReadBytes.getAndSet(0);
							if (toSend > 0) {
								sendFrameSafe(FRAME_WINDOW_UPDATE, streamId, encodeWindowUpdate(toSend));
							}
						}
					}
				} catch (Exception e) {
					closeRelaySession(streamId);
					sendFrameSafe(FRAME_TUNNEL_CLOSE, streamId, new byte[0]);
				}
			});
		}

		void enqueueOutbound(byte[] data) {
			if (sessionClosed.get() || data.length == 0) return;
			try {
				if (!outbound.offer(data, 5_000, TimeUnit.MILLISECONDS)) {
					closeRelaySession(streamId);
					sendFrameSafe(FRAME_TUNNEL_CLOSE, streamId, new byte[0]);
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		void addSendCredit(int delta) {
			sendCredit.addAndGet(delta);
			synchronized (creditLock) {
				creditLock.notifyAll();
			}
		}

		void awaitSendCredit(int needed) throws IOException {
			long deadline = System.currentTimeMillis() + 30_000L;
			synchronized (creditLock) {
				while (!sessionClosed.get() && !closed.get() && sendCredit.get() <= 0) {
					long rem = deadline - System.currentTimeMillis();
					if (rem <= 0) {
						throw new IOException("Relay send window stalled");
					}
					try {
						creditLock.wait(Math.min(500L, rem));
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IOException("Interrupted waiting for window credit", e);
					}
				}
				sendCredit.addAndGet(-needed);
			}
		}

		boolean isClosed() {
			return sessionClosed.get();
		}

		void close() {
			if (!sessionClosed.compareAndSet(false, true)) return;
			outbound.offer(EOF_SENTINEL);
			synchronized (creditLock) {
				creditLock.notifyAll();
			}
			try {
				socket.close();
			} catch (IOException ignored) {
			}
		}
	}

	/**
	 * Virtual {@link Socket} multiplexed over a {@link PulsePeerNode} blind tunnel.
	 * Uses a direct bounded queue InputStream (no extra pump thread or PipedStream overhead)
	 * and sliding-window flow control.
	 */
	public final class TunnelSocket extends Socket {
		private final int streamId;
		private final CompletableFuture<Boolean> connectFuture = new CompletableFuture<>();
		private final BlockingQueue<byte[]> incomingQueue = new ArrayBlockingQueue<>(1024);
		private final AtomicBoolean sockClosed = new AtomicBoolean(false);
		private final AtomicBoolean inputShutdown = new AtomicBoolean(false);
		private final AtomicBoolean outputShutdown = new AtomicBoolean(false);
		private final AtomicInteger sendCredit = new AtomicInteger(STREAM_WINDOW_BYTES);
		private final Object creditLock = new Object();
		private final AtomicInteger readSinceWindowUpdate = new AtomicInteger(0);
		private volatile int soTimeoutMs = 0;

		private final InputStream directInput = new InputStream() {
			@Nullable
			private byte[] currentChunk = null;
			private int currentOffset = 0;

			@Override
			public int read() throws IOException {
				byte[] one = new byte[1];
				int n = read(one, 0, 1);
				return n == -1 ? -1 : (one[0] & 0xFF);
			}

			@Override
			public int read(byte[] b, int off, int len) throws IOException {
				if (len == 0) return 0;
				while (currentChunk == null || currentOffset >= currentChunk.length) {
					if (inputShutdown.get()) return -1;
					byte[] next = null;
					try {
						int t = soTimeoutMs;
						long deadline = t > 0 ? System.currentTimeMillis() + t : 0L;
						while (next == null) {
							if (inputShutdown.get()) return -1;
							long waitMs = t > 0
									? Math.min(500L, Math.max(1L, deadline - System.currentTimeMillis()))
									: 500L;
							next = incomingQueue.poll(waitMs, TimeUnit.MILLISECONDS);
							if (next == null) {
								if (sockClosed.get() || inputShutdown.get()) return -1;
								if (t > 0 && System.currentTimeMillis() >= deadline) {
									throw new java.net.SocketTimeoutException("Tunnel read timed out");
								}
							}
						}
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IOException("Tunnel read interrupted", e);
					}
					if (next.length == 0) {
						inputShutdown.set(true);
						return -1;
					}
					currentChunk = next;
					currentOffset = 0;
				}
				int avail = currentChunk.length - currentOffset;
				int copy = Math.min(len, avail);
				System.arraycopy(currentChunk, currentOffset, b, off, copy);
				currentOffset += copy;
				if (currentOffset >= currentChunk.length) {
					currentChunk = null;
				}
				int acc = readSinceWindowUpdate.addAndGet(copy);
				if (acc >= WINDOW_UPDATE_THRESHOLD) {
					int credit = readSinceWindowUpdate.getAndSet(0);
					if (credit > 0 && !sockClosed.get()) {
						sendFrameSafe(FRAME_WINDOW_UPDATE, streamId, encodeWindowUpdate(credit));
					}
				}
				return copy;
			}

			@Override
			public void close() {
				TunnelSocket.this.close();
			}
		};

		TunnelSocket(int streamId) {
			this.streamId = streamId;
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
			if (sockClosed.get() || data.length == 0) return;
			try {
				if (!incomingQueue.offer(data, 5_000, TimeUnit.MILLISECONDS)) {
					close();
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}

		void addSendCredit(int delta) {
			sendCredit.addAndGet(delta);
			synchronized (creditLock) {
				creditLock.notifyAll();
			}
		}

		void onRemoteClosed() {
			if (sockClosed.compareAndSet(false, true)) {
				connectFuture.completeExceptionally(new IOException("Remote tunnel closed"));
				incomingQueue.offer(EOF_SENTINEL);
				synchronized (creditLock) {
					creditLock.notifyAll();
				}
			}
		}

		@Override
		public InputStream getInputStream() {
			return directInput;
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
					if (sockClosed.get() || outputShutdown.get()) {
						throw new IOException("Tunnel socket closed");
					}
					int pos = off;
					int remaining = len;
					int maxSlice = linkType == LinkType.BLUETOOTH_BLE ? 8_192 : 32_768;
					while (remaining > 0) {
						int slice = Math.min(remaining, maxSlice);
						awaitClientSendCredit(slice);
						byte[] buf = new byte[slice];
						System.arraycopy(b, pos, buf, 0, slice);
						sendTunnelDataFrame(streamId, buf);
						pos += slice;
						remaining -= slice;
					}
				}
			};
		}

		private void awaitClientSendCredit(int needed) throws IOException {
			long deadline = System.currentTimeMillis() + 30_000L;
			synchronized (creditLock) {
				while (!sockClosed.get() && !closed.get() && sendCredit.get() <= 0) {
					long rem = deadline - System.currentTimeMillis();
					if (rem <= 0) throw new IOException("Tunnel send window stalled");
					try {
						creditLock.wait(Math.min(500L, rem));
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IOException("Interrupted waiting for send window", e);
					}
				}
				sendCredit.addAndGet(-needed);
			}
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
		public void setTcpNoDelay(boolean on) {
		}

		@Override
		public void setSoTimeout(int timeout) {
			this.soTimeoutMs = Math.max(0, timeout);
		}

		@Override
		public void shutdownOutput() {
			outputShutdown.set(true);
		}

		@Override
		public boolean isOutputShutdown() {
			return outputShutdown.get();
		}

		@Override
		public void shutdownInput() {
			inputShutdown.set(true);
			incomingQueue.offer(EOF_SENTINEL);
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
				incomingBridgeTunnels.remove(streamId);
				incomingQueue.offer(EOF_SENTINEL);
				synchronized (creditLock) {
					creditLock.notifyAll();
				}
				sendFrameSafe(FRAME_TUNNEL_CLOSE, streamId, new byte[0]);
			}
		}
	}
}
