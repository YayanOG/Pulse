package org.pulse.mesh.community;

import org.pulse.mesh.net.AdGuardDnsResolver;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import javax.annotation.Nullable;

/**
 * Strict LAN isolation firewall for Community Gateways and mesh relays.
 * Blocks loopback, RFC1918 private networks, CGNAT, link-local, multicast,
 * and IPv6 ULA/link-local/loopback/IPv4-mapped private addresses.
 * Also integrates AdGuard DNS resolution on Gateway nodes to block ad/tracker domains
 * before opening outbound sockets for offline mesh clients.
 */
public class PrivateNetworkFirewall {

	public interface BlockCallback {
		void onPrivateAddressBlocked(String target);
	}

	private final AtomicLong blockedAttempts = new AtomicLong(0);
	@Nullable
	private volatile AdGuardDnsResolver dnsResolver;
	@Nullable
	private volatile BlockCallback blockCallback;

	public void setDnsResolver(@Nullable AdGuardDnsResolver dnsResolver) {
		this.dnsResolver = dnsResolver;
	}

	public void setBlockCallback(@Nullable BlockCallback blockCallback) {
		this.blockCallback = blockCallback;
	}

	private void recordBlocked(String target) {
		blockedAttempts.incrementAndGet();
		BlockCallback cb = blockCallback;
		if (cb != null) cb.onPrivateAddressBlocked(target);
	}

	public long getBlockedAttempts() {
		return blockedAttempts.get();
	}

	public void validateHostAndPort(String host, int port) throws SecurityException {
		if (host == null || host.trim().isEmpty()) {
			recordBlocked("<empty>");
			throw new SecurityException("Empty destination host blocked");
		}
		if (port <= 0 || port > 65535) {
			recordBlocked(host + ":" + port);
			throw new SecurityException("Invalid destination port blocked: " + port);
		}
		String lower = host.trim().toLowerCase();
		if (lower.equals("localhost") || lower.endsWith(".local")
				|| lower.endsWith(".internal") || lower.endsWith(".lan")
				|| lower.endsWith(".home.arpa")) {
			recordBlocked(host);
			throw new SecurityException("Local hostname blocked by LAN firewall: " + host);
		}
	}

	public void validateAddress(InetAddress address) throws SecurityException {
		if (address == null) {
			recordBlocked("<null>");
			throw new SecurityException("Null InetAddress blocked");
		}
		if (isBlockedAddress(address)) {
			recordBlocked(address.getHostAddress());
			throw new SecurityException("Private/local network IP blocked: " + address.getHostAddress());
		}
	}

	public static boolean isBlockedAddress(InetAddress address) {
		if (address.isAnyLocalAddress()
				|| address.isLoopbackAddress()
				|| address.isLinkLocalAddress()
				|| address.isSiteLocalAddress()
				|| address.isMulticastAddress()) {
			return true;
		}
		byte[] raw = address.getAddress();
		if (address instanceof Inet4Address || raw.length == 4) {
			return isBlockedIpv4(raw);
		}
		if (address instanceof Inet6Address || raw.length == 16) {
			// Check IPv4-mapped IPv6 ::ffff:a.b.c.d
			if (isIpv4MappedIpv6(raw)) {
				byte[] v4 = new byte[4];
				System.arraycopy(raw, 12, v4, 0, 4);
				return isBlockedIpv4(v4);
			}
			// :: and ::1
			boolean allZeroExceptLast = true;
			for (int i = 0; i < 15; i++) {
				if (raw[i] != 0) {
					allZeroExceptLast = false;
					break;
				}
			}
			if (allZeroExceptLast && (raw[15] == 0 || raw[15] == 1)) {
				return true;
			}
			int firstByte = raw[0] & 0xFF;
			int secondByte = raw[1] & 0xFF;
			// fc00::/7 Unique Local Addresses (ULA)
			if ((firstByte & 0xFE) == 0xFC) {
				return true;
			}
			// fe80::/10 Link-local
			if (firstByte == 0xFE && (secondByte & 0xC0) == 0x80) {
				return true;
			}
			// ff00::/8 Multicast
			if (firstByte == 0xFF) {
				return true;
			}
		}
		return false;
	}

	private static boolean isIpv4MappedIpv6(byte[] raw) {
		if (raw.length != 16) return false;
		for (int i = 0; i < 10; i++) {
			if (raw[i] != 0) return false;
		}
		return (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF;
	}

	private static boolean isBlockedIpv4(byte[] raw) {
		if (raw.length != 4) return true;
		int b0 = raw[0] & 0xFF;
		int b1 = raw[1] & 0xFF;
		// 0.0.0.0/8 ("this network")
		if (b0 == 0) return true;
		// 10.0.0.0/8 (RFC 1918)
		if (b0 == 10) return true;
		// 100.64.0.0/10 (Carrier-grade NAT RFC 6598)
		if (b0 == 100 && b1 >= 64 && b1 <= 127) return true;
		// 127.0.0.0/8 (Loopback)
		if (b0 == 127) return true;
		// 169.254.0.0/16 (Link-local)
		if (b0 == 169 && b1 == 254) return true;
		// 172.16.0.0/12 (RFC 1918)
		if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
		// 192.0.0.0/24, 192.0.2.0/24 (IETF / TEST-NET)
		if (b0 == 192 && b1 == 0) return true;
		// 192.168.0.0/16 (RFC 1918)
		if (b0 == 192 && b1 == 168) return true;
		// 224.0.0.0/4 (Multicast) & 240.0.0.0/4 (Reserved/Broadcast)
		if (b0 >= 224) return true;
		return false;
	}

	public Socket resolveAndConnect(String host, int port, int connectTimeoutMs)
			throws IOException, SecurityException {
		validateHostAndPort(host, port);
		InetAddress[] resolved;
		AdGuardDnsResolver resolver = this.dnsResolver;
		if (resolver != null) {
			List<InetAddress> list = resolver.lookup(host);
			resolved = list.toArray(new InetAddress[0]);
		} else {
			resolved = InetAddress.getAllByName(host);
		}
		if (resolved == null || resolved.length == 0) {
			throw new IOException("DNS resolution returned no addresses for " + host);
		}
		for (InetAddress addr : resolved) {
			validateAddress(addr);
		}
		IOException lastError = null;
		for (InetAddress addr : resolved) {
			Socket socket = new Socket();
			try {
				socket.connect(new InetSocketAddress(addr, port), connectTimeoutMs);
				return socket;
			} catch (IOException e) {
				lastError = e;
				try {
					socket.close();
				} catch (IOException ignored) {
				}
			}
		}
		if (lastError != null) throw lastError;
		throw new IOException("Unable to connect to " + host + ":" + port);
	}
}
