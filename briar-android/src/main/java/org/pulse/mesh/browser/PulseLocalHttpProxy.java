package org.pulse.mesh.browser;

import android.util.Log;

import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.community.PrivateNetworkFirewall;
import org.pulse.mesh.net.AdGuardDnsResolver;
import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.net.PulsePeerNode;
import org.pulse.mesh.settings.PulsePreferences;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Loopback-only (127.0.0.1:<port>) HTTP/1.1 & HTTPS CONNECT proxy for Chromium WebView
 * configured via {@code androidx.webkit.ProxyController}.
 *
 * v1.1.0 Optimizations:
 * - 32 KB buffered I/O (eliminates 1-byte header read syscalls)
 * - HTTP/1.1 Keep-Alive connection reuse on local proxy client sockets
 * - Bluetooth concurrency semaphore (prevents saturating half-duplex RFCOMM/BLE links)
 * - Local disk response cache ({@link PulseProxyDiskCache}) before hitting mesh tunnels
 * - Fast direct AdGuard DNS path whenever the device itself has internet uplink
 */
@Singleton
public class PulseLocalHttpProxy implements Closeable {

	private static final String TAG = "PulseProxy";

	private final PulseMultipathRouter router;
	private final CommunityServerManager communityServerManager;
	private final PulseShieldEngine shieldEngine;
	private final AdGuardDnsResolver adGuardDns;
	private final PulseProxyDiskCache diskCache;
	private final PulsePreferences pulsePreferences;
	private final PrivateNetworkFirewall localGuard = new PrivateNetworkFirewall();
	private final ExecutorService executor = new ThreadPoolExecutor(
			8, 128, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(),
			r -> {
				Thread t = new Thread(r, "PulseProxyWorker");
				t.setDaemon(true);
				return t;
			},
			new ThreadPoolExecutor.AbortPolicy());
	private final AtomicBoolean running = new AtomicBoolean(false);
	private final Object btConcurrencyLock = new Object();
	private final List<BtStreamSlot> activeBtSlots = new ArrayList<>();
	private volatile long btIdleEvictMs = 15_000L;
	private volatile long btSlotWaitTimeoutMs = 25_000L;

	private static final class BtStreamSlot {
		volatile long lastActivityMs;
		@Nullable
		final Closeable evictTarget;
		final AtomicBoolean released = new AtomicBoolean(false);

		BtStreamSlot(@Nullable Closeable evictTarget) {
			this.evictTarget = evictTarget;
			this.lastActivityMs = System.currentTimeMillis();
		}

		void touch() {
			this.lastActivityMs = System.currentTimeMillis();
		}
	}

	private volatile ServerSocket serverSocket;
	private volatile int listeningPort = 0;

	@Inject
	public PulseLocalHttpProxy(
			PulseMultipathRouter router,
			CommunityServerManager communityServerManager,
			PulseShieldEngine shieldEngine,
			AdGuardDnsResolver adGuardDns,
			PulseProxyDiskCache diskCache,
			PulsePreferences pulsePreferences) {
		this.router = router;
		this.communityServerManager = communityServerManager;
		this.shieldEngine = shieldEngine;
		this.adGuardDns = adGuardDns;
		this.diskCache = diskCache;
		this.pulsePreferences = pulsePreferences;
	}

	public synchronized int startIfNeeded() throws IOException {
		if (running.get() && serverSocket != null && !serverSocket.isClosed() && listeningPort > 0) {
			return listeningPort;
		}
		serverSocket = new ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"));
		listeningPort = serverSocket.getLocalPort();
		running.set(true);
		try {
			Log.i(TAG, "Pulse Local WebView Proxy listening on 127.0.0.1:" + listeningPort);
		} catch (Throwable ignored) {
		}
		executor.execute(this::acceptLoop);
		return listeningPort;
	}

	public int getPort() {
		return listeningPort;
	}

	private void acceptLoop() {
		while (running.get()) {
			try {
				ServerSocket ss = serverSocket;
				if (ss == null || ss.isClosed()) break;
				Socket client = ss.accept();
				try {
					executor.execute(() -> handleClient(client));
				} catch (RejectedExecutionException ree) {
					closeQuietly(client);
				}
			} catch (IOException e) {
				if (!running.get()) break;
			}
		}
	}

