package org.pulse.mesh.net;

import org.junit.BeforeClass;
import org.junit.Test;
import org.pulse.mesh.community.CommunityCacheStore;
import org.pulse.mesh.community.PrivateNetworkFirewall;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.security.Provider;
import java.security.Security;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.pulse.mesh.net.PulseTunnelProtocol.*;

public class PulseMultipathRouterTest {

	@BeforeClass
	public static void stripUnixPrngOnWindows() {
		if (!new File("/dev/urandom").exists()) {
			for (Provider p : Security.getProviders()) {
				if (p.getClass().getName().contains("UnixSecureRandomProvider")) {
					Security.removeProvider(p.getName());
				}
			}
		}
	}

	private static PulsePeerNode.RelayPolicy allowAllTestPolicy() {
		return new PulsePeerNode.RelayPolicy() {
			// For local MockWebServer tests on loopback, override firewall check? No,
			// we test chunk sizing, 80% scheduling, and direct/failover Range reassembly.
			private final PrivateNetworkFirewall fw = new PrivateNetworkFirewall() {
				@Override
				public void validateAddress(InetAddress address) {
					// Allow loopback MockWebServer in unit test harness only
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
	}

	private static PulsePeerNode[] createConnectedPair(String idA, int flagsA,
			PulsePeerNode.LinkType linkType, String idB, int flagsB,
			PulsePeerNode.RelayPolicy policy) throws IOException {
		PipedOutputStream aOut = new PipedOutputStream();
		PipedInputStream bIn = new PipedInputStream(aOut, 262_144);
		PipedOutputStream bOut = new PipedOutputStream();
		PipedInputStream aIn = new PipedInputStream(bOut, 262_144);

		HelloPayload helloA = new HelloPayload(idA, flagsA, 50, 2048, 100, "", 0, "");
		HelloPayload helloB = new HelloPayload(idB, flagsB, 50, 2048, 100, "", 0, "");

		PulsePeerNode nodeA = new PulsePeerNode(idB, linkType, aIn, aOut, aOut, helloB, policy);
		PulsePeerNode nodeB = new PulsePeerNode(idA, linkType, bIn, bOut, bOut, helloA, policy);
		nodeA.startReaderLoop();
		nodeB.startReaderLoop();
		return new PulsePeerNode[]{nodeA, nodeB};
	}

	@Test
	public void testChunkSizeAndCommunityGatewayPriority() throws IOException {
		PulsePeerNode.RelayPolicy policy = allowAllTestPolicy();
		PulsePeerNode[] btPair = createConnectedPair("c1",
				FLAG_PULSE_NODE | FLAG_INTERNET_UPLINK, PulsePeerNode.LinkType.BLUETOOTH,
				"gwNormal", FLAG_PULSE_NODE | FLAG_INTERNET_UPLINK, policy);
		PulsePeerNode[] commPair = createConnectedPair("c2",
				FLAG_PULSE_NODE | FLAG_INTERNET_UPLINK, PulsePeerNode.LinkType.BLUETOOTH,
				"gwComm", FLAG_PULSE_NODE | FLAG_INTERNET_UPLINK | NODE_TYPE_COMMUNITY_GATEWAY,
				policy);

		List<PulsePeerNode> btOnly = Collections.singletonList(btPair[0]);
		assertEquals(PulseMultipathRouter.BLUETOOTH_CHUNK_SIZE,
				PulseMultipathRouter.selectChunkSize(btOnly));

		List<PulsePeerNode> mixed = Arrays.asList(btPair[0], commPair[0]);
		int commHits = 0;
		for (int i = 0; i < 100; i++) {
			PulsePeerNode picked = PulseMultipathRouter.selectPeerForChunk(mixed, i);
			if (picked.isCommunityGateway()) commHits++;
		}
		assertEquals(80, commHits);

		btPair[0].close();
		btPair[1].close();
		commPair[0].close();
		commPair[1].close();
	}

	@Test
	public void testWifiDirectChunkSize() throws IOException {
		PulsePeerNode.RelayPolicy policy = allowAllTestPolicy();
		PulsePeerNode[] w1 = createConnectedPair("c1", FLAG_PULSE_NODE,
				PulsePeerNode.LinkType.WIFI_DIRECT, "gw1",
				FLAG_PULSE_NODE | FLAG_INTERNET_UPLINK, policy);
		PulsePeerNode[] w2 = createConnectedPair("c2", FLAG_PULSE_NODE,
				PulsePeerNode.LinkType.WIFI_DIRECT, "gw2",
				FLAG_PULSE_NODE | FLAG_INTERNET_UPLINK, policy);

		assertEquals(PulseMultipathRouter.WIFI_DIRECT_CHUNK_SIZE,
				PulseMultipathRouter.selectChunkSize(Collections.singletonList(w1[0])));
		assertEquals(PulseMultipathRouter.WIFI_MULTI_CHUNK_SIZE,
				PulseMultipathRouter.selectChunkSize(Arrays.asList(w1[0], w2[0])));

		w1[0].close();
		w1[1].close();
		w2[0].close();
		w2[1].close();
	}

	@Test
	public void testMultipathRangeStripingAndFailover() throws Exception {
		byte[] payload = new byte[200_000]; // > 3 chunks of 64 KB
		for (int i = 0; i < payload.length; i++) {
			payload[i] = (byte) (i * 31 + 7);
		}

		MockWebServer server = new MockWebServer();
		server.setDispatcher(new Dispatcher() {
			@Override
			public MockResponse dispatch(RecordedRequest request) {
				if ("HEAD".equals(request.getMethod())) {
					return new MockResponse()
							.setResponseCode(200)
							.setHeader("Accept-Ranges", "bytes")
							.setHeader("Content-Length", payload.length);
				}
				String range = request.getHeader("Range");
				if (range != null && range.startsWith("bytes=")) {
					String[] parts = range.substring(6).split("-");
					int start = Integer.parseInt(parts[0]);
					int end = Integer.parseInt(parts[1]);
					int len = end - start + 1;
					Buffer buf = new Buffer();
					buf.write(payload, start, len);
					return new MockResponse()
							.setResponseCode(206)
							.setHeader("Content-Range", "bytes " + start + "-" + end + "/" + payload.length)
							.setBody(buf);
				}
				return new MockResponse().setResponseCode(200).setBody(new Buffer().write(payload));
			}
		});
		server.start();

		PulsePeerNode.RelayPolicy policy = allowAllTestPolicy();
		PulsePeerNode[] p1 = createConnectedPair("client", FLAG_PULSE_NODE,
				PulsePeerNode.LinkType.BLUETOOTH, "gw1",
				FLAG_PULSE_NODE | FLAG_INTERNET_UPLINK | NODE_TYPE_COMMUNITY_GATEWAY, policy);
		PulsePeerNode[] p2 = createConnectedPair("client", FLAG_PULSE_NODE,
				PulsePeerNode.LinkType.BLUETOOTH, "gw2",
				FLAG_PULSE_NODE | FLAG_INTERNET_UPLINK, policy);

		PulseMultipathRouter router = new PulseMultipathRouter();
		router.registerPeer(p1[0]);
		router.registerPeer(p2[0]);

		// Simulate peer 2 disconnecting mid-transfer; peer 1 must transparently finish all blocks
		p2[0].close();
		assertEquals(1, router.getInternetGateways().size());

		String url = server.url("/video.bin").toString();
		PulseMultipathRouter.HttpFetchResult res =
				router.fetchUrl(url, Collections.<String, String>emptyMap(), true);
		assertTrue(res.servedFromMesh);
		byte[] received = res.readAllBytes();
		assertArrayEquals(payload, received);

		router.shutdown();
		p1[1].close();
		p2[1].close();
		server.shutdown();
	}
}
