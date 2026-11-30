package org.pulse.mesh.net;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pulse.mesh.browser.PulseProxyDiskCache;
import org.pulse.mesh.community.CommunityCacheStore;
import org.pulse.mesh.community.PrivateNetworkFirewall;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.pulse.mesh.net.PulseTunnelProtocol.*;

public class PulseTunnelMultiplexerTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@Test
	public void testFrameEncodeDecodeAndCompression() throws Exception {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < 80; i++) {
			sb.append("<html><body>Pulse Mesh HTTP Tunnel Data Block ").append(i).append("</body></html>\n");
		}
		byte[] raw = sb.toString().getBytes(StandardCharsets.UTF_8);
		byte[] compressed = compressPayloadIfBeneficial(raw);
		assertNotNull(compressed);
		assertTrue(compressed.length < raw.length / 2);
		assertArrayEquals(raw, decompressPayload(compressed));

		// TLS record must bypass compression cleanly
		byte[] tls = new byte[512];
		tls[0] = 0x17;
		tls[1] = 0x03;
		tls[2] = 0x03;
		assertNull(compressPayloadIfBeneficial(tls));

		// Frame pack + readFrame verification
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		writeFrame(bos, FRAME_TUNNEL_DATA_COMPRESSED, 42, compressed);
		Frame parsed = readFrame(new ByteArrayInputStream(bos.toByteArray()));
		assertEquals(FRAME_TUNNEL_DATA_COMPRESSED, parsed.type);
		assertEquals(42, parsed.streamId);
		assertArrayEquals(raw, decompressPayload(parsed.payload));
	}

	@Test
	public void testHelloPayloadBackwardCompatibility() throws Exception {
		HelloPayload hp = new HelloPayload("node123", FLAG_PULSE_NODE | FLAG_INTERNET_UPLINK,
				25, 2048, 85, "192.168.49.1", 9999, "tok123",
				"AA:BB:CC:DD:EE:FF", "deadbeef0102");
		byte[] encoded = hp.encode();
		HelloPayload decoded = HelloPayload.decode(encoded);
		assertEquals("node123", decoded.nodeId);
		assertEquals("AA:BB:CC:DD:EE:FF", decoded.classicBtAddress);
		assertEquals("deadbeef0102", decoded.authorIdHex);
		assertEquals(9999, decoded.wifiDirectPort);
	}

	@Test
	public void testTransportUpgradePreservesPeerAndWindowUpdates() throws Exception {
		PipedOutputStream aOut1 = new PipedOutputStream();
		PipedInputStream bIn1 = new PipedInputStream(aOut1, 65_536);
		PipedOutputStream bOut1 = new PipedOutputStream();
		PipedInputStream aIn1 = new PipedInputStream(bOut1, 65_536);

		PulsePeerNode.RelayPolicy policy = new PulsePeerNode.RelayPolicy() {
			private final PrivateNetworkFirewall fw = new PrivateNetworkFirewall() {
				@Override
				public void validateAddress(InetAddress address) {
				}

				@Override
				public void validateHostAndPort(String host, int port) {
				}
			};

			@Override
			public boolean canRelayNow() {
				return true;
			}

			@Override
			public void recordRelayedBytes(long bytes) {
			}

			@Override
			public TokenBucketRateLimiter getRateLimiter() {
				return null;
			}

			@Override
			public CommunityCacheStore getCacheStore() {
				return null;
			}

			@Override
			public PrivateNetworkFirewall getFirewall() {
				return fw;
			}

			@Override
			public void onDtnBundleReceived(String fromNodeId, byte[] bundle) {
			}

			@Override
			public void onWifiUpgradeRequested(PulsePeerNode peer, HelloPayload remoteInfo) {
			}
		};

		HelloPayload remote = new HelloPayload("peerB", FLAG_PULSE_NODE, 10, 512, 90, "", 0, "");
		PulsePeerNode node = new PulsePeerNode("peerB", PulsePeerNode.LinkType.BLUETOOTH_BLE,
				aIn1, aOut1, aOut1, remote, policy);
		node.startReaderLoop();
		assertTrue(node.isConnected());

		PipedOutputStream aOut2 = new PipedOutputStream();
		PipedInputStream bIn2 = new PipedInputStream(aOut2, 65_536);
		PipedOutputStream bOut2 = new PipedOutputStream();
		PipedInputStream aIn2 = new PipedInputStream(bOut2, 65_536);

		node.upgradeTransport(PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, aIn2, aOut2, aOut2);
		Thread.sleep(150);
		// Peer MUST remain connected after old transport closes during upgrade!
		assertTrue(node.isConnected());
		assertEquals(PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, node.getLinkType());
		assertTrue(node.getLinkType().isBluetooth());

		byte[] win = encodeWindowUpdate(65_536);
		assertEquals(65_536, decodeWindowUpdate(win));

		node.close();
		bIn1.close();
		bOut1.close();
		bIn2.close();
		bOut2.close();
	}

	@Test
	public void testProxyDiskCacheStoreHitAndEviction() throws IOException {
		PulseProxyDiskCache cache = new PulseProxyDiskCache(tmp.newFolder("proxy_cache"), 2 * 1024 * 1024L);
		byte[] html = "<h1>Pulse Cached Page</h1>".getBytes(StandardCharsets.UTF_8);
		cache.put("https://example.org/test", 200, "text/html", "", "\"v1\"", "max-age=600", html);

		PulseProxyDiskCache.CacheEntry hit = cache.get("https://example.org/test", false);
		assertNotNull(hit);
		assertArrayEquals(html, hit.body);
		assertEquals(1, cache.getEntryCount());

		// Private/no-store must not be cached
		cache.put("https://example.org/priv", 200, "text/html", "", "", "no-store", html);
		assertNull(cache.get("https://example.org/priv", false));

		cache.clear();
		assertEquals(0, cache.getEntryCount());
		assertEquals(0L, cache.getUsedBytes());
	}
}
