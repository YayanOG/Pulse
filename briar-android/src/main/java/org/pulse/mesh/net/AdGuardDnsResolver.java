package org.pulse.mesh.net;

import android.app.Application;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Default DNS resolver for Pulse (Direct Browser + Community Server / Mesh Gateway)
 * backed by AdGuard DNS (100% open-source integration, zero private servers):
 * - Primary: AdGuard DNS-over-HTTPS (DoH RFC 8484): https://dns.adguard-dns.com/dns-query
 * - Fallback: Standard AdGuard DNS over UDP/TCP port 53:
 *   IPv4: 94.140.14.14, 94.140.15.15
 *   IPv6: 2a10:50c0::ad1:ff, 2a10:50c0::ad2:ff
 * Detects sinkholed responses (0.0.0.0, ::, NXDOMAIN) and immediately aborts & increments
 * the visible Blocked counter.
 */
@Singleton
public class AdGuardDnsResolver implements Dns {

	private static final String TAG = "PulseDNS";
	public static final String PREF_ADGUARD_DNS_ENABLED = "pref_key_adguard_dns";
	public static final String PREF_ADGUARD_FAIL_CLOSED = "pref_key_adguard_fail_closed";
	public static final String DOH_ENDPOINT = "https://dns.adguard-dns.com/dns-query";
	private static final String DOH_HOST = "dns.adguard-dns.com";
	private static final MediaType DNS_MESSAGE_MEDIA_TYPE =
			MediaType.parse("application/dns-message");

	public static final String[] ADGUARD_IPV4 = {
			"94.140.14.14",
			"94.140.15.15"
	};
	public static final String[] ADGUARD_IPV6 = {
			"2a10:50c0::ad1:ff",
			"2a10:50c0::ad2:ff"
	};

	private static final int QTYPE_A = 1;
	private static final int QTYPE_AAAA = 28;
	private static final int RCODE_NOERROR = 0;
	private static final int RCODE_NXDOMAIN = 3;
	private static final int RCODE_REFUSED = 5;

	public interface BlockListener {
		void onDomainBlockedByDns(String hostname, String reason);
	}

	public static final class AdGuardBlockedException extends UnknownHostException {
		public final String domain;
		public final String reason;

		public AdGuardBlockedException(String domain, String reason) {
			super("Blocked by AdGuard DNS (" + reason + "): " + domain);
			this.domain = domain;
			this.reason = reason;
		}
	}

	private static final class CacheEntry {
		final List<InetAddress> addresses;
		final boolean blocked;
		final String blockReason;
		final long expiresAtMs;

		CacheEntry(List<InetAddress> addresses, boolean blocked,
				String blockReason, long expiresAtMs) {
			this.addresses = addresses;
			this.blocked = blocked;
			this.blockReason = blockReason;
			this.expiresAtMs = expiresAtMs;
		}
	}

	public static final class ParsedDnsReply {
		public final int rcode;
		public final boolean truncated;
		public final boolean sinkholed;
		public final List<InetAddress> addresses;
		public final long ttlSeconds;

		public ParsedDnsReply(int rcode, boolean truncated, boolean sinkholed,
				List<InetAddress> addresses, long ttlSeconds) {
			this.rcode = rcode;
			this.truncated = truncated;
			this.sinkholed = sinkholed;
			this.addresses = addresses;
			this.ttlSeconds = ttlSeconds;
		}
	}

