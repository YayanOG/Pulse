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
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

	@Test
	public void testControlQueueImmuneToFullVoiceQueueAndPreemptsVoice() throws Exception {
		CountDownLatch writerBlocked = new CountDownLatch(1);
		CountDownLatch allowWriter = new CountDownLatch(1);
		ByteArrayOutputStream captured = new ByteArrayOutputStream();
		OutputStream blockingOut = new OutputStream() {
			private boolean firstWrite = true;

			@Override
			public void write(int b) throws IOException {
				write(new byte[]{(byte) b}, 0, 1);
			}

			@Override
			public void write(byte[] b, int off, int len) throws IOException {
				if (firstWrite) {
					firstWrite = false;
					writerBlocked.countDown();
					try {
						allowWriter.await(5, TimeUnit.SECONDS);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
				synchronized (captured) {
					captured.write(b, off, len);
				}
			}
		};

		PulsePeerNode.RelayPolicy policy = openTestPolicy(10);
		HelloPayload remote = new HelloPayload("peerV", FLAG_PULSE_NODE, 10, 512, 90, "", 0, "");
		PulsePeerNode node = new PulsePeerNode(
				"peerV", PulsePeerNode.LinkType.BLUETOOTH_CLASSIC,
				new PipedInputStream(), blockingOut, blockingOut, remote, policy);

		// First frame puts the writer thread into the blocking write
		node.sendFrame(FRAME_VOICE_OPUS_LIVE, 1, new byte[]{1, 2, 3});
		assertTrue(writerBlocked.await(2, TimeUnit.SECONDS));

		// Saturate highPriorityQueue (512 voice frames)
		for (int i = 0; i < 512; i++) {
			node.sendFrame(FRAME_VOICE_OPUS_LIVE, 1, new byte[]{(byte) i});
		}
		boolean saturated = false;
		try {
			node.sendFrame(FRAME_VOICE_OPUS_LIVE, 1, new byte[]{99});
		} catch (IOException expected) {
			saturated = true;
		}
		assertTrue("Voice queue must be saturated at 512", saturated);

		// Control frames MUST still enqueue and preempt queued voice frames
		node.sendFrame(FRAME_WINDOW_UPDATE, 7, encodeWindowUpdate(65_536));
		node.sendFrame(FRAME_PING, 0, new byte[]{42});
		assertTrue(node.getControlQueueSize() >= 2);

		allowWriter.countDown();
		Thread.sleep(200);

		byte[] bytes = captured.toByteArray();
		ByteArrayInputStream bais = new ByteArrayInputStream(bytes);
		List<Byte> types = new ArrayList<>();
		while (bais.available() > 0) {
			types.add(readFrame(bais).type);
		}
		int idxWindow = types.indexOf(FRAME_WINDOW_UPDATE);
		int idxPing = types.indexOf(FRAME_PING);
		assertTrue("FRAME_WINDOW_UPDATE must be delivered", idxWindow > 0);
		assertTrue("FRAME_PING must be delivered", idxPing > 0);
		assertTrue("Control frames must preempt the 512 queued voice frames",
				idxWindow < 10 && idxPing < 10);

		node.close();
	}

	@Test
	public void testUpgradeTransportDrainsInFlightFramesWithoutLoss() throws Exception {
		PipedOutputStream aOut1 = new PipedOutputStream();
		PipedInputStream bIn1 = new PipedInputStream(aOut1, 65_536);
		PipedOutputStream bOut1 = new PipedOutputStream();
		PipedInputStream aIn1 = new PipedInputStream(bOut1, 65_536);

		PipedOutputStream aOut2 = new PipedOutputStream();
		PipedInputStream bIn2 = new PipedInputStream(aOut2, 65_536);
		PipedOutputStream bOut2 = new PipedOutputStream();
		PipedInputStream aIn2 = new PipedInputStream(bOut2, 65_536);

		CountDownLatch serverReceivedAll = new CountDownLatch(2);
		List<byte[]> receivedPayloads = new ArrayList<>();

		PulsePeerNode.RelayPolicy policy = openTestPolicy(10);
		HelloPayload helloA = new HelloPayload("nodeA", FLAG_PULSE_NODE, 10, 512, 90, "", 0, "");
		HelloPayload helloB = new HelloPayload("nodeB", FLAG_PULSE_NODE, 10, 512, 90, "", 0, "");

		PulsePeerNode nodeA = new PulsePeerNode("nodeB", PulsePeerNode.LinkType.BLUETOOTH_BLE,
				aIn1, aOut1, aOut1, helloB, policy);
		PulsePeerNode nodeB = new PulsePeerNode("nodeA", PulsePeerNode.LinkType.BLUETOOTH_BLE,
				bIn1, bOut1, bOut1, helloA, new PulsePeerNode.RelayPolicy() {
					@Override public boolean canRelayNow() { return true; }
					@Override public void recordRelayedBytes(long bytes) {}
					@Override public TokenBucketRateLimiter getRateLimiter() { return null; }
					@Override public CommunityCacheStore getCacheStore() { return null; }
					@Override public PrivateNetworkFirewall getFirewall() { return policy.getFirewall(); }
					@Override public void onDtnBundleReceived(String fromNodeId, byte[] bundle) {}
					@Override public void onWifiUpgradeRequested(PulsePeerNode peer, HelloPayload remoteInfo) {}
					@Override public void onVoiceSignalFrame(PulsePeerNode peer, int streamId, byte[] payload) {
						synchronized (receivedPayloads) {
							receivedPayloads.add(payload);
						}
						serverReceivedAll.countDown();
					}
				});
		nodeA.startReaderLoop();
		nodeB.startReaderLoop();

		// Send in-flight frame before upgrade
		nodeA.sendFrame(FRAME_VOICE_SIGNAL, 1, "before-upgrade".getBytes(StandardCharsets.UTF_8));
		Thread.sleep(60);

		// Upgrade both sides cleanly
		nodeB.upgradeTransport(PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, bIn2, bOut2, bOut2);
		nodeA.upgradeTransport(PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, aIn2, aOut2, aOut2);

		// Send frame after upgrade on the new transport
		nodeA.sendFrame(FRAME_VOICE_SIGNAL, 2, "after-upgrade".getBytes(StandardCharsets.UTF_8));

		assertTrue("Both pre-upgrade and post-upgrade frames must arrive cleanly",
				serverReceivedAll.await(4, TimeUnit.SECONDS));
		assertEquals("before-upgrade", new String(receivedPayloads.get(0), StandardCharsets.UTF_8));
		assertEquals("after-upgrade", new String(receivedPayloads.get(1), StandardCharsets.UTF_8));

		nodeA.close();
		nodeB.close();
	}

	@Test
	public void testPerPeerMaxConcurrentStreamsLimitEnforced() throws Exception {
		ServerSocket target = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
		List<Socket> accepted = new ArrayList<>();
		Thread acceptThread = new Thread(() -> {
			while (!target.isClosed()) {
				try {
					accepted.add(target.accept());
				} catch (IOException ignored) {
					break;
				}
			}
		});
		acceptThread.setDaemon(true);
		acceptThread.start();

		PipedOutputStream aOut = new PipedOutputStream();
		PipedInputStream bIn = new PipedInputStream(aOut, 65_536);
		PipedOutputStream bOut = new PipedOutputStream();
		PipedInputStream aIn = new PipedInputStream(bOut, 65_536);

		PulsePeerNode.RelayPolicy gwPolicy = openTestPolicy(2);
		HelloPayload helloA = new HelloPayload("client", FLAG_PULSE_NODE, 10, 512, 90, "", 0, "");
		HelloPayload helloB = new HelloPayload("gw", FLAG_PULSE_NODE | FLAG_INTERNET_UPLINK,
				25, 2048, 100, "", 0, "");

		PulsePeerNode client = new PulsePeerNode("gw", PulsePeerNode.LinkType.BLUETOOTH_CLASSIC,
				aIn, aOut, aOut, helloB, gwPolicy);
		PulsePeerNode gw = new PulsePeerNode("client", PulsePeerNode.LinkType.BLUETOOTH_CLASSIC,
				bIn, bOut, bOut, helloA, gwPolicy);
		client.startReaderLoop();
		gw.startReaderLoop();

		Socket s1 = null;
		Socket s2 = null;
		try {
			s1 = client.openBlindTunnelSocket("127.0.0.1", target.getLocalPort(), 3_000);
			s2 = client.openBlindTunnelSocket("127.0.0.1", target.getLocalPort(), 3_000);
			boolean thirdRejected = false;
			try {
				Socket s3 = client.openBlindTunnelSocket("127.0.0.1", target.getLocalPort(), 3_000);
				s3.close();
			} catch (IOException expected) {
				thirdRejected = true;
			}
			assertTrue("3rd concurrent stream beyond maxStreamsPerPeer=2 must be rejected",
					thirdRejected);
		} finally {
			if (s1 != null) s1.close();
			if (s2 != null) s2.close();
			for (Socket s : accepted) {
				try { s.close(); } catch (IOException ignored) {}
			}
			client.close();
			gw.close();
			target.close();
		}
	}

	private static PulsePeerNode.RelayPolicy openTestPolicy(int maxStreamsPerPeer) {
		PrivateNetworkFirewall fw = new PrivateNetworkFirewall() {
			@Override
			public void validateAddress(InetAddress address) {
			}

			@Override
			public void validateHostAndPort(String host, int port) {
			}
		};
		return new PulsePeerNode.RelayPolicy() {
			@Override public boolean canRelayNow() { return true; }
			@Override public void recordRelayedBytes(long bytes) {}
			@Override public TokenBucketRateLimiter getRateLimiter() { return null; }
			@Override public CommunityCacheStore getCacheStore() { return null; }
			@Override public PrivateNetworkFirewall getFirewall() { return fw; }
			@Override public void onDtnBundleReceived(String fromNodeId, byte[] bundle) {}
			@Override public void onWifiUpgradeRequested(PulsePeerNode peer, HelloPayload remoteInfo) {}
			@Override public int getMaxRelayStreamsPerPeer() { return maxStreamsPerPeer; }
		};
	}
}
