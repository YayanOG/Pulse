package org.pulse.mesh.browser;

import android.util.Log;

import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.community.PrivateNetworkFirewall;
import org.pulse.mesh.net.AdGuardDnsResolver;
import org.pulse.mesh.net.PulseMultipathRouter;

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
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Loopback-only (127.0.0.1:<port>) HTTP/1.1 & HTTPS CONNECT proxy for Chromium WebView
 * configured via {@code androidx.webkit.ProxyController}.
 *
 * Solves two critical problems simultaneously:
 * 1. When the client phone has NO Wi-Fi or mobile data, Chromium routes all HTTP/HTTPS
 *    requests (including TLS 1.3 handshakes, cookies, redirects, POST, fetch/XHR) to
 *    127.0.0.1:<port> instead of failing with ERR_INTERNET_DISCONNECTED, and this proxy
 *    forwards them over {@link PulseMultipathRouter} Bluetooth/Wi-Fi Direct blind tunnels.
 * 2. Enforces {@link PulseShieldEngine} domain/URL blocking AND {@link AdGuardDnsResolver}
 *    DNS filtering at the socket/tunnel layer for both direct and mesh traffic.
 */
@Singleton
public class PulseLocalHttpProxy implements Closeable {

	private static final String TAG = "PulseProxy";

	private final PulseMultipathRouter router;
	private final CommunityServerManager communityServerManager;
	private final PulseShieldEngine shieldEngine;
	private final AdGuardDnsResolver adGuardDns;
	private final PrivateNetworkFirewall localGuard = new PrivateNetworkFirewall();
	private final ExecutorService executor = Executors.newCachedThreadPool();
	private final AtomicBoolean running = new AtomicBoolean(false);

	private volatile ServerSocket serverSocket;
	private volatile int listeningPort = 0;

	@Inject
	public PulseLocalHttpProxy(
			PulseMultipathRouter router,
			CommunityServerManager communityServerManager,
			PulseShieldEngine shieldEngine,
			AdGuardDnsResolver adGuardDns) {
		this.router = router;
		this.communityServerManager = communityServerManager;
		this.shieldEngine = shieldEngine;
		this.adGuardDns = adGuardDns;
	}

