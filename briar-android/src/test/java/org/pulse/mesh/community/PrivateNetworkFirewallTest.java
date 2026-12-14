package org.pulse.mesh.community;

import org.junit.Test;

import java.net.InetAddress;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PrivateNetworkFirewallTest {

	@Test
	public void testBlocksLoopbackAndPrivateIpv4Ranges() throws Exception {
		PrivateNetworkFirewall fw = new PrivateNetworkFirewall();
		String[] blocked = {
				"127.0.0.1", "127.10.20.30",
				"10.0.0.1", "10.255.255.254",
				"172.16.0.1", "172.31.255.254",
				"192.168.0.1", "192.168.1.254",
				"169.254.169.254",
				"100.64.0.1",
				"0.0.0.0",
				"224.0.0.1"
		};
		for (String ip : blocked) {
			InetAddress addr = InetAddress.getByName(ip);
			assertTrue("Expected blocked: " + ip, PrivateNetworkFirewall.isBlockedAddress(addr));
			boolean threw = false;
			try {
				fw.validateAddress(addr);
			} catch (SecurityException expected) {
				threw = true;
			}
			assertTrue("validateAddress must throw for " + ip, threw);
		}
		assertTrue(fw.getBlockedAttempts() >= blocked.length);
	}

	@Test
	public void testBlocksPrivateIpv6AndMappedIpv4() throws Exception {
		String[] blockedV6 = {
				"::1", "::", "fe80::1", "fc00::1", "fd12:3456::1",
				"::ffff:192.168.1.1", "::ffff:10.0.0.5", "::ffff:127.0.0.1"
		};
		for (String ip : blockedV6) {
			InetAddress addr = InetAddress.getByName(ip);
			assertTrue("Expected blocked IPv6: " + ip, PrivateNetworkFirewall.isBlockedAddress(addr));
		}
	}

	@Test
	public void testAllowsPublicIpv4AndIpv6() throws Exception {
		PrivateNetworkFirewall fw = new PrivateNetworkFirewall();
		String[] allowed = {"1.1.1.1", "8.8.8.8", "172.32.0.1", "192.169.1.1", "2606:4700:4700::1111"};
		for (String ip : allowed) {
			InetAddress addr = InetAddress.getByName(ip);
			assertFalse("Expected public allowed: " + ip, PrivateNetworkFirewall.isBlockedAddress(addr));
			fw.validateAddress(addr);
		}
	}

	@Test
	public void testBlocksTransitionIpv6PrefixesAndBenchmarkRange() throws Exception {
		String[] blocked = {
				"64:ff9b::192.168.1.1",
				"64:ff9b:1::10.0.0.1",
				"2002:c0a8:0101::1",
				"2001:0000::1",
				"0:0:0:0:0:0:c0a8:0101",
				"198.18.0.1",
				"198.19.255.254"
		};
		for (String ip : blocked) {
			InetAddress addr = InetAddress.getByName(ip);
			assertTrue("Expected blocked transition/benchmark IP: " + ip,
					PrivateNetworkFirewall.isBlockedAddress(addr));
		}
	}

	@Test
	public void testRelayPortWhitelistBlocksDangerousPorts() {
		PrivateNetworkFirewall fw = new PrivateNetworkFirewall();
		fw.setRelayPortWhitelistEnabled(true);

		fw.validateHostAndPort("example.org", 80);
		fw.validateHostAndPort("example.org", 443);
		fw.validateHostAndPort("dns.adguard-dns.com", 853);

		int[] blockedPorts = {22, 25, 445, 3389};
		for (int port : blockedPorts) {
			boolean threw = false;
			try {
				fw.validateHostAndPort("example.org", port);
			} catch (SecurityException expected) {
				threw = true;
			}
			assertTrue("Expected port " + port + " to be blocked", threw);
		}
	}
}
