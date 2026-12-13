package org.pulse.mesh.net;

import org.briarproject.briar.api.pulse.PulseDtnSyncClient;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;
import org.pulse.mesh.community.PrivateNetworkFirewall;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.UUID;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class PulseDtnManagerTest {

	@Rule
	public TemporaryFolder tempFolder = new TemporaryFolder();

	private PulseDtnManager createManager(File dir, PrivateNetworkFirewall firewall,
			int maxBundles, long maxBytes) {
		PulseMultipathRouter router = new PulseMultipathRouter();
		PulseDtnSyncClient syncClient = mock(PulseDtnSyncClient.class);
		return new PulseDtnManager(dir, router, syncClient, firewall,
				maxBundles, maxBytes);
	}

	@Test
	public void testSsrfBlocksLoopbackAndPrivateIpsAndNonHttpSchemes() {
		PrivateNetworkFirewall firewall = new PrivateNetworkFirewall();
		PulseDtnManager dtn = createManager(tempFolder.getRoot(), firewall, 100,
				PulseDtnManager.DEFAULT_MAX_STORE_BYTES);

		assertBlocked(() -> dtn.fetchForMuleGateway("http://127.0.0.1:8080/secret"));
		assertBlocked(() -> dtn.fetchForMuleGateway("http://192.168.1.1/admin"));
		assertBlocked(() -> dtn.fetchForMuleGateway("http://localhost:9000/metrics"));
		assertBlocked(() -> dtn.fetchForMuleGateway("file:///etc/passwd"));
		assertTrue(firewall.getBlockedAttempts() >= 3);
	}

	@Test
	public void testSsrfBlocksRedirectToPrivateIp() throws Exception {
		MockWebServer server = new MockWebServer();
		server.enqueue(new MockResponse()
				.setResponseCode(302)
				.addHeader("Location", "http://10.0.0.1/internal"));
		server.start(InetAddress.getByName("127.0.0.1"), 0);
		try {
			PrivateNetworkFirewall redirectTestFirewall = new PrivateNetworkFirewall() {
				@Override
				public void validateAddress(InetAddress address) throws SecurityException {
					if (address != null && address.isLoopbackAddress()) {
						return; // Allow only the local MockWebServer hop 1
					}
					super.validateAddress(address);
				}
			};
			PulseDtnManager dtn = createManager(tempFolder.getRoot(), redirectTestFirewall,
					100, PulseDtnManager.DEFAULT_MAX_STORE_BYTES);

			String startUrl = server.url("/start").toString();
			assertBlocked(() -> dtn.fetchForMuleGateway(startUrl));
			assertTrue(redirectTestFirewall.getBlockedAttempts() > 0);
		} finally {
			server.shutdown();
		}
	}

	@Test
	public void testPathTraversalBlockedInBundleIdAndDeserialize() throws Exception {
		assertFalse(PulseDtnManager.isValidBundleId("../evil"));
		assertFalse(PulseDtnManager.isValidBundleId("../../etc/passwd"));
		assertFalse(PulseDtnManager.isValidBundleId("not-a-uuid"));
		assertTrue(PulseDtnManager.isValidBundleId(UUID.randomUUID().toString()));

		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		DataOutputStream dos = new DataOutputStream(bos);
		dos.writeUTF("../evil");
		dos.writeBoolean(false);
		dos.writeInt(32);
		dos.write(new byte[32]);
		dos.writeUTF("https://example.org/");
		dos.writeInt(4);
		dos.write(new byte[]{1, 2, 3, 4});
		dos.writeLong(System.currentTimeMillis());
		dos.flush();

		try {
			PulseDtnManager.DtnBundle.deserialize(bos.toByteArray());
			fail("Expected IOException for path traversal bundleId");
		} catch (IOException expected) {
			assertTrue(expected.getMessage().contains("bundleId"));
		}
	}

	@Test
	public void testTtlExpirationAndDiskQuotaEviction() throws Exception {
		File store = tempFolder.newFolder("dtn_quota");
		PulseDtnManager dtn = createManager(store, new PrivateNetworkFirewall(),
				3, PulseDtnManager.DEFAULT_MAX_STORE_BYTES);

		long now = System.currentTimeMillis();
		String expiredId = UUID.randomUUID().toString();
		PulseDtnManager.DtnBundle expired = new PulseDtnManager.DtnBundle(
				expiredId, false, dtn.getLocalPublicKey(), "https://example.org/expired",
				new byte[]{1, 2, 3}, now - 10_000L, now - 1_000L, 6);
		byte[] expiredRaw = expired.serialize();
		dtn.handleArrivedBundle(expiredRaw);
		// Expired bundle on arrival is not stored
		assertEquals(0, dtn.getPendingCount());

		// Simulate expired bundle persisted from an earlier session -> purged on loadFromDisk()
		File expiredFile = new File(store, expiredId + ".dtn");
		try (java.io.FileOutputStream fos = new java.io.FileOutputStream(expiredFile)) {
			fos.write(expiredRaw);
		}
		assertTrue(expiredFile.exists());
		dtn = createManager(store, new PrivateNetworkFirewall(),
				3, PulseDtnManager.DEFAULT_MAX_STORE_BYTES);
		assertFalse(expiredFile.exists());

		// Store 5 valid bundles with maxStoredBundles = 3 -> oldest 2 evicted
		String[] ids = new String[5];
		for (int i = 0; i < 5; i++) {
			ids[i] = UUID.randomUUID().toString();
			long created = now + (i * 1000L);
			PulseDtnManager.DtnBundle b = new PulseDtnManager.DtnBundle(
					ids[i], false, dtn.getLocalPublicKey(),
					"https://example.org/" + i, new byte[]{1, 2, 3},
					created, created + PulseDtnManager.DEFAULT_TTL_MS, 6);
			dtn.handleArrivedBundle(b.serialize());
		}

		assertEquals(3, dtn.getPendingCount());
		assertFalse(new File(store, ids[0] + ".dtn").exists());
		assertFalse(new File(store, ids[1] + ".dtn").exists());
		assertTrue(new File(store, ids[2] + ".dtn").exists());
		assertTrue(new File(store, ids[3] + ".dtn").exists());
		assertTrue(new File(store, ids[4] + ".dtn").exists());
	}

	@Test
	public void testPerPeerDeduplicationStopsInfiniteLoops() throws Exception {
		File store = tempFolder.newFolder("dtn_dedup");
		PulseDtnManager dtn = createManager(store, new PrivateNetworkFirewall(),
				100, PulseDtnManager.DEFAULT_MAX_STORE_BYTES);

		dtn.enqueueDeferredRequest("https://example.org/news");
		PulsePeerNode peer = mock(PulsePeerNode.class);
		when(peer.getPeerId()).thenReturn("peer-alpha");
		when(peer.sendDtnBundle(any(byte[].class))).thenReturn(true);

		dtn.syncWithPeerInternal(peer, "peer-alpha");
		dtn.syncWithPeerInternal(peer, "peer-alpha");

		verify(peer, times(1)).sendDtnBundle(any(byte[].class));

		// After disconnect, a new session can sync again
		dtn.onPeerDisconnected("peer-alpha");
		dtn.syncWithPeerInternal(peer, "peer-alpha");
		verify(peer, times(2)).sendDtnBundle(any(byte[].class));
	}

	@Test
	public void testPersistentIdentityEncryptSerializeDeserializeDecryptAndFailClosed()
			throws Exception {
		File store = tempFolder.newFolder("dtn_persist");
		PulseDtnManager instanceA = createManager(store, new PrivateNetworkFirewall(),
				100, PulseDtnManager.DEFAULT_MAX_STORE_BYTES);

		byte[] plaintext = "Secret offline DTN payload for Pulse mesh".getBytes(StandardCharsets.UTF_8);
		byte[] encrypted = instanceA.encryptPayload(instanceA.getLocalPublicKey(), plaintext);
		assertFalse(java.util.Arrays.equals(plaintext, encrypted));

		PulseDtnManager.DtnBundle bundle = new PulseDtnManager.DtnBundle(
				UUID.randomUUID().toString(), true, instanceA.getLocalPublicKey(),
				"https://example.org/article", encrypted, System.currentTimeMillis());
		byte[] wire = bundle.serialize();
		PulseDtnManager.DtnBundle deserialized = PulseDtnManager.DtnBundle.deserialize(wire);

		// Reconstruct manager from same store directory -> keypair must persist
		PulseDtnManager instanceB = createManager(store, new PrivateNetworkFirewall(),
				100, PulseDtnManager.DEFAULT_MAX_STORE_BYTES);
		assertArrayEquals(instanceA.getLocalPublicKey(), instanceB.getLocalPublicKey());
		byte[] decrypted = instanceB.decryptPayload(deserialized.encryptedPayload);
		assertArrayEquals(plaintext, decrypted);

		// Tampering ciphertext must fail GCM authentication
		byte[] tampered = deserialized.encryptedPayload.clone();
		tampered[tampered.length - 1] ^= 0x01;
		try {
			instanceB.decryptPayload(tampered);
			fail("Expected GeneralSecurityException on tampered GCM tag");
		} catch (GeneralSecurityException expected) {
		}

		// Invalid peer public key must throw instead of returning plaintext
		try {
			instanceB.encryptPayload(new byte[3], plaintext);
			fail("Expected GeneralSecurityException on invalid key length");
		} catch (GeneralSecurityException expected) {
		}
		try {
			instanceB.encryptPayload(new byte[32], plaintext);
			fail("Expected GeneralSecurityException on all-zero public key");
		} catch (GeneralSecurityException expected) {
		}
	}

	@FunctionalInterface
	private interface ThrowingAction {
		void run() throws Exception;
	}

	private static void assertBlocked(ThrowingAction action) {
		try {
			action.run();
			fail("Expected SSRF block exception");
		} catch (SecurityException expected) {
		} catch (IOException expected) {
			assertTrue("Expected SecurityException cause, got: " + expected,
					expected.getCause() instanceof SecurityException);
		} catch (Exception other) {
			fail("Unexpected exception type: " + other);
		}
	}
}
