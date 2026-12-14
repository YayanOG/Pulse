package org.pulse.mesh.browser;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.pulse.mesh.community.CommunityCacheStore;
import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.community.PrivateNetworkFirewall;
import org.pulse.mesh.net.AdGuardDnsResolver;
import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.net.PulsePeerNode;
import org.pulse.mesh.net.PulseTunnelProtocol;
import org.pulse.mesh.net.TokenBucketRateLimiter;
import org.pulse.mesh.settings.PulsePreferences;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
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
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.pulse.mesh.net.PulseTunnelProtocol.FLAG_INTERNET_UPLINK;
import static org.pulse.mesh.net.PulseTunnelProtocol.FLAG_PULSE_NODE;

public class PulseLocalHttpProxyTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	private static PulsePeerNode.RelayPolicy openRelayPolicy(AtomicInteger opened,
			AtomicInteger closed, CountDownLatch closeLatch) {
		PrivateNetworkFirewall allowLoopbackFw = new PrivateNetworkFirewall() {
			@Override
			public void validateHostAndPort(String host, int port) {
			}

			@Override
			public void validateAddress(InetAddress address) {
			}
		};
		return new PulsePeerNode.RelayPolicy() {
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
				return allowLoopbackFw;
			}

			@Override
			public void onDtnBundleReceived(String fromNodeId, byte[] bundle) {
			}

			@Override
			public void onWifiUpgradeRequested(PulsePeerNode peer,
					PulseTunnelProtocol.HelloPayload remoteInfo) {
			}

			@Override
			public void onPeerRelaySessionOpened(String peerId) {
				opened.incrementAndGet();
			}

			@Override
			public void onPeerRelaySessionClosed(String peerId, int remainingStreams) {
				closed.incrementAndGet();
				closeLatch.countDown();
			}
		};
	}

	@Test
	public void testEvictsIdleLruConnectTunnelAndClosesRemoteOnClientEof() throws Exception {
		AtomicInteger remoteOpened = new AtomicInteger();
		AtomicInteger remoteClosed = new AtomicInteger();
		CountDownLatch firstRemoteClosed = new CountDownLatch(1);

		// Local echo/sink target representing remote TLS destination
		ServerSocket targetServer = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
		List<Socket> targetSockets = new ArrayList<>();
		Thread targetAccept = new Thread(() -> {
			while (!targetServer.isClosed()) {
				try {
					Socket s = targetServer.accept();
					synchronized (targetSockets) {
						targetSockets.add(s);
					}
					Thread drain = new Thread(() -> {
						try {
							byte[] buf = new byte[1024];
							while (s.getInputStream().read(buf) != -1) {
								// sink
							}
						} catch (IOException ignored) {
						}
					});
					drain.setDaemon(true);
					drain.start();
				} catch (IOException ignored) {
					break;
				}
			}
		}, "TestTargetAccept");
		targetAccept.setDaemon(true);
		targetAccept.start();

		PipedOutputStream clientOut = new PipedOutputStream();
		PipedInputStream gwIn = new PipedInputStream(clientOut, 131_072);
		PipedOutputStream gwOut = new PipedOutputStream();
		PipedInputStream clientIn = new PipedInputStream(gwOut, 131_072);

		PulseTunnelProtocol.HelloPayload helloClient = new PulseTunnelProtocol.HelloPayload(
				"client-1", FLAG_PULSE_NODE, 10, 512, 90, "", 0, "");
		PulseTunnelProtocol.HelloPayload helloGw = new PulseTunnelProtocol.HelloPayload(
				"gw-1", FLAG_PULSE_NODE | FLAG_INTERNET_UPLINK, 25, 2048, 100, "", 0, "");

		PulsePeerNode.RelayPolicy policy = openRelayPolicy(
				remoteOpened, remoteClosed, firstRemoteClosed);
		PulsePeerNode clientNode = new PulsePeerNode(
				"gw-1", PulsePeerNode.LinkType.BLUETOOTH_CLASSIC,
				clientIn, clientOut, clientOut, helloGw, policy);
		PulsePeerNode gwNode = new PulsePeerNode(
				"client-1", PulsePeerNode.LinkType.BLUETOOTH_CLASSIC,
				gwIn, gwOut, gwOut, helloClient, policy);
		clientNode.startReaderLoop();
		gwNode.startReaderLoop();

		PulseMultipathRouter router = new PulseMultipathRouter();
		router.registerPeer(clientNode);

		CommunityServerManager csm = mock(CommunityServerManager.class);
		when(csm.hasSystemInternetUplink()).thenReturn(false);

		PulseShieldEngine shield = new PulseShieldEngine(
				new java.io.ByteArrayInputStream(new byte[0]));
		AdGuardDnsResolver dns = new AdGuardDnsResolver(false);
		PulsePreferences prefs = mock(PulsePreferences.class);
		when(prefs.getBtMaxConcurrentStreams()).thenReturn(2);

		PulseProxyDiskCache diskCache = mock(PulseProxyDiskCache.class);

		PulseLocalHttpProxy proxy = new PulseLocalHttpProxy(
				router, csm, shield, dns, diskCache, prefs);
		// Short idle eviction threshold (150ms) and 15s wait timeout so test fails fast if it blocks
		proxy.setBtSlotTimeoutsForTest(150L, 15_000L);
		int proxyPort = proxy.startIfNeeded();

		int targetPort = targetServer.getLocalPort();
		List<Socket> proxyClients = new ArrayList<>();
		try {
			// Fill limit (2) idle CONNECT tunnels
			for (int i = 0; i < 2; i++) {
				Socket c = new Socket("127.0.0.1", proxyPort);
				c.setSoTimeout(5_000);
				OutputStream os = c.getOutputStream();
				os.write(("CONNECT 127.0.0.1:" + targetPort + " HTTP/1.1\r\nHost: 127.0.0.1:"
						+ targetPort + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
				os.flush();
				BufferedReader br = new BufferedReader(
						new InputStreamReader(c.getInputStream(), StandardCharsets.ISO_8859_1));
				String line = br.readLine();
				assertTrue("Expected 200 Connection Established, got " + line,
						line != null && line.contains("200"));
				proxyClients.add(c);
			}
			assertEquals(2, proxy.getActiveBtSlotCount());

			// Wait past idleEvictMs (150ms)
			Thread.sleep(250L);

			// Open limit + 1 CONNECT tunnel; must evict LRU idle tunnel immediately without 25s stall
			long t0 = System.currentTimeMillis();
			Socket third = new Socket("127.0.0.1", proxyPort);
			third.setSoTimeout(5_000);
			OutputStream os3 = third.getOutputStream();
			os3.write(("CONNECT 127.0.0.1:" + targetPort + " HTTP/1.1\r\nHost: 127.0.0.1:"
					+ targetPort + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
			os3.flush();
			BufferedReader br3 = new BufferedReader(
					new InputStreamReader(third.getInputStream(), StandardCharsets.ISO_8859_1));
			String line3 = br3.readLine();
			long elapsedMs = System.currentTimeMillis() - t0;
			assertTrue("Expected 200 on 3rd tunnel, got " + line3,
					line3 != null && line3.contains("200"));
			assertTrue("LRU eviction should complete quickly, took " + elapsedMs + "ms",
					elapsedMs < 3_000L);
			proxyClients.add(third);

			// Closing all local client sockets must close remote tunnels and release all BT slots
			for (Socket c : proxyClients) {
				c.close();
			}
			assertTrue("Remote relay sessions must close on client EOF",
					firstRemoteClosed.await(4, TimeUnit.SECONDS));
			long closeDeadline = System.currentTimeMillis() + 3_000L;
			while (remoteClosed.get() < 3 && System.currentTimeMillis() < closeDeadline) {
				Thread.sleep(25L);
			}
			assertEquals("All 3 remote relay sessions must close without leaking",
					3, remoteClosed.get());

			long deadline = System.currentTimeMillis() + 3_000L;
			while (proxy.getActiveBtSlotCount() > 0 && System.currentTimeMillis() < deadline) {
				Thread.sleep(25L);
			}
			assertEquals("All BT slots must be released without leaking",
					0, proxy.getActiveBtSlotCount());
		} finally {
			for (Socket c : proxyClients) {
				try {
					c.close();
				} catch (IOException ignored) {
				}
			}
			synchronized (targetSockets) {
				for (Socket s : targetSockets) {
					try {
						s.close();
					} catch (IOException ignored) {
					}
				}
			}
			proxy.close();
			router.shutdown();
			gwNode.close();
			targetServer.close();
		}
	}
}