	private void handleClient(Socket client) {
		try {
			client.setSoTimeout(60_000);
			client.setTcpNoDelay(true);
			BufferedInputStream in = new BufferedInputStream(client.getInputStream(), 32_768);
			BufferedOutputStream out = new BufferedOutputStream(client.getOutputStream(), 32_768);

			while (running.get() && !client.isClosed()) {
				byte[] headerBytes = readHttpHeaderBlock(in);
				if (headerBytes.length == 0) {
					break;
				}
				String headerStr = new String(headerBytes, StandardCharsets.ISO_8859_1);
				int lineEnd = headerStr.indexOf("\r\n");
				if (lineEnd <= 0) {
					break;
				}
				String requestLine = headerStr.substring(0, lineEnd);
				String[] parts = requestLine.split(" ");
				if (parts.length < 2) {
					break;
				}
				String method = parts[0].trim().toUpperCase(Locale.US);
				String target = parts[1].trim();

				if ("CONNECT".equals(method)) {
					handleHttpsConnect(client, in, out, target);
					break;
				} else {
					boolean keepAlive = handlePlainHttp(in, out, method, target, headerStr);
					if (!keepAlive) break;
				}
			}
		} catch (Exception ignored) {
		} finally {
			closeQuietly(client);
		}
	}

	private void handleHttpsConnect(Socket client, InputStream clientIn,
			OutputStream clientOut, String authority) {
		String host = authority;
		int port = 443;
		int colon = authority.lastIndexOf(':');
		if (colon > 0 && authority.indexOf(']') < colon) {
			host = authority.substring(0, colon);
			try {
				port = Integer.parseInt(authority.substring(colon + 1));
			} catch (NumberFormatException ignored) {
			}
		}
		if (host.startsWith("[") && host.endsWith("]")) {
			host = host.substring(1, host.length() - 1);
		}

		// Layer 2: Local domain shield check
		if (shieldEngine.shouldBlockHost(host)) {
			writeSimpleResponse(clientOut, "403 Forbidden", "Blocked by Pulse Shield", true);
			return;
		}

		// LAN Isolation check
		try {
			localGuard.validateHostAndPort(host, port);
		} catch (SecurityException se) {
			writeSimpleResponse(clientOut, "403 Forbidden", "Blocked by LAN Firewall", true);
			return;
		}

		BtStreamSlot btSlot = null;
		final AtomicReference<Socket> upstreamRef = new AtomicReference<>();
		Socket upstream = null;
		try {
			boolean viaBtOnly = shouldThrottleForBluetooth();
			if (viaBtOnly) {
				Closeable evictHandle = () -> {
					closeQuietly(upstreamRef.get());
					closeQuietly(client);
				};
				btSlot = acquireBtStreamSlot(evictHandle);
			}
			upstream = openUpstreamSocket(host, port);
			upstreamRef.set(upstream);
			upstream.setTcpNoDelay(true);
			if (btSlot != null) {
				btSlot.touch();
			}
			clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n"
					.getBytes(StandardCharsets.ISO_8859_1));
			clientOut.flush();

			final Socket upRef = upstream;
			final BtStreamSlot activeSlot = btSlot;
			InputStream upIn = upRef.getInputStream();
			OutputStream upOut = upRef.getOutputStream();

			Runnable uplinkPump = () -> {
				try {
					pipeStream(clientIn, upOut, activeSlot);
				} catch (Exception ignored) {
				} finally {
					closeQuietly(upRef);
					closeQuietly(client);
				}
			};
			try {
				executor.execute(uplinkPump);
			} catch (RejectedExecutionException ree) {
				Thread fallback = new Thread(uplinkPump, "PulseProxyPump");
				fallback.setDaemon(true);
				fallback.start();
			}
			pipeStream(upIn, clientOut, activeSlot);
		} catch (AdGuardDnsResolver.AdGuardBlockedException dnsBlocked) {
			writeSimpleResponse(clientOut, "403 Forbidden", "Blocked by AdGuard DNS", true);
		} catch (IOException connectErr) {
			writeSimpleResponse(clientOut, "502 Bad Gateway", connectErr.getMessage(), true);
		} finally {
			closeQuietly(upstream);
			closeQuietly(client);
			if (btSlot != null) {
				releaseBtStreamSlot(btSlot);
			}
		}
	}

	/**
	 * Handles a plain HTTP request on a potentially kept-alive local client socket.
	 * Returns true if the local client connection can stay open for the next Keep-Alive request.
	 */
	private boolean handlePlainHttp(InputStream clientIn, OutputStream clientOut,
			String method, String targetUrl, String headerStr) {
		try {
			String cleanUrl = shieldEngine.sanitizeUrl(targetUrl);
			if (shieldEngine.shouldBlockRequest(cleanUrl, false)) {
				writeSimpleResponse(clientOut, "204 No Content", "", false);
				return isKeepAliveRequested(headerStr);
			}
			URI uri = URI.create(targetUrl);
			String host = uri.getHost();
			int port = uri.getPort() > 0 ? uri.getPort() : 80;
			if (host == null) {
				writeSimpleResponse(clientOut, "400 Bad Request", "Missing host", true);
				return false;
			}
			localGuard.validateHostAndPort(host, port);

			if (shieldEngine.shouldBlockHost(host)) {
				writeSimpleResponse(clientOut, "204 No Content", "", false);
				return isKeepAliveRequested(headerStr);
			}

			boolean hasGateways = !router.getInternetGateways().isEmpty();
			boolean hasLocalNet = communityServerManager.hasSystemInternetUplink();
			boolean wantKeepAlive = isKeepAliveRequested(headerStr);

			// 1. Fast Disk Cache hit for GET without request body
			if ("GET".equals(method)) {
				boolean offlineFallback = !hasLocalNet && !hasGateways;
				PulseProxyDiskCache.CacheEntry cached = diskCache.get(cleanUrl, offlineFallback);
				if (cached != null) {
					StringBuilder respHdr = new StringBuilder();
					respHdr.append("HTTP/1.1 ").append(cached.statusCode).append(" OK\r\n");
					respHdr.append("Content-Type: ").append(cached.contentType).append("\r\n");
					if (!cached.contentEncoding.isEmpty()) {
						respHdr.append("Content-Encoding: ").append(cached.contentEncoding).append("\r\n");
					}
					respHdr.append("X-Pulse-Cache: HIT\r\n");
					respHdr.append("Content-Length: ").append(cached.body.length).append("\r\n");
					respHdr.append("Connection: ").append(wantKeepAlive ? "keep-alive" : "close").append("\r\n\r\n");
					clientOut.write(respHdr.toString().getBytes(StandardCharsets.ISO_8859_1));
					clientOut.write(cached.body);
					clientOut.flush();
					return wantKeepAlive;
				}
			}

			// 2. Mesh HTTP GET path (supports Keep-Alive back to WebView + disk caching)
			if ("GET".equals(method) && hasGateways && !hasLocalNet) {
				boolean viaBtOnly = shouldThrottleForBluetooth();
				BtStreamSlot btSlot = viaBtOnly ? acquireBtStreamSlot(null) : null;
				try {
					Map<String, String> headers = parseHeaders(headerStr);
					PulseMultipathRouter.HttpFetchResult res = router.fetchUrl(cleanUrl, headers, true);
					byte[] body = res.readAllBytes();
					if (res.statusCode == 200) {
						diskCache.put(cleanUrl, res.statusCode, res.contentType,
								res.contentEncoding, res.etag, res.cacheControl, body);
					}
					StringBuilder respHdr = new StringBuilder();
					respHdr.append("HTTP/1.1 ").append(res.statusCode).append(" OK\r\n");
					respHdr.append("Content-Type: ").append(res.contentType).append("\r\n");
					if (!res.contentEncoding.isEmpty()) {
						respHdr.append("Content-Encoding: ").append(res.contentEncoding).append("\r\n");
					}
					respHdr.append("Content-Length: ").append(body.length).append("\r\n");
					respHdr.append("Connection: ").append(wantKeepAlive ? "keep-alive" : "close").append("\r\n\r\n");
					clientOut.write(respHdr.toString().getBytes(StandardCharsets.ISO_8859_1));
					clientOut.write(body);
					clientOut.flush();
					return wantKeepAlive;
				} finally {
					if (btSlot != null) releaseBtStreamSlot(btSlot);
				}
			}

			// 3. Raw HTTP socket/tunnel forwarding (preserves POST bodies, Set-Cookie, 301/302!)
			try (Socket upstream = openUpstreamSocket(host, port)) {
				String relativePath = uri.getRawPath();
				if (relativePath == null || relativePath.isEmpty()) relativePath = "/";
				if (uri.getRawQuery() != null) relativePath += "?" + uri.getRawQuery();

				int firstCrLf = headerStr.indexOf("\r\n");
				String restHeaders = headerStr.substring(firstCrLf + 2)
						.replaceAll("(?i)Proxy-Connection:[^\\r\\n]*\\r\\n", "")
						.replaceAll("(?i)Connection:[^\\r\\n]*\\r\\n", "");
				if (!restHeaders.endsWith("\r\n\r\n")) {
					restHeaders = restHeaders.replaceAll("\\r\\n$", "") + "\r\n";
				} else {
					restHeaders = restHeaders.substring(0, restHeaders.length() - 2);
				}
				String rewrittenHeader = method + " " + relativePath + " HTTP/1.1\r\n"
						+ restHeaders + "Connection: close\r\n\r\n";

				OutputStream upOut = upstream.getOutputStream();
				InputStream upIn = upstream.getInputStream();
				upOut.write(rewrittenHeader.getBytes(StandardCharsets.ISO_8859_1));
				int contentLen = parseContentLength(headerStr);
				if (contentLen > 0) {
					copyFixedBytes(clientIn, upOut, contentLen);
				}
				upOut.flush();
				if (!(upstream instanceof PulsePeerNode.TunnelSocket)) {
					try {
						upstream.shutdownOutput();
					} catch (Exception ignored) {
					}
				}
				pipeStream(upIn, clientOut, null);
				return false;
			}
		} catch (AdGuardDnsResolver.AdGuardBlockedException dnsBlocked) {
			writeSimpleResponse(clientOut, "403 Forbidden", "Blocked by AdGuard DNS", true);
			return false;
		} catch (Exception e) {
			writeSimpleResponse(clientOut, "502 Bad Gateway", e.getMessage(), true);
			return false;
		}
	}

	private boolean shouldThrottleForBluetooth() {
		if (communityServerManager.hasSystemInternetUplink()) return false;
		PulseMultipathRouter.MeshStatusSnapshot snap = router.getStatusSnapshot();
		return snap.linkSummary == PulseMultipathRouter.ActiveLinkSummary.BLUETOOTH_ONLY;
	}

	void setBtSlotTimeoutsForTest(long idleEvictMs, long waitTimeoutMs) {
		this.btIdleEvictMs = Math.max(10L, idleEvictMs);
		this.btSlotWaitTimeoutMs = Math.max(50L, waitTimeoutMs);
	}

	int getActiveBtSlotCount() {
		synchronized (btConcurrencyLock) {
			return activeBtSlots.size();
		}
	}

	private BtStreamSlot acquireBtStreamSlot(@Nullable Closeable evictTarget) throws IOException {
		int limit = pulsePreferences.getBtMaxConcurrentStreams();
		long deadline = System.currentTimeMillis() + btSlotWaitTimeoutMs;
		while (true) {
			Closeable toEvict = null;
			BtStreamSlot allocated = null;
			synchronized (btConcurrencyLock) {
				if (activeBtSlots.size() < limit) {
					allocated = new BtStreamSlot(evictTarget);
					activeBtSlots.add(allocated);
				} else {
					long now = System.currentTimeMillis();
					BtStreamSlot lruIdle = null;
					for (BtStreamSlot candidate : activeBtSlots) {
						if (candidate.evictTarget != null
								&& (now - candidate.lastActivityMs) >= btIdleEvictMs) {
							if (lruIdle == null || candidate.lastActivityMs < lruIdle.lastActivityMs) {
								lruIdle = candidate;
							}
						}
					}
					if (lruIdle != null) {
						activeBtSlots.remove(lruIdle);
						lruIdle.released.set(true);
						toEvict = lruIdle.evictTarget;
						allocated = new BtStreamSlot(evictTarget);
						activeBtSlots.add(allocated);
						btConcurrencyLock.notifyAll();
					} else {
						long rem = deadline - now;
						if (rem <= 0) {
							throw new IOException("Bluetooth stream concurrency queue timeout");
						}
						try {
							btConcurrencyLock.wait(Math.min(250L, rem));
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							throw new IOException("Interrupted waiting for BT slot", e);
						}
					}
				}
			}
			if (toEvict != null) {
				closeQuietly(toEvict);
			}
			if (allocated != null) {
				return allocated;
			}
		}
	}

	private void releaseBtStreamSlot(@Nullable BtStreamSlot slot) {
		if (slot == null || !slot.released.compareAndSet(false, true)) return;
		synchronized (btConcurrencyLock) {
			activeBtSlots.remove(slot);
			btConcurrencyLock.notifyAll();
		}
	}

	private Socket openUpstreamSocket(String host, int port) throws IOException {
		boolean hasGateways = !router.getInternetGateways().isEmpty();
		boolean hasLocalInternet = communityServerManager.hasSystemInternetUplink();

		// When phone has direct internet, NEVER bottleneck it through a slow Bluetooth peer!
		if (!hasLocalInternet && hasGateways) {
			Socket s = router.openMultipathTunnelSocket(host, port, 25_000);
			s.setSoTimeout(30_000);
			return s;
		}
		if (!hasLocalInternet) {
			throw new IOException("Offline and no Pulse mesh gateways connected");
		}

		// Direct connection resolved through AdGuard DNS + validated against LAN Firewall
		List<InetAddress> addrs = adGuardDns.lookup(host);
		for (InetAddress addr : addrs) {
			localGuard.validateAddress(addr);
		}
		IOException lastErr = null;
		for (InetAddress addr : addrs) {
			Socket s = new Socket();
			try {
				s.connect(new InetSocketAddress(addr, port), 10_000);
				s.setSoTimeout(45_000);
				return s;
			} catch (IOException e) {
				lastErr = e;
				closeQuietly(s);
			}
		}
		if (lastErr != null) throw lastErr;
		throw new IOException("Unable to connect to " + host + ":" + port);
	}

	private static boolean isKeepAliveRequested(String headerStr) {
		String lower = headerStr.toLowerCase(Locale.US);
		if (lower.contains("connection: close") || lower.contains("proxy-connection: close")) {
			return false;
		}
		return lower.contains("http/1.1");
	}

	private static int parseContentLength(String headerStr) {
		for (String line : headerStr.split("\r\n")) {
			int colon = line.indexOf(':');
			if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("Content-Length")) {
				try {
					return Integer.parseInt(line.substring(colon + 1).trim());
				} catch (NumberFormatException ignored) {
				}
			}
		}
		return 0;
	}

	private static void copyFixedBytes(InputStream in, OutputStream out, int remaining)
			throws IOException {
		byte[] buf = new byte[16_384];
		int left = remaining;
		while (left > 0) {
			int n = in.read(buf, 0, Math.min(buf.length, left));
			if (n == -1) break;
			out.write(buf, 0, n);
			left -= n;
		}
	}

	private static byte[] readHttpHeaderBlock(InputStream in) throws IOException {
		ByteArrayOutputStream bos = new ByteArrayOutputStream(1024);
		int state = 0; // looking for \r\n\r\n
		while (bos.size() < 32_768) {
			int b = in.read();
			if (b == -1) break;
			bos.write(b);
			if (b == '\r' && (state == 0 || state == 2)) state++;
			else if (b == '\n' && (state == 1 || state == 3)) state++;
			else state = 0;
			if (state == 4) break;
		}
		return bos.toByteArray();
	}

	private static Map<String, String> parseHeaders(String headerBlock) {
		Map<String, String> map = new HashMap<>();
		String[] lines = headerBlock.split("\r\n");
		for (int i = 1; i < lines.length; i++) {
			int colon = lines[i].indexOf(':');
			if (colon > 0) {
				String k = lines[i].substring(0, colon).trim();
				String v = lines[i].substring(colon + 1).trim();
				if (!k.equalsIgnoreCase("Proxy-Connection") && !k.equalsIgnoreCase("Host")) {
					map.put(k, v);
				}
			}
		}
		return map;
	}

	private static void pipeStream(InputStream in, OutputStream out,
			@Nullable BtStreamSlot slot) {
		byte[] buf = new byte[32_768];
		try {
			int n;
			while ((n = in.read(buf)) != -1) {
				if (slot != null) slot.touch();
				out.write(buf, 0, n);
				out.flush();
			}
		} catch (IOException ignored) {
		}
	}

	private static void writeSimpleResponse(OutputStream out, String status, String msg,
			boolean closeConnection) {
		try {
			byte[] body = (msg == null ? "" : msg).getBytes(StandardCharsets.UTF_8);
			String hdr = "HTTP/1.1 " + status + "\r\n"
					+ "Content-Type: text/plain; charset=utf-8\r\n"
					+ "Content-Length: " + body.length + "\r\n"
					+ "Connection: " + (closeConnection ? "close" : "keep-alive") + "\r\n\r\n";
			out.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
			if (body.length > 0) out.write(body);
			out.flush();
		} catch (IOException ignored) {
		}
	}

	private static void closeQuietly(Closeable c) {
		if (c != null) {
			try {
				c.close();
			} catch (IOException ignored) {
			}
		}
	}

	@Override
	public synchronized void close() {
		running.set(false);
		closeQuietly(serverSocket);
		executor.shutdownNow();
	}
}