	public synchronized int startIfNeeded() throws IOException {
		if (running.get() && serverSocket != null && !serverSocket.isClosed() && listeningPort > 0) {
			return listeningPort;
		}
		serverSocket = new ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"));
		listeningPort = serverSocket.getLocalPort();
		running.set(true);
		Log.i(TAG, "Pulse Local WebView Proxy listening on 127.0.0.1:" + listeningPort);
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
				executor.execute(() -> handleClient(client));
			} catch (IOException e) {
				if (!running.get()) break;
			}
		}
	}

	private void handleClient(Socket client) {
		try {
			client.setSoTimeout(30_000);
			client.setTcpNoDelay(true);
			InputStream in = client.getInputStream();
			OutputStream out = client.getOutputStream();

			byte[] headerBytes = readHttpHeaderBlock(in);
			if (headerBytes.length == 0) {
				closeQuietly(client);
				return;
			}
			String headerStr = new String(headerBytes, StandardCharsets.ISO_8859_1);
			int lineEnd = headerStr.indexOf("\r\n");
			if (lineEnd <= 0) {
				closeQuietly(client);
				return;
			}
			String requestLine = headerStr.substring(0, lineEnd);
			String[] parts = requestLine.split(" ");
			if (parts.length < 2) {
				closeQuietly(client);
				return;
			}
			String method = parts[0].trim().toUpperCase(Locale.US);
			String target = parts[1].trim();

			if ("CONNECT".equals(method)) {
				handleHttpsConnect(client, in, out, target);
			} else {
				handlePlainHttp(client, in, out, method, target, headerStr, headerBytes);
			}
		} catch (Exception e) {
			closeQuietly(client);
		}
	}

	private void handleHttpsConnect(Socket client, InputStream clientIn,
			OutputStream clientOut, String authority) throws IOException {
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
			writeSimpleResponse(clientOut, "403 Forbidden", "Blocked by Pulse Shield");
			closeQuietly(client);
			return;
		}

		// LAN Isolation check
		try {
			localGuard.validateHostAndPort(host, port);
		} catch (SecurityException se) {
			writeSimpleResponse(clientOut, "403 Forbidden", "Blocked by LAN Firewall");
			closeQuietly(client);
			return;
		}

		Socket upstream = null;
		try {
			upstream = openUpstreamSocket(host, port);
			upstream.setTcpNoDelay(true);
			clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n"
					.getBytes(StandardCharsets.ISO_8859_1));
			clientOut.flush();

			final Socket upRef = upstream;
			InputStream upIn = upRef.getInputStream();
			OutputStream upOut = upRef.getOutputStream();

			executor.execute(() -> {
				try {
					pipeStream(clientIn, upOut);
				} finally {
					closeQuietly(upRef);
				}
			});
			pipeStream(upIn, clientOut);
		} catch (AdGuardDnsResolver.AdGuardBlockedException dnsBlocked) {
			writeSimpleResponse(clientOut, "403 Forbidden", "Blocked by AdGuard DNS");
		} catch (IOException connectErr) {
			writeSimpleResponse(clientOut, "502 Bad Gateway", connectErr.getMessage());
		} finally {
			closeQuietly(upstream);
			closeQuietly(client);
		}
	}

	private void handlePlainHttp(Socket client, InputStream clientIn, OutputStream clientOut,
			String method, String targetUrl, String headerStr, byte[] rawHeaderBytes)
			throws IOException {
		try {
			String cleanUrl = shieldEngine.sanitizeUrl(targetUrl);
			if (shieldEngine.shouldBlockRequest(cleanUrl, false)) {
				writeSimpleResponse(clientOut, "204 No Content", "");
				closeQuietly(client);
				return;
			}
			URI uri = URI.create(targetUrl);
			String host = uri.getHost();
			int port = uri.getPort() > 0 ? uri.getPort() : 80;
			if (host == null) {
				writeSimpleResponse(clientOut, "400 Bad Request", "Missing host");
				closeQuietly(client);
				return;
			}
			localGuard.validateHostAndPort(host, port);

			if (shieldEngine.shouldBlockHost(host)) {
				writeSimpleResponse(clientOut, "204 No Content", "");
				closeQuietly(client);
				return;
			}

			// Fast multipath RAID path for cacheable/rangeable GET without body when mesh is active
			boolean hasGateways = !router.getInternetGateways().isEmpty();
			boolean hasLocalNet = communityServerManager.hasSystemInternetUplink();
			if ("GET".equals(method) && hasGateways && !hasLocalNet) {
				Map<String, String> headers = parseHeaders(headerStr);
				PulseMultipathRouter.HttpFetchResult res = router.fetchUrl(cleanUrl, headers, true);
				byte[] body = res.readAllBytes();
				StringBuilder respHdr = new StringBuilder();
				respHdr.append("HTTP/1.1 ").append(res.statusCode).append(" OK\r\n");
				respHdr.append("Content-Type: ").append(res.contentType).append("\r\n");
				if (!res.contentEncoding.isEmpty()) {
					respHdr.append("Content-Encoding: ").append(res.contentEncoding).append("\r\n");
				}
				respHdr.append("Content-Length: ").append(body.length).append("\r\n");
				respHdr.append("Connection: close\r\n\r\n");
				clientOut.write(respHdr.toString().getBytes(StandardCharsets.ISO_8859_1));
				clientOut.write(body);
				clientOut.flush();
				closeQuietly(client);
				return;
			}

			// Raw HTTP socket/tunnel forwarding (preserves POST bodies, Set-Cookie, 301/302!)
			try (Socket upstream = openUpstreamSocket(host, port)) {
				String relativePath = uri.getRawPath();
				if (relativePath == null || relativePath.isEmpty()) relativePath = "/";
				if (uri.getRawQuery() != null) relativePath += "?" + uri.getRawQuery();

				int firstCrLf = headerStr.indexOf("\r\n");
				String restHeaders = headerStr.substring(firstCrLf + 2)
						.replace("Proxy-Connection: keep-alive\r\n", "")
						.replace("proxy-connection: keep-alive\r\n", "");
				String rewrittenHeader = method + " " + relativePath + " HTTP/1.1\r\n" + restHeaders;

				OutputStream upOut = upstream.getOutputStream();
				InputStream upIn = upstream.getInputStream();
				upOut.write(rewrittenHeader.getBytes(StandardCharsets.ISO_8859_1));
				upOut.flush();

				executor.execute(() -> pipeStream(clientIn, upOut));
				pipeStream(upIn, clientOut);
			}
		} catch (AdGuardDnsResolver.AdGuardBlockedException dnsBlocked) {
			writeSimpleResponse(clientOut, "403 Forbidden", "Blocked by AdGuard DNS");
		} catch (Exception e) {
			writeSimpleResponse(clientOut, "502 Bad Gateway", e.getMessage());
		} finally {
			closeQuietly(client);
		}
	}

	private Socket openUpstreamSocket(String host, int port) throws IOException {
		boolean hasGateways = !router.getInternetGateways().isEmpty();
		boolean hasLocalInternet = communityServerManager.hasSystemInternetUplink();

		// Prefer mesh tunnel whenever client is offline OR connected to a mesh gateway while not sharing its own uplink
		if (hasGateways && (!hasLocalInternet || !communityServerManager.isShareInternetEnabled())) {
			try {
				return router.openMultipathTunnelSocket(host, port, 15_000);
			} catch (IOException meshErr) {
				if (!hasLocalInternet) throw meshErr;
			}
		}

		if (!hasLocalInternet) {
			if (hasGateways) {
				return router.openMultipathTunnelSocket(host, port, 15_000);
			}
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
				s.setSoTimeout(30_000);
				return s;
			} catch (IOException e) {
				lastErr = e;
				closeQuietly(s);
			}
		}
		if (lastErr != null) throw lastErr;
		throw new IOException("Unable to connect to " + host + ":" + port);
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

	private static void pipeStream(InputStream in, OutputStream out) {
		byte[] buf = new byte[32_768];
		try {
			int n;
			while ((n = in.read(buf)) != -1) {
				out.write(buf, 0, n);
				out.flush();
			}
		} catch (IOException ignored) {
		}
	}

	private static void writeSimpleResponse(OutputStream out, String status, String msg) {
		try {
			byte[] body = (msg == null ? "" : msg).getBytes(StandardCharsets.UTF_8);
			String hdr = "HTTP/1.1 " + status + "\r\n"
					+ "Content-Type: text/plain; charset=utf-8\r\n"
					+ "Content-Length: " + body.length + "\r\n"
					+ "Connection: close\r\n\r\n";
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