	@Nullable
	private final SharedPreferences prefs;
	private final AtomicBoolean enabled = new AtomicBoolean(true);
	private final AtomicBoolean failClosed = new AtomicBoolean(true);
	private final AtomicBoolean degradedFallbackActive = new AtomicBoolean(false);
	private final SecureRandom secureRandom = new SecureRandom();
	private final OkHttpClient dohHttpClient;
	private final Object cacheLock = new Object();
	private final Map<String, CacheEntry> dnsCache =
			new LinkedHashMap<String, CacheEntry>(256, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, CacheEntry> eldest) {
					return size() > 1024;
				}
			};
	@Nullable
	private volatile BlockListener blockListener;

	@Inject
	public AdGuardDnsResolver(Application app) {
		this.prefs = PreferenceManager.getDefaultSharedPreferences(app);
		this.enabled.set(prefs.getBoolean(PREF_ADGUARD_DNS_ENABLED, true));
		this.failClosed.set(prefs.getBoolean(PREF_ADGUARD_FAIL_CLOSED, true));
		this.dohHttpClient = buildBootstrapDohClient();
	}

	// Constructor for unit tests
	public AdGuardDnsResolver(boolean initialEnabled) {
		this.prefs = null;
		this.enabled.set(initialEnabled);
		this.failClosed.set(true);
		this.dohHttpClient = buildBootstrapDohClient();
	}

	private static OkHttpClient buildBootstrapDohClient() {
		Dns bootstrapDns = hostname -> {
			if (DOH_HOST.equalsIgnoreCase(hostname)) {
				List<InetAddress> boot = new ArrayList<>(4);
				for (String ip : ADGUARD_IPV4) {
					boot.add(InetAddress.getByName(ip));
				}
				for (String ip6 : ADGUARD_IPV6) {
					try {
						boot.add(InetAddress.getByName(ip6));
					} catch (Exception ignored) {
					}
				}
				return boot;
			}
			return Dns.SYSTEM.lookup(hostname);
		};
		return new OkHttpClient.Builder()
				.dns(bootstrapDns)
				.connectTimeout(4, TimeUnit.SECONDS)
				.readTimeout(4, TimeUnit.SECONDS)
				.writeTimeout(4, TimeUnit.SECONDS)
				.retryOnConnectionFailure(true)
				.build();
	}

	public void setBlockListener(@Nullable BlockListener listener) {
		this.blockListener = listener;
	}

	public boolean isEnabled() {
		return enabled.get();
	}

	public boolean isFailClosed() {
		return failClosed.get();
	}

	public void setFailClosed(boolean strict) {
		failClosed.set(strict);
		if (prefs != null) {
			prefs.edit().putBoolean(PREF_ADGUARD_FAIL_CLOSED, strict).apply();
		}
	}

	public boolean isDegradedFallbackActive() {
		return degradedFallbackActive.get();
	}

	public void setEnabled(boolean enable) {
		enabled.set(enable);
		if (prefs != null) {
			prefs.edit().putBoolean(PREF_ADGUARD_DNS_ENABLED, enable).apply();
		}
		synchronized (cacheLock) {
			dnsCache.clear();
		}
		Log.i(TAG, "AdGuard DNS enabled=" + enable);
	}

	@Override
	public List<InetAddress> lookup(String hostname) throws UnknownHostException {
		return resolve(hostname, true);
	}

	public List<InetAddress> resolve(String hostname, boolean countIfBlocked)
			throws UnknownHostException {
		if (hostname == null || hostname.trim().isEmpty()) {
			throw new UnknownHostException("Empty hostname");
		}
		String cleanHost = hostname.trim().toLowerCase(Locale.US);
		if (cleanHost.endsWith(".")) {
			cleanHost = cleanHost.substring(0, cleanHost.length() - 1);
		}
		if (isIpLiteral(cleanHost) || "localhost".equals(cleanHost)) {
			return Arrays.asList(InetAddress.getAllByName(cleanHost));
		}
		if (!enabled.get()) {
			return Dns.SYSTEM.lookup(cleanHost);
		}

		long now = System.currentTimeMillis();
		synchronized (cacheLock) {
			CacheEntry hit = dnsCache.get(cleanHost);
			if (hit != null) {
				if (hit.expiresAtMs > now) {
					if (hit.blocked) {
						if (countIfBlocked) notifyBlocked(cleanHost, hit.blockReason);
						throw new AdGuardBlockedException(cleanHost, hit.blockReason);
					}
					return hit.addresses;
				} else {
					dnsCache.remove(cleanHost);
				}
			}
		}

		// 1. Primary: AdGuard DNS-over-HTTPS (https://dns.adguard-dns.com/dns-query)
		ParsedDnsReply replyA = null;
		try {
			replyA = queryDoh(cleanHost, QTYPE_A);
		} catch (IOException dohErr) {
			Log.w(TAG, "DoH query failed for " + cleanHost + ", falling back to AdGuard UDP/TCP DNS: "
					+ dohErr.getMessage());
		}

		// 2. Fallback: Standard AdGuard DNS (94.140.14.14, 94.140.15.15, IPv6)
		if (replyA == null) {
			try {
				replyA = queryStandardDnsFallback(cleanHost, QTYPE_A);
			} catch (IOException udpErr) {
				Log.w(TAG, "AdGuard UDP/TCP fallback failed for " + cleanHost + ": "
						+ udpErr.getMessage());
			}
		}

		if (replyA != null) {
			if (replyA.sinkholed) {
				cacheBlock(cleanHost, "0.0.0.0/::");
				if (countIfBlocked) notifyBlocked(cleanHost, "0.0.0.0");
				Log.i(TAG, "Blocked by AdGuard DNS (0.0.0.0): " + cleanHost);
				throw new AdGuardBlockedException(cleanHost, "0.0.0.0");
			}
			if (replyA.rcode == RCODE_NXDOMAIN || replyA.rcode == RCODE_REFUSED) {
				String reason = replyA.rcode == RCODE_NXDOMAIN ? "NXDOMAIN" : "REFUSED";
				cacheBlock(cleanHost, reason);
				if (countIfBlocked) notifyBlocked(cleanHost, reason);
				Log.i(TAG, "Blocked by AdGuard DNS (" + reason + "): " + cleanHost);
				throw new AdGuardBlockedException(cleanHost, reason);
			}
			List<InetAddress> combined = new ArrayList<>(replyA.addresses);
			if (combined.isEmpty()) {
				// Try AAAA (IPv6-only host or IPv6 sinkhole ::)
				try {
					ParsedDnsReply replyAAAA = queryDohOrFallback(cleanHost, QTYPE_AAAA);
					if (replyAAAA != null) {
						if (replyAAAA.sinkholed) {
							cacheBlock(cleanHost, "::");
							if (countIfBlocked) notifyBlocked(cleanHost, "::");
							Log.i(TAG, "Blocked by AdGuard DNS (::): " + cleanHost);
							throw new AdGuardBlockedException(cleanHost, "::");
						}
						if (replyAAAA.rcode == RCODE_NXDOMAIN || replyAAAA.rcode == RCODE_REFUSED) {
							cacheBlock(cleanHost, "NXDOMAIN");
							if (countIfBlocked) notifyBlocked(cleanHost, "NXDOMAIN");
							throw new AdGuardBlockedException(cleanHost, "NXDOMAIN");
						}
						combined.addAll(replyAAAA.addresses);
					}
				} catch (AdGuardBlockedException b) {
					throw b;
				} catch (IOException ignored) {
				}
			}
			if (!combined.isEmpty()) {
				degradedFallbackActive.set(false);
				List<InetAddress> immutable = Collections.unmodifiableList(combined);
				long ttlMs = Math.max(60_000L, Math.min(1_800_000L, replyA.ttlSeconds * 1000L));
				synchronized (cacheLock) {
					dnsCache.put(cleanHost, new CacheEntry(immutable, false, "",
							System.currentTimeMillis() + ttlMs));
				}
				return immutable;
			}
		}

		if (failClosed.get()) {
			degradedFallbackActive.set(true);
			throw new UnknownHostException("AdGuard DNS unreachable (fail-closed): " + cleanHost);
		}
		// Configurable degraded fallback only when fail-closed is explicitly disabled
		degradedFallbackActive.set(true);
		Log.w(TAG, "AdGuard DNS unreachable; falling back to system DNS for " + cleanHost);
		return Dns.SYSTEM.lookup(cleanHost);
	}

	@Nullable
	private ParsedDnsReply queryDohOrFallback(String host, int qtype) throws IOException {
		try {
			return queryDoh(host, qtype);
		} catch (IOException e) {
			return queryStandardDnsFallback(host, qtype);
		}
	}

	private ParsedDnsReply queryDoh(String host, int qtype) throws IOException {
		byte[] wireQuery = buildDnsQueryPacket(0, host, qtype);
		Request req = new Request.Builder()
				.url(DOH_ENDPOINT)
				.header("Accept", "application/dns-message")
				.post(RequestBody.create(wireQuery, DNS_MESSAGE_MEDIA_TYPE))
				.build();
		try (Response resp = dohHttpClient.newCall(req).execute()) {
			if (!resp.isSuccessful()) {
				throw new IOException("DoH HTTP " + resp.code());
			}
			ResponseBody body = resp.body();
			if (body == null) throw new IOException("Empty DoH body");
			byte[] raw = body.bytes();
			return parseDnsResponsePacket(raw, 0, host);
		}
	}

	private ParsedDnsReply queryStandardDnsFallback(String host, int qtype) throws IOException {
		List<String> servers = new ArrayList<>(4);
		Collections.addAll(servers, ADGUARD_IPV4);
		Collections.addAll(servers, ADGUARD_IPV6);

		long deadlineMs = System.currentTimeMillis() + 4_500L;
		IOException lastErr = null;
		for (String serverIp : servers) {
			if (System.currentTimeMillis() >= deadlineMs) break;
			int txId = secureRandom.nextInt(0x10000);
			byte[] query = buildDnsQueryPacket(txId, host, qtype);
			try {
				InetAddress srvAddr = InetAddress.getByName(serverIp);
				ParsedDnsReply udpReply = sendUdpDns(srvAddr, query, txId, host);
				if (udpReply.truncated) {
					return sendTcpDns(srvAddr, query, txId, host);
				}
				return udpReply;
			} catch (IOException e) {
				lastErr = e;
			}
		}
		if (lastErr != null) throw lastErr;
		throw new IOException("All AdGuard DNS servers unreachable");
	}

	private static ParsedDnsReply sendUdpDns(InetAddress server, byte[] query,
			int expectedTxId, String host) throws IOException {
		try (DatagramSocket sock = new DatagramSocket()) {
			sock.setSoTimeout(1_800);
			sock.connect(server, 53);
			DatagramPacket out = new DatagramPacket(query, query.length);
			sock.send(out);
			byte[] buf = new byte[1500];
			DatagramPacket in = new DatagramPacket(buf, buf.length);
			sock.receive(in);
			byte[] resp = Arrays.copyOf(in.getData(), in.getLength());
			return parseDnsResponsePacket(resp, expectedTxId, host);
		}
	}

	private static ParsedDnsReply sendTcpDns(InetAddress server, byte[] query,
			int expectedTxId, String host) throws IOException {
		try (Socket sock = new Socket()) {
			sock.connect(new InetSocketAddress(server, 53), 3_000);
			sock.setSoTimeout(3_000);
			DataOutputStream dos = new DataOutputStream(sock.getOutputStream());
			dos.writeShort(query.length);
			dos.write(query);
			dos.flush();
			DataInputStream dis = new DataInputStream(sock.getInputStream());
			int len = dis.readUnsignedShort();
			byte[] resp = new byte[len];
			dis.readFully(resp);
			return parseDnsResponsePacket(resp, expectedTxId, host);
		}
	}

	public static byte[] buildDnsQueryPacket(int txId, String domain, int qtype) throws IOException {
		ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
		DataOutputStream dos = new DataOutputStream(bos);
		dos.writeShort(txId & 0xFFFF);
		dos.writeShort(0x0100); // Standard query, Recursion Desired (RD=1)
		dos.writeShort(1);      // QDCOUNT = 1
		dos.writeShort(0);      // ANCOUNT = 0
		dos.writeShort(0);      // NSCOUNT = 0
		dos.writeShort(0);      // ARCOUNT = 0
		String[] labels = domain.split("\\.");
		for (String label : labels) {
			byte[] lb = label.getBytes(StandardCharsets.UTF_8);
			if (lb.length == 0 || lb.length > 63) {
				throw new IOException("Invalid DNS label in " + domain);
			}
			dos.writeByte(lb.length);
			dos.write(lb);
		}
		dos.writeByte(0);       // root label
		dos.writeShort(qtype);  // QTYPE
		dos.writeShort(1);      // QCLASS = IN
		dos.flush();
		return bos.toByteArray();
	}

	public static ParsedDnsReply parseDnsResponsePacket(byte[] packet, String queryHost)
			throws IOException {
		return parseDnsResponsePacket(packet, -1, queryHost);
	}

	public static ParsedDnsReply parseDnsResponsePacket(byte[] packet, int expectedTxId,
			String queryHost) throws IOException {
		if (packet == null || packet.length < 12) {
			throw new IOException("Truncated DNS header");
		}
		int respTxId = ((packet[0] & 0xFF) << 8) | (packet[1] & 0xFF);
		if (expectedTxId >= 0 && respTxId != (expectedTxId & 0xFFFF)) {
			throw new IOException("DNS transaction ID mismatch");
		}
		int flags = ((packet[2] & 0xFF) << 8) | (packet[3] & 0xFF);
		if ((flags & 0x8000) == 0) {
			throw new IOException("Invalid DNS packet: QR bit is 0");
		}
		boolean truncated = (flags & 0x0200) != 0;
		int rcode = flags & 0x000F;
		int qdCount = ((packet[4] & 0xFF) << 8) | (packet[5] & 0xFF);
		int anCount = ((packet[6] & 0xFF) << 8) | (packet[7] & 0xFF);
		if (qdCount < 1) {
			throw new IOException("DNS response missing question section");
		}

		String expectedHost = queryHost == null ? "" : queryHost.trim().toLowerCase(Locale.US);
		if (expectedHost.endsWith(".")) {
			expectedHost = expectedHost.substring(0, expectedHost.length() - 1);
		}

		int offset = 12;
		for (int q = 0; q < qdCount; q++) {
			StringBuilder qName = new StringBuilder();
			offset = readDnsName(packet, offset, qName);
			if (q == 0 && !expectedHost.isEmpty()
					&& !expectedHost.equalsIgnoreCase(qName.toString())) {
				throw new IOException("DNS question domain mismatch: " + qName);
			}
			offset += 4; // QTYPE + QCLASS
			if (offset > packet.length) throw new IOException("Truncated DNS question");
		}

		List<InetAddress> result = new ArrayList<>();
		boolean sinkholed = false;
		long minTtl = 300L;

		for (int a = 0; a < anCount; a++) {
			if (offset >= packet.length) break;
			offset = skipDnsName(packet, offset);
			if (offset + 10 > packet.length) break;
			int type = ((packet[offset] & 0xFF) << 8) | (packet[offset + 1] & 0xFF);
			long ttl = (((long) (packet[offset + 4] & 0xFF)) << 24)
					| (((long) (packet[offset + 5] & 0xFF)) << 16)
					| (((long) (packet[offset + 6] & 0xFF)) << 8)
					| ((long) (packet[offset + 7] & 0xFF));
			int rdLen = ((packet[offset + 8] & 0xFF) << 8) | (packet[offset + 9] & 0xFF);
			offset += 10;
			if (offset + rdLen > packet.length) break;

			if (type == QTYPE_A && rdLen == 4) {
				byte[] ipv4 = Arrays.copyOfRange(packet, offset, offset + 4);
				if (isSinkholeAddress(ipv4)) {
					sinkholed = true;
				} else {
					result.add(InetAddress.getByAddress(queryHost, ipv4));
					if (ttl > 0) minTtl = Math.min(minTtl, ttl);
				}
			} else if (type == QTYPE_AAAA && rdLen == 16) {
				byte[] ipv6 = Arrays.copyOfRange(packet, offset, offset + 16);
				if (isSinkholeAddress(ipv6)) {
					sinkholed = true;
				} else {
					result.add(InetAddress.getByAddress(queryHost, ipv6));
					if (ttl > 0) minTtl = Math.min(minTtl, ttl);
				}
			}
			offset += rdLen;
		}
		return new ParsedDnsReply(rcode, truncated, sinkholed, result, minTtl);
	}

	private static int readDnsName(byte[] pkt, int pos, StringBuilder outName) throws IOException {
		int cur = pos;
		int jumps = 0;
		int endOffset = -1;
		while (cur < pkt.length) {
			int len = pkt[cur] & 0xFF;
			if (len == 0) {
				return endOffset >= 0 ? endOffset : (cur + 1);
			}
			if ((len & 0xC0) == 0xC0) {
				if (cur + 1 >= pkt.length) throw new IOException("Bad DNS name pointer");
				if (endOffset < 0) endOffset = cur + 2;
				int ptr = ((len & 0x3F) << 8) | (pkt[cur + 1] & 0xFF);
				if (ptr >= pkt.length) throw new IOException("DNS pointer out of bounds");
				cur = ptr;
				if (++jumps > 128) throw new IOException("DNS name compression loop");
				continue;
			}
			if ((len & 0xC0) != 0) {
				throw new IOException("Unsupported DNS label type");
			}
			if (cur + 1 + len > pkt.length) throw new IOException("Truncated DNS label");
			if (outName.length() > 0) outName.append('.');
			outName.append(new String(pkt, cur + 1, len, StandardCharsets.UTF_8));
			cur += 1 + len;
			if (++jumps > 128) throw new IOException("DNS name label limit exceeded");
		}
		throw new IOException("Unterminated DNS name");
	}

	private static int skipDnsName(byte[] pkt, int pos) throws IOException {
		int cur = pos;
		int jumps = 0;
		while (cur < pkt.length) {
			int len = pkt[cur] & 0xFF;
			if (len == 0) {
				return cur + 1;
			}
			if ((len & 0xC0) == 0xC0) {
				if (cur + 1 >= pkt.length) throw new IOException("Bad DNS name pointer");
				return cur + 2;
			}
			cur += 1 + len;
			if (++jumps > 128) throw new IOException("DNS name compression loop");
		}
		throw new IOException("Unterminated DNS name");
	}

	public static boolean isSinkholeAddress(byte[] raw) {
		if (raw.length == 4) {
			// 0.0.0.0 or 127.0.0.1 returned for external domain
			boolean allZero = raw[0] == 0 && raw[1] == 0 && raw[2] == 0 && raw[3] == 0;
			boolean loopback = (raw[0] & 0xFF) == 127 && raw[1] == 0 && raw[2] == 0 && raw[3] == 1;
			return allZero || loopback;
		}
		if (raw.length == 16) {
			// :: or ::1 returned for external domain
			for (int i = 0; i < 15; i++) {
				if (raw[i] != 0) return false;
			}
			return raw[15] == 0 || raw[15] == 1;
		}
		return false;
	}

	private static boolean isIpLiteral(String host) {
		if (host.indexOf(':') >= 0) return true; // IPv6 literal
		boolean allDigitsAndDots = true;
		int dots = 0;
		for (int i = 0; i < host.length(); i++) {
			char c = host.charAt(i);
			if (c == '.') dots++;
			else if (c < '0' || c > '9') {
				allDigitsAndDots = false;
				break;
			}
		}
		return allDigitsAndDots && dots == 3;
	}

	private void cacheBlock(String host, String reason) {
		synchronized (cacheLock) {
			dnsCache.put(host, new CacheEntry(Collections.emptyList(), true,
					reason, System.currentTimeMillis() + 600_000L));
		}
	}

	private void notifyBlocked(String host, String reason) {
		BlockListener l = blockListener;
		if (l != null) {
			l.onDomainBlockedByDns(host, reason);
		}
	}
}
