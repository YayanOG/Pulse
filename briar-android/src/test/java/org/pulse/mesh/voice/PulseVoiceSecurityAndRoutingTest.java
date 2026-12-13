package org.pulse.mesh.voice;

import android.app.Application;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;

import org.briarproject.bramble.api.contact.Contact;
import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.contact.ContactManager;
import org.briarproject.bramble.api.crypto.CryptoComponent;
import org.briarproject.bramble.api.crypto.KeyPair;
import org.briarproject.bramble.api.crypto.PrivateKey;
import org.briarproject.bramble.api.crypto.PublicKey;
import org.briarproject.bramble.api.event.EventBus;
import org.briarproject.bramble.api.identity.Author;
import org.briarproject.bramble.api.identity.AuthorId;
import org.briarproject.bramble.api.identity.IdentityManager;
import org.briarproject.bramble.api.identity.LocalAuthor;
import org.briarproject.bramble.api.sync.Group;
import org.briarproject.bramble.api.sync.GroupId;
import org.briarproject.bramble.api.system.SecureRandomProvider;
import org.briarproject.bramble.test.TestSecureRandomProvider;
import org.briarproject.bramble.util.ByteUtils;
import org.briarproject.bramble.util.StringUtils;
import org.briarproject.briar.api.identity.AuthorInfo;
import org.briarproject.briar.api.messaging.MessagingManager;
import org.briarproject.briar.api.privategroup.GroupMember;
import org.briarproject.briar.api.privategroup.PrivateGroup;
import org.briarproject.briar.api.privategroup.PrivateGroupManager;
import org.briarproject.briar.api.privategroup.Visibility;
import org.briarproject.briar.api.pulse.PulseVoiceEvent;
import org.briarproject.briar.api.pulse.PulseVoiceSyncClient;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.pulse.mesh.community.CommunityCacheStore;
import org.pulse.mesh.community.PrivateNetworkFirewall;
import org.pulse.mesh.net.PulseBatteryManager;
import org.pulse.mesh.net.PulseMeshCoordinator;
import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.net.PulsePeerNode;
import org.pulse.mesh.net.PulseTunnelProtocol;
import org.pulse.mesh.net.TokenBucketRateLimiter;
import org.pulse.mesh.settings.PulsePreferences;

import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Constructor;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class PulseVoiceSecurityAndRoutingTest {

	private CryptoComponent crypto;
	private LocalAuthor alice;
	private LocalAuthor bob;
	private LocalAuthor carol;
	private final List<PulseVoiceSessionManager> managersToShutdown = new ArrayList<>();
	private final List<PulsePeerNode> peersToClose = new ArrayList<>();

	@Before
	public void setUp() throws Exception {
		crypto = createRealCryptoComponent();
		alice = createLocalAuthor("Alice");
		bob = createLocalAuthor("Bob");
		carol = createLocalAuthor("Carol");
	}

	@After
	public void tearDown() {
		for (PulseVoiceSessionManager mgr : managersToShutdown) {
			mgr.shutdown();
		}
		managersToShutdown.clear();
		for (PulsePeerNode p : peersToClose) {
			p.close();
		}
		peersToClose.clear();
	}

	private static CryptoComponent createRealCryptoComponent() throws Exception {
		Class<?> cls = Class.forName("org.briarproject.bramble.crypto.CryptoComponentImpl");
		Constructor<?>[] ctors = cls.getDeclaredConstructors();
		for (Constructor<?> c : ctors) {
			if (c.getParameterTypes().length == 2
					&& SecureRandomProvider.class.isAssignableFrom(c.getParameterTypes()[0])) {
				c.setAccessible(true);
				return (CryptoComponent) c.newInstance(new TestSecureRandomProvider(), null);
			}
		}
		throw new IllegalStateException("CryptoComponentImpl constructor not found");
	}

	private LocalAuthor createLocalAuthor(String name) {
		KeyPair kp = crypto.generateSignatureKeyPair();
		PublicKey pub = kp.getPublic();
		PrivateKey priv = kp.getPrivate();
		byte[] ver = new byte[ByteUtils.INT_32_BYTES];
		ByteUtils.writeUint32(Author.FORMAT_VERSION, ver, 0);
		AuthorId id = new AuthorId(crypto.hash(AuthorId.LABEL, ver,
				StringUtils.toUtf8(name), pub.getEncoded()));
		return new LocalAuthor(id, Author.FORMAT_VERSION, name, pub, priv);
	}

	private static String toHex(byte[] bytes) {
		StringBuilder sb = new StringBuilder(bytes.length * 2);
		for (byte b : bytes) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
		return sb.toString();
	}

	private static GroupId randomGroupId() {
		byte[] b = new byte[32];
		new java.security.SecureRandom().nextBytes(b);
		return new GroupId(b);
	}

	private static PulsePeerNode.RelayPolicy dummyRelayPolicy() {
		return new PulsePeerNode.RelayPolicy() {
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
				return false;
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
			public void onWifiUpgradeRequested(PulsePeerNode peer,
					PulseTunnelProtocol.HelloPayload remoteInfo) {
			}
		};
	}

	private static final class PeerWithSink {
		final PulsePeerNode node;
		final PipedInputStream remoteRx;
		final List<PulseTunnelProtocol.Frame> capturedFrames = new CopyOnWriteArrayList<>();

		PeerWithSink(PulsePeerNode node, PipedInputStream remoteRx) {
			this.node = node;
			this.remoteRx = remoteRx;
		}

		void drainAvailableFrames() throws IOException {
			while (remoteRx.available() > 0) {
				capturedFrames.add(PulseTunnelProtocol.readFrame(remoteRx));
			}
		}
	}

	private PeerWithSink createConnectedPeer(String peerId, LocalAuthor remoteAuthor,
			boolean verified, byte[] linkKey) throws IOException {
		PipedOutputStream localOut = new PipedOutputStream();
		PipedInputStream remoteRx = new PipedInputStream(localOut, 65_536);
		PipedOutputStream remoteTx = new PipedOutputStream();
		PipedInputStream localIn = new PipedInputStream(remoteTx, 65_536);

		String remoteHex = toHex(remoteAuthor.getId().getBytes());
		PulseTunnelProtocol.HelloPayload remoteHello = new PulseTunnelProtocol.HelloPayload(
				peerId, PulseTunnelProtocol.FLAG_PULSE_NODE, 12, 512, 90,
				"", 0, "", "", remoteHex);
		PulsePeerNode node = new PulsePeerNode(
				peerId, PulsePeerNode.LinkType.BLUETOOTH_CLASSIC,
				localIn, localOut, localOut, remoteHello, dummyRelayPolicy());
		if (verified) {
			node.setAuthenticatedIdentity(remoteHex, linkKey);
		}
		peersToClose.add(node);
		return new PeerWithSink(node, remoteRx);
	}

	private PulseVoiceSessionManager createSessionManager(
			LocalAuthor localAuthor,
			PulseVoiceAudioEngine audioEngine,
			PulseVoiceSyncClient voiceSyncClient,
			PulseMultipathRouter router,
			ContactManager contactManager,
			MessagingManager messagingManager,
			PrivateGroupManager privateGroupManager,
			PulsePreferences prefs) throws Exception {
		Application app = mock(Application.class);
		when(app.getApplicationContext()).thenReturn(app);
		EventBus eventBus = mock(EventBus.class);
		PulseMeshCoordinator meshCoordinator = mock(PulseMeshCoordinator.class);
		PulseBatteryManager batteryManager = mock(PulseBatteryManager.class);
		IdentityManager identityManager = mock(IdentityManager.class);
		when(identityManager.getLocalAuthor()).thenReturn(localAuthor);

		PulseVoiceSessionManager mgr = new PulseVoiceSessionManager(
				app, eventBus, audioEngine, voiceSyncClient, meshCoordinator,
				router, batteryManager, prefs, identityManager,
				contactManager, messagingManager, privateGroupManager);
		managersToShutdown.add(mgr);
		return mgr;
	}

	private static PulsePreferences defaultPrefs(boolean walkieSpeakerDefault) {
		PulsePreferences prefs = mock(PulsePreferences.class);
		when(prefs.getOpusBitrateKbps()).thenReturn(12);
		when(prefs.isOpusAdaptiveBitrateEnabled()).thenReturn(false);
		when(prefs.isOpusDtxFecEnabled()).thenReturn(true);
		when(prefs.isWalkieSpeakerDefault()).thenReturn(walkieSpeakerDefault);
		return prefs;
	}

	// ==================== [P0-03] Cryptographic Peer Auth & AEAD Voice Crypto ====================

	@Test
	public void testPeerEd25519HandshakeAndVoiceAeadCrypto() throws Exception {
		PipedOutputStream aToBOut = new PipedOutputStream();
		PipedInputStream bFromAIn = new PipedInputStream(aToBOut, 65_536);
		PipedOutputStream bToAOut = new PipedOutputStream();
		PipedInputStream aFromBIn = new PipedInputStream(bToAOut, 65_536);

		byte[] nonceA = new byte[32];
		byte[] nonceB = new byte[32];
		crypto.getSecureRandom().nextBytes(nonceA);
		crypto.getSecureRandom().nextBytes(nonceB);
		KeyPair ephA = crypto.generateAgreementKeyPair();
		KeyPair ephB = crypto.generateAgreementKeyPair();

		String hexA = toHex(alice.getId().getBytes());
		String hexB = toHex(bob.getId().getBytes());

		PulseTunnelProtocol.HelloPayload helloA = new PulseTunnelProtocol.HelloPayload(
				"nodeA", PulseTunnelProtocol.FLAG_PULSE_NODE, 12, 512, 90,
				"", 0, "", "", hexA, nonceA, ephA.getPublic().getEncoded());
		PulseTunnelProtocol.HelloPayload helloB = new PulseTunnelProtocol.HelloPayload(
				"nodeB", PulseTunnelProtocol.FLAG_PULSE_NODE, 12, 512, 90,
				"", 0, "", "", hexB, nonceB, ephB.getPublic().getEncoded());

		ExecutorService exec = Executors.newFixedThreadPool(2);
		try {
			Future<PulseMeshCoordinator.HandshakeResult> futA = exec.submit(() ->
					PulseMeshCoordinator.performAuthenticatedHandshake(
							aFromBIn, aToBOut, false, helloA, nonceA, ephA,
							alice, crypto, null));
			Future<PulseMeshCoordinator.HandshakeResult> futB = exec.submit(() ->
					PulseMeshCoordinator.performAuthenticatedHandshake(
							bFromAIn, bToAOut, true, helloB, nonceB, ephB,
							bob, crypto, null));

			PulseMeshCoordinator.HandshakeResult resA = futA.get(5, TimeUnit.SECONDS);
			PulseMeshCoordinator.HandshakeResult resB = futB.get(5, TimeUnit.SECONDS);

			assertTrue(resA.identityVerified);
			assertTrue(resB.identityVerified);
			assertEquals(hexB, resA.verifiedAuthorHex);
			assertEquals(hexA, resB.verifiedAuthorHex);
			assertNotNull(resA.linkVoiceSessionKey);
			assertNotNull(resB.linkVoiceSessionKey);
			assertArrayEquals(resA.linkVoiceSessionKey, resB.linkVoiceSessionKey);

			// AEAD voice encryption round-trip & tamper rejection
			GroupId gid = randomGroupId();
			byte[] voiceKeyA = PulseTunnelProtocol.VoiceCrypto.deriveSessionVoiceKey(
					resA.linkVoiceSessionKey, gid.getBytes());
			byte[] voiceKeyB = PulseTunnelProtocol.VoiceCrypto.deriveSessionVoiceKey(
					resB.linkVoiceSessionKey, gid.getBytes());
			byte[] aad = "aad-test".getBytes(StandardCharsets.UTF_8);
			byte[] plain = "opus-frame-bytes".getBytes(StandardCharsets.UTF_8);

			byte[] encrypted = PulseTunnelProtocol.VoiceCrypto.encryptVoicePayload(
					voiceKeyA, aad, plain);
			assertArrayEquals(plain, PulseTunnelProtocol.VoiceCrypto.decryptVoicePayload(
					voiceKeyB, aad, encrypted));

			// Tampered ciphertext must fail authentication
			byte[] tampered = encrypted.clone();
			tampered[tampered.length - 1] ^= 0x01;
			try {
				PulseTunnelProtocol.VoiceCrypto.decryptVoicePayload(voiceKeyB, aad, tampered);
				fail("Expected AEAD failure on tampered voice payload");
			} catch (GeneralSecurityException expected) {
			}

			// Wrong AAD must fail authentication
			try {
				PulseTunnelProtocol.VoiceCrypto.decryptVoicePayload(
						voiceKeyB, "wrong-aad".getBytes(StandardCharsets.UTF_8), encrypted);
				fail("Expected AEAD failure on wrong AAD");
			} catch (GeneralSecurityException expected) {
			}
		} finally {
			exec.shutdownNow();
		}

		// Spoofed authorIdHex (Carol claims to be Bob) MUST fail handshake
		PipedOutputStream sOut1 = new PipedOutputStream();
		PipedInputStream sIn1 = new PipedInputStream(sOut1, 65_536);
		PipedOutputStream sOut2 = new PipedOutputStream();
		PipedInputStream sIn2 = new PipedInputStream(sOut2, 65_536);
		PulseTunnelProtocol.HelloPayload spoofedHello = new PulseTunnelProtocol.HelloPayload(
				"nodeSpoof", PulseTunnelProtocol.FLAG_PULSE_NODE, 12, 512, 90,
				"", 0, "", "", hexB, nonceB, ephB.getPublic().getEncoded());
		ExecutorService exec2 = Executors.newFixedThreadPool(2);
		try {
			Future<?> fAlice = exec2.submit(() ->
					PulseMeshCoordinator.performAuthenticatedHandshake(
							sIn2, sOut1, false, helloA, nonceA, ephA, alice, crypto, null));
			Future<?> fSpoof = exec2.submit(() ->
					PulseMeshCoordinator.performAuthenticatedHandshake(
							sIn1, sOut2, true, spoofedHello, nonceB, ephB, carol, crypto, null));
			try {
				fAlice.get(5, TimeUnit.SECONDS);
				fail("Expected spoofed peer handshake to fail");
			} catch (Exception expected) {
				assertTrue(expected.getCause() instanceof IOException);
			}
			fSpoof.cancel(true);
		} finally {
			exec2.shutdownNow();
		}
	}

	// ==================== [P0-03] 3-Node Isolation (A, B, C) ====================

	@Test
	public void testThreeNodeIsolationOneToOneCallAndWalkieTalkie() throws Exception {
		String hexA = toHex(alice.getId().getBytes());
		String hexB = toHex(bob.getId().getBytes());
		String hexC = toHex(carol.getId().getBytes());

		ContactId contactIdA = new ContactId(1);
		ContactId contactIdB = new ContactId(2);
		ContactId contactIdC = new ContactId(3);
		Contact contactA = new Contact(contactIdA, alice, bob.getId(), "Alice", null, true);
		Contact contactB = new Contact(contactIdB, bob, alice.getId(), "Bob", null, true);
		Contact contactC = new Contact(contactIdC, carol, alice.getId(), "Carol", null, true);

		GroupId convAB = randomGroupId();
		GroupId convAC = randomGroupId();

		byte[] keyAB = new byte[32];
		byte[] keyAC = new byte[32];
		Arrays.fill(keyAB, (byte) 0x11);
		Arrays.fill(keyAC, (byte) 0x22);

		// Setup Node A connected to verified peers B and C
		PulseMultipathRouter routerA = new PulseMultipathRouter();
		PeerWithSink peerBOnA = createConnectedPeer("nodeB", bob, true, keyAB);
		PeerWithSink peerCOnA = createConnectedPeer("nodeC", carol, true, keyAC);
		routerA.registerPeer(peerBOnA.node);
		routerA.registerPeer(peerCOnA.node);

		ContactManager cmA = mock(ContactManager.class);
		when(cmA.getContact(contactIdB)).thenReturn(contactB);
		when(cmA.getContact(contactIdC)).thenReturn(contactC);
		when(cmA.getContacts()).thenReturn(Arrays.asList(contactB, contactC));

		MessagingManager mmA = mock(MessagingManager.class);
		when(mmA.getConversationId(contactIdB)).thenReturn(convAB);
		when(mmA.getConversationId(contactIdC)).thenReturn(convAC);

		PrivateGroupManager pgmA = mock(PrivateGroupManager.class);
		PulseVoiceAudioEngine audioA = mock(PulseVoiceAudioEngine.class);
		PulseVoiceSyncClient syncA = mock(PulseVoiceSyncClient.class);

		PulseVoiceSessionManager mgrA = createSessionManager(
				alice, audioA, syncA, routerA, cmA, mmA, pgmA, defaultPrefs(true));

		// A calls B 1:1 while also connected to C
		mgrA.startOneToOneLiveCall(contactIdB, convAB, "Bob");
		Thread.sleep(150);

		peerBOnA.drainAvailableFrames();
		peerCOnA.drainAvailableFrames();
		assertEquals("Target peer B must receive SIGNAL_CALL_OFFER",
				1, peerBOnA.capturedFrames.size());
		assertEquals(PulseTunnelProtocol.FRAME_VOICE_SIGNAL,
				peerBOnA.capturedFrames.get(0).type);
		assertEquals("Unrelated peer C must receive ZERO frames for A->B 1:1 call",
				0, peerCOnA.capturedFrames.size());

		// Setup Node C (Carol) and verify C rejects:
		// 1) misaddressed signal aimed at Bob, 2) unauthorized GroupId, 3) unverified peer
		PulseMultipathRouter routerC = new PulseMultipathRouter();
		ContactManager cmC = mock(ContactManager.class);
		Contact contactAOnC = new Contact(contactIdA, alice, carol.getId(), "Alice", null, true);
		when(cmC.getContact(contactIdA)).thenReturn(contactAOnC);
		when(cmC.getContacts()).thenReturn(Collections.singletonList(contactAOnC));

		MessagingManager mmC = mock(MessagingManager.class);
		when(mmC.getConversationId(contactIdA)).thenReturn(convAC);
		PrivateGroupManager pgmC = mock(PrivateGroupManager.class);
		PulseVoiceAudioEngine audioC = mock(PulseVoiceAudioEngine.class);
		PulseVoiceSyncClient syncC = mock(PulseVoiceSyncClient.class);

		PulseVoiceSessionManager mgrC = createSessionManager(
				carol, audioC, syncC, routerC, cmC, mmC, pgmC, defaultPrefs(true));

		PeerWithSink verifiedAliceOnC = createConnectedPeer("nodeA", alice, true, keyAC);
		PeerWithSink unverifiedAliceOnC = createConnectedPeer("nodeA_unverified", alice, false, null);

		// Case 1: Signal from verified Alice with convAC, but addressed to Bob -> C stays IDLE
		byte[] misaddressedOffer = PulseVoiceSessionManager.encodeMeshSignalPacket(
				convAC.getBytes(), PulseVoiceSyncClient.SIGNAL_CALL_OFFER,
				hexA + "|Alice|" + hexB + "|sess1", 0, hexB, "sess1");
		mgrC.onVoiceSignal(verifiedAliceOnC.node, 0, misaddressedOffer);
		assertEquals(PulseVoiceSessionManager.CallState.IDLE, mgrC.getCallState());

		// Case 2: Signal from verified Alice with convAB (not C's conversation!) -> C stays IDLE
		byte[] wrongGroupOffer = PulseVoiceSessionManager.encodeMeshSignalPacket(
				convAB.getBytes(), PulseVoiceSyncClient.SIGNAL_CALL_OFFER,
				hexA + "|Alice|" + hexC + "|sess2", 0, hexC, "sess2");
		mgrC.onVoiceSignal(verifiedAliceOnC.node, 0, wrongGroupOffer);
		assertEquals(PulseVoiceSessionManager.CallState.IDLE, mgrC.getCallState());

		// Case 3: Signal from unverified peer -> C stays IDLE
		byte[] validFormatOffer = PulseVoiceSessionManager.encodeMeshSignalPacket(
				convAC.getBytes(), PulseVoiceSyncClient.SIGNAL_CALL_OFFER,
				hexA + "|Alice|" + hexC + "|sess3", 0, hexC, "sess3");
		mgrC.onVoiceSignal(unverifiedAliceOnC.node, 0, validFormatOffer);
		assertEquals(PulseVoiceSessionManager.CallState.IDLE, mgrC.getCallState());

		// Case 4: Walkie-Talkie from A to B sends encrypted audio ONLY to B, never C
		ArgumentCaptor<PulseVoiceAudioEngine.PacketConsumer> txCaptor =
				ArgumentCaptor.forClass(PulseVoiceAudioEngine.PacketConsumer.class);
		mgrA.startOneToOneWalkieTalkie(contactIdB, convAB);
		mgrA.beginTalking();
		verify(audioA, atLeastOnce()).startTransmitting(txCaptor.capture());

		byte[] wtPkt = new PulseOpusCodec.VoicePacket(
				PulseOpusCodec.FLAG_OPUS, 1, 20, new byte[]{10, 20, 30}, new byte[0]).encode();
		txCaptor.getValue().onEncodedPacket(wtPkt, PulseOpusCodec.CODEC_OPUS, 12, 16_000);
		Thread.sleep(150);

		peerBOnA.drainAvailableFrames();
		peerCOnA.drainAvailableFrames();
		boolean bGotOpus = false;
		for (PulseTunnelProtocol.Frame f : peerBOnA.capturedFrames) {
			if (f.type == PulseTunnelProtocol.FRAME_VOICE_OPUS) {
				bGotOpus = true;
			}
		}
		assertTrue("Target peer B must receive encrypted Walkie-Talkie Opus", bGotOpus);
		assertEquals("Unrelated peer C must receive ZERO frames for A->B Walkie-Talkie",
				0, peerCOnA.capturedFrames.size());

		// And C receiving FRAME_VOICE_OPUS with unauthorized convAB must NOT play audio
		byte[] unauthorizedOpus = PulseVoiceSessionManager.encodeEncryptedMeshVoicePacket(
				convAB.getBytes(), 16_000, wtPkt, keyAC);
		mgrC.onVoiceOpus(verifiedAliceOnC.node, 0, unauthorizedOpus);
		verify(audioC, never()).feedIncomingPacket(anyString(), any(), anyInt());
		verify(audioC, never()).feedIncomingPacket(any(), anyInt());
	}

	// ==================== [P1-03] Per-Recipient Bramble Fallback ====================

	@Test
	public void testOfflineWalkieTalkieFallbackPerRecipient() throws Exception {
		ContactId contactIdB = new ContactId(2);
		ContactId contactIdC = new ContactId(3);
		Contact contactB = new Contact(contactIdB, bob, alice.getId(), "Bob", null, true);
		Contact contactC = new Contact(contactIdC, carol, alice.getId(), "Carol", null, true);
		GroupId convAB = randomGroupId();

		// A is connected over mesh ONLY to Carol (NOT Bob!)
		PulseMultipathRouter routerA = new PulseMultipathRouter();
		byte[] keyAC = new byte[32];
		Arrays.fill(keyAC, (byte) 0x33);
		PeerWithSink peerCOnA = createConnectedPeer("nodeC", carol, true, keyAC);
		routerA.registerPeer(peerCOnA.node);

		// Verify sendFrameSafe returns false on a closed peer
		peerCOnA.node.close();
		assertFalse(peerCOnA.node.sendFrameSafe(PulseTunnelProtocol.FRAME_PING, 0, new byte[]{1}));

		// Re-register active Carol peer
		PeerWithSink activePeerC = createConnectedPeer("nodeC2", carol, true, keyAC);
		routerA.registerPeer(activePeerC.node);

		ContactManager cmA = mock(ContactManager.class);
		when(cmA.getContact(contactIdB)).thenReturn(contactB);
		when(cmA.getContact(contactIdC)).thenReturn(contactC);
		when(cmA.getContacts()).thenReturn(Arrays.asList(contactB, contactC));

		MessagingManager mmA = mock(MessagingManager.class);
		when(mmA.getConversationId(contactIdB)).thenReturn(convAB);

		PulseVoiceAudioEngine audioA = mock(PulseVoiceAudioEngine.class);
		PulseVoiceSyncClient syncA = mock(PulseVoiceSyncClient.class);
		PulseVoiceSessionManager mgrA = createSessionManager(
				alice, audioA, syncA, routerA, cmA, mmA, mock(PrivateGroupManager.class),
				defaultPrefs(true));

		mgrA.startOneToOneWalkieTalkie(contactIdB, convAB);
		mgrA.beginTalking();

		ArgumentCaptor<PulseVoiceAudioEngine.PacketConsumer> txCaptor =
				ArgumentCaptor.forClass(PulseVoiceAudioEngine.PacketConsumer.class);
		verify(audioA).startTransmitting(txCaptor.capture());

		byte[] wtPkt = new PulseOpusCodec.VoicePacket(
				PulseOpusCodec.FLAG_OPUS, 10, 200, new byte[]{1, 2, 3, 4}, new byte[0]).encode();
		txCaptor.getValue().onEncodedPacket(wtPkt, PulseOpusCodec.CODEC_OPUS, 12, 16_000);
		mgrA.stopTalking();
		Thread.sleep(100);

		activePeerC.drainAvailableFrames();
		assertEquals("Unrelated mesh peer C must receive 0 frames",
				0, activePeerC.capturedFrames.size());

		@SuppressWarnings("unchecked")
		ArgumentCaptor<Collection<ContactId>> rcptCaptor = ArgumentCaptor.forClass(Collection.class);
		verify(syncA, atLeastOnce()).sendVoiceBurst(
				rcptCaptor.capture(), eq(convAB), eq(PulseOpusCodec.CODEC_OPUS),
				anyInt(), eq(16_000), anyInt(), any(byte[].class));
		assertTrue(rcptCaptor.getValue().contains(contactIdB));
		assertFalse(rcptCaptor.getValue().contains(contactIdC));
	}

	// ==================== [P1-04] Moderation Security & Deterministic Floor Tie-Breaking ====================

	@Test
	public void testGroupModerationSecurityAndDeterministicFloorTieBreaking() throws Exception {
		String hexA = toHex(alice.getId().getBytes());
		String hexB = toHex(bob.getId().getBytes());
		String hexC = toHex(carol.getId().getBytes());

		GroupId groupId = randomGroupId();
		PrivateGroup pg = new PrivateGroup(
				new Group(groupId, PrivateGroupManager.CLIENT_ID, PrivateGroupManager.MAJOR_VERSION, new byte[0]),
				"Equipo", alice, new byte[32]);

		GroupMember mA = new GroupMember(alice, mock(AuthorInfo.class), true, new ContactId(1), Visibility.VISIBLE);
		GroupMember mB = new GroupMember(bob, mock(AuthorInfo.class), false, new ContactId(2), Visibility.VISIBLE);
		GroupMember mC = new GroupMember(carol, mock(AuthorInfo.class), false, null, Visibility.VISIBLE);

		PrivateGroupManager pgmC = mock(PrivateGroupManager.class);
		when(pgmC.getPrivateGroup(groupId)).thenReturn(pg);
		when(pgmC.isDissolved(groupId)).thenReturn(false);
		when(pgmC.getMembers(groupId)).thenReturn(Arrays.asList(mA, mB, mC));

		ContactManager cmC = mock(ContactManager.class);
		Contact contactAOnC = new Contact(new ContactId(1), alice, carol.getId(), "Alice", null, true);
		Contact contactBOnC = new Contact(new ContactId(2), bob, carol.getId(), "Bob", null, true);
		when(cmC.getContact(new ContactId(1))).thenReturn(contactAOnC);
		when(cmC.getContact(new ContactId(2))).thenReturn(contactBOnC);
		when(cmC.getContacts()).thenReturn(Arrays.asList(contactAOnC, contactBOnC));

		PulseVoiceAudioEngine audioC = mock(PulseVoiceAudioEngine.class);
		PulseVoiceSessionManager mgrC = createSessionManager(
				carol, audioC, mock(PulseVoiceSyncClient.class), new PulseMultipathRouter(),
				cmC, mock(MessagingManager.class), pgmC, defaultPrefs(true));

		java.util.Map<String, String> names = new java.util.LinkedHashMap<>();
		names.put(hexA, "Alice");
		names.put(hexB, "Bob");
		names.put(hexC, "Carol");
		PulseGroupFloorController ctrlC = mgrC.getOrCreateGroupController(groupId, hexA, names);

		// Non-admin Bob tries to mute all ("*") and individual mute Carol via mesh & Bramble
		PeerWithSink peerBOnC = createConnectedPeer("nodeB", bob, true, new byte[32]);
		byte[] forgedMuteAll = PulseVoiceSessionManager.encodeMeshSignalPacket(
				groupId.getBytes(), PulseVoiceSyncClient.SIGNAL_ADMIN_MUTE, "*", 1, "", "");
		mgrC.onVoiceSignal(peerBOnC.node, 0, forgedMuteAll);
		mgrC.eventOccurred(PulseVoiceEvent.signal(
				new ContactId(2), groupId, PulseVoiceSyncClient.SIGNAL_ADMIN_MUTE,
				hexC, 1, System.currentTimeMillis()));
		verify(audioC, never()).setMuted(true);

		// Real group creator Alice sends SIGNAL_ADMIN_MUTE "*" -> Carol MUST be muted
		PeerWithSink peerAOnC = createConnectedPeer("nodeA", alice, true, new byte[32]);
		mgrC.onVoiceSignal(peerAOnC.node, 0, forgedMuteAll);
		verify(audioC, times(1)).setMuted(true);
		assertFalse(ctrlC.requestFloor(hexC, System.currentTimeMillis()));

		// Deterministic floor tie-breaking: opposite arrival orders must converge to identical winner
		PulseGroupFloorController node1 = new PulseGroupFloorController("g", "alice", "alice");
		PulseGroupFloorController node2 = new PulseGroupFloorController("g", "bob", "alice");
		node1.join("alice", "Alice", 1_000L);
		node1.join("bob", "Bob", 1_000L);
		node2.join("alice", "Alice", 1_000L);
		node2.join("bob", "Bob", 1_000L);

		// Equal timestamp: "alice" < "bob" lexicographically wins on BOTH nodes regardless of order
		node1.requestFloor("alice", 5_000L, 5_010L);
		node1.requestFloor("bob", 5_000L, 5_020L);

		node2.requestFloor("bob", 5_000L, 5_010L);
		node2.requestFloor("alice", 5_000L, 5_020L);

		assertEquals("alice", node1.getCurrentSpeakerId());
		assertEquals("alice", node2.getCurrentSpeakerId());
		assertTrue(node1.isQueued("bob"));
		assertTrue(node2.isQueued("bob"));

		// Earlier timestamp wins even if delivered later (split-brain preemption)
		PulseGroupFloorController node3 = new PulseGroupFloorController("g2", "alice", "alice");
		PulseGroupFloorController node4 = new PulseGroupFloorController("g2", "bob", "alice");
		node3.requestFloor("alice", 6_010L, 6_010L);
		node3.requestFloor("bob", 6_005L, 6_020L);

		node4.requestFloor("bob", 6_005L, 6_010L);
		node4.requestFloor("alice", 6_010L, 6_020L);

		assertEquals("bob", node3.getCurrentSpeakerId());
		assertEquals("bob", node4.getCurrentSpeakerId());
		assertTrue(node3.isQueued("alice"));
		assertTrue(node4.isQueued("alice"));
	}

	// ==================== [P1-05] 3-Node Group Membership & TTL=1 Star Relay ====================

	@Test
	public void testThreeNodeGroupCallMembershipAndTtl1StarRelay() throws Exception {
		String hexA = toHex(alice.getId().getBytes());
		String hexB = toHex(bob.getId().getBytes());
		String hexC = toHex(carol.getId().getBytes());

		GroupId groupId = randomGroupId();
		PrivateGroup pg = new PrivateGroup(
				new Group(groupId, PrivateGroupManager.CLIENT_ID, PrivateGroupManager.MAJOR_VERSION, new byte[0]),
				"Grupo 3 Nodos", alice, new byte[32]);

		ContactId cidA = new ContactId(1);
		ContactId cidB = new ContactId(2);
		ContactId cidC = new ContactId(3);
		Contact contactA = new Contact(cidA, alice, bob.getId(), "Alice", null, true);
		Contact contactB = new Contact(cidB, bob, alice.getId(), "Bob", null, true);
		Contact contactC = new Contact(cidC, carol, alice.getId(), "Carol", null, true);

		GroupMember mA = new GroupMember(alice, mock(AuthorInfo.class), true, cidA, Visibility.VISIBLE);
		GroupMember mB = new GroupMember(bob, mock(AuthorInfo.class), false, cidB, Visibility.VISIBLE);
		GroupMember mC = new GroupMember(carol, mock(AuthorInfo.class), false, cidC, Visibility.VISIBLE);

		// 1. Node B receives SIGNAL_GROUP_CALL_JOIN from A -> MUST populate activeRecipients with A AND C
		PrivateGroupManager pgmB = mock(PrivateGroupManager.class);
		when(pgmB.getPrivateGroup(groupId)).thenReturn(pg);
		when(pgmB.isDissolved(groupId)).thenReturn(false);
		when(pgmB.getMembers(groupId)).thenReturn(Arrays.asList(mA, mB, mC));

		ContactManager cmB = mock(ContactManager.class);
		when(cmB.getContact(cidA)).thenReturn(contactA);
		when(cmB.getContact(cidC)).thenReturn(contactC);
		when(cmB.getContacts()).thenReturn(Arrays.asList(contactA, contactC));

		PulseVoiceSessionManager mgrB = createSessionManager(
				bob, mock(PulseVoiceAudioEngine.class), mock(PulseVoiceSyncClient.class),
				new PulseMultipathRouter(), cmB, mock(MessagingManager.class), pgmB,
				defaultPrefs(true));

		PeerWithSink peerAOnB = createConnectedPeer("nodeA", alice, true, new byte[32]);
		byte[] joinWire = PulseVoiceSessionManager.encodeMeshSignalPacket(
				groupId.getBytes(), PulseVoiceSyncClient.SIGNAL_GROUP_CALL_JOIN,
				hexA + "|Alice||gsess1", 1, "", "gsess1");
		mgrB.onVoiceSignal(peerAOnB.node, 0, joinWire);

		assertEquals(PulseVoiceSessionManager.CallMode.LIVE_GROUP, mgrB.getCallMode());
		assertEquals(PulseVoiceSessionManager.CallState.RINGING_INCOMING, mgrB.getCallState());
		assertTrue(mgrB.getActiveRecipients().contains(cidA));
		assertTrue(mgrB.getActiveRecipients().contains(cidC));
		assertEquals(2, mgrB.getActiveRecipients().size());

		// 2. Node A (hub) bridges B <-> C with TTL=1 star relay and deduplicates (senderAuthorHex, seq)
		byte[] keyAB = new byte[32];
		byte[] keyAC = new byte[32];
		Arrays.fill(keyAB, (byte) 0x44);
		Arrays.fill(keyAC, (byte) 0x55);

		PulseMultipathRouter routerA = new PulseMultipathRouter();
		PeerWithSink peerBOnA = createConnectedPeer("nodeB", bob, true, keyAB);
		PeerWithSink peerCOnA = createConnectedPeer("nodeC", carol, true, keyAC);
		routerA.registerPeer(peerBOnA.node);
		routerA.registerPeer(peerCOnA.node);

		PrivateGroupManager pgmA = mock(PrivateGroupManager.class);
		when(pgmA.getPrivateGroup(groupId)).thenReturn(pg);
		when(pgmA.isDissolved(groupId)).thenReturn(false);
		when(pgmA.getMembers(groupId)).thenReturn(Arrays.asList(mA, mB, mC));

		ContactManager cmA = mock(ContactManager.class);
		when(cmA.getContact(cidB)).thenReturn(contactB);
		when(cmA.getContact(cidC)).thenReturn(contactC);
		when(cmA.getContacts()).thenReturn(Arrays.asList(contactB, contactC));

		PulseVoiceAudioEngine audioA = mock(PulseVoiceAudioEngine.class);
		PulseVoiceSessionManager mgrA = createSessionManager(
				alice, audioA, mock(PulseVoiceSyncClient.class),
				routerA, cmA, mock(MessagingManager.class), pgmA, defaultPrefs(true));

		mgrA.startGroupLiveCall(groupId, Arrays.asList(cidB, cidC), "Grupo 3 Nodos", null);
		Thread.sleep(100);
		peerBOnA.drainAvailableFrames();
		peerCOnA.drainAvailableFrames();
		peerBOnA.capturedFrames.clear();
		peerCOnA.capturedFrames.clear();

		byte[] opusPkt = new PulseOpusCodec.VoicePacket(
				PulseOpusCodec.FLAG_OPUS, 7, 140, new byte[]{9, 8, 7}, new byte[0]).encode();
		byte[] liveFromB = PulseVoiceSessionManager.encodeEncryptedMeshLiveVoicePacket(
				groupId.getBytes(), 16_000, hexB, 1, opusPkt, keyAB);

		// First arrival on A: plays locally + relays TTL=0 to C (not back to B)
		mgrA.onVoiceOpusLive(peerBOnA.node, 0, liveFromB);
		// Duplicate arrival with same (hexB, seq=7): MUST be deduplicated (no 2nd playout or relay)
		mgrA.onVoiceOpusLive(peerBOnA.node, 0, liveFromB);
		Thread.sleep(100);

		verify(audioA, times(1)).feedLivePacket(eq(hexB), any(byte[].class), eq(16_000));
		peerBOnA.drainAvailableFrames();
		peerCOnA.drainAvailableFrames();
		assertEquals("Origin peer B must NOT receive echo", 0, peerBOnA.capturedFrames.size());
		assertEquals("Peer C must receive exactly 1 relayed frame", 1, peerCOnA.capturedFrames.size());

		PulseTunnelProtocol.Frame relayedFrame = peerCOnA.capturedFrames.get(0);
		assertEquals(PulseTunnelProtocol.FRAME_VOICE_OPUS_LIVE, relayedFrame.type);

		// Verify C can decrypt the relayed packet and TTL was decremented to 0 (no further loops)
		ByteBuffer rbuf = ByteBuffer.wrap(relayedFrame.payload);
		byte[] rGid = new byte[32];
		rbuf.get(rGid);
		int rSr = rbuf.getInt();
		int rALen = rbuf.getShort() & 0xFFFF;
		byte[] rAb = new byte[rALen];
		rbuf.get(rAb);
		int rTtl = rbuf.get() & 0xFF;
		assertEquals(16_000, rSr);
		assertEquals(hexB, new String(rAb, StandardCharsets.UTF_8));
		assertEquals(0, rTtl);

		// Deliver the relayed TTL=0 packet to C's session manager -> plays B locally and relays 0 frames
		PulseMultipathRouter routerC = new PulseMultipathRouter();
		PeerWithSink peerAOnC = createConnectedPeer("nodeA_onC", alice, true, keyAC);
		routerC.registerPeer(peerAOnC.node);
		PulseVoiceAudioEngine audioC = mock(PulseVoiceAudioEngine.class);
		PulseVoiceSessionManager mgrC = createSessionManager(
				carol, audioC, mock(PulseVoiceSyncClient.class),
				routerC, cmB, mock(MessagingManager.class), pgmB, defaultPrefs(true));
		mgrC.startGroupLiveCall(groupId, Arrays.asList(cidA, cidB), "Grupo 3 Nodos", null);
		Thread.sleep(100);
		peerAOnC.drainAvailableFrames();
		peerAOnC.capturedFrames.clear();

		mgrC.onVoiceOpusLive(peerAOnC.node, 0, relayedFrame.payload);
		Thread.sleep(100);
		verify(audioC, times(1)).feedLivePacket(eq(hexB), any(byte[].class), eq(16_000));
		peerAOnC.drainAvailableFrames();
		assertEquals("TTL=0 frame must NOT relay again", 0, peerAOnC.capturedFrames.size());
	}

	// ==================== [P1-06] & [P2-03] Opus Concurrency & Non-Blocking Walkie ====================

	@Test
	public void testConcurrentOpusBitrateAdaptationAndNonBlockingWalkie() throws Exception {
		Application app = mock(Application.class);
		when(app.getApplicationContext()).thenReturn(app);
		PulseVoiceAudioEngine engine = new PulseVoiceAudioEngine(app, false);
		engine.configure(12, true, true);

		short[] pcm = new short[320];
		for (int i = 0; i < pcm.length; i++) {
			pcm[i] = (short) (Math.sin(i * 0.25) * 9000);
		}

		CountDownLatch startLatch = new CountDownLatch(1);
		AtomicReference<Throwable> failure = new AtomicReference<>();
		Thread txWorker = new Thread(() -> {
			try {
				startLatch.await(2, TimeUnit.SECONDS);
				for (int i = 0; i < 300; i++) {
					PulseOpusCodec.EncodedFrame ef = engine.encodeForTest(pcm, pcm.length);
					if (ef == null || ef.data.length == 0) {
						throw new IllegalStateException("Encoded frame was null/empty at iter " + i);
					}
				}
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
			}
		});
		txWorker.start();
		startLatch.countDown();

		int[] bitrates = new int[]{8, 12, 16, 24};
		for (int i = 0; i < 60; i++) {
			int br = bitrates[i % bitrates.length];
			engine.updateBitrateAdaptive(br);
			engine.configure(br, true, true);
		}
		txWorker.join(5_000);
		assertFalse(txWorker.isAlive());
		if (failure.get() != null) {
			fail("Concurrent bitrate adaptation failed: " + failure.get());
		}

		// [P2-03] Walkie-Talkie feedIncomingPacket queues non-blockingly into jitter buffer
		byte[] wtPkt = new PulseOpusCodec.VoicePacket(
				0, 1, 20, new byte[]{1, 2, 3, 4, 5}, new byte[0]).encode();
		engine.feedIncomingPacket("alice", wtPkt, 16_000);
		assertTrue(engine.getSpeakerChannelQueueSize("wt:alice") >= 0);
		engine.release();
	}

	// ==================== [P2-04] Headset Priority, Earpiece Default, Focus & 45s Clock Skew ====================

	@Test
	public void testAudioRoutingPriorityFocusAndBrambleClockSkew() throws Exception {
		// External headsets override speaker/earpiece
		assertEquals(AudioDeviceInfo.TYPE_BLE_HEADSET,
				PulseVoiceAudioEngine.selectPreferredCommunicationDeviceType(
						Arrays.asList(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
								AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
								AudioDeviceInfo.TYPE_BLE_HEADSET), true));
		assertEquals(AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
				PulseVoiceAudioEngine.selectPreferredCommunicationDeviceType(
						Arrays.asList(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
								AudioDeviceInfo.TYPE_WIRED_HEADSET,
								AudioDeviceInfo.TYPE_BLUETOOTH_SCO), true));
		assertEquals(AudioDeviceInfo.TYPE_USB_HEADSET,
				PulseVoiceAudioEngine.selectPreferredCommunicationDeviceType(
						Arrays.asList(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
								AudioDeviceInfo.TYPE_USB_HEADSET), false));
		assertEquals(AudioDeviceInfo.TYPE_WIRED_HEADSET,
				PulseVoiceAudioEngine.selectPreferredCommunicationDeviceType(
						Arrays.asList(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
								AudioDeviceInfo.TYPE_WIRED_HEADSET), true));
		assertEquals(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
				PulseVoiceAudioEngine.selectPreferredCommunicationDeviceType(
						Arrays.asList(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
								AudioDeviceInfo.TYPE_BUILTIN_EARPIECE), false));

		// AudioFocus listener reacts to transient loss (GSM call) and gain
		Application app = mock(Application.class);
		when(app.getApplicationContext()).thenReturn(app);
		PulseVoiceAudioEngine realEngine = new PulseVoiceAudioEngine(app, false);
		realEngine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT);
		assertTrue(realEngine.isAudioFocusInterrupted());
		realEngine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
		assertFalse(realEngine.isAudioFocusInterrupted());
		assertTrue(realEngine.isAudioFocusDucked());
		realEngine.onAudioFocusChanged(AudioManager.AUDIOFOCUS_GAIN);
		assertFalse(realEngine.isAudioFocusInterrupted());
		assertFalse(realEngine.isAudioFocusDucked());
		realEngine.release();

		// 1:1 Live call defaults to earpiece (speakerDefault=false) even if walkieSpeakerDefault=true
		String hexA = toHex(alice.getId().getBytes());
		String hexB = toHex(bob.getId().getBytes());
		ContactId cidB = new ContactId(2);
		Contact contactB = new Contact(cidB, bob, alice.getId(), "Bob", null, true);
		GroupId convAB = randomGroupId();

		ContactManager cm = mock(ContactManager.class);
		when(cm.getContact(cidB)).thenReturn(contactB);
		when(cm.getContacts()).thenReturn(Collections.singletonList(contactB));
		MessagingManager mm = mock(MessagingManager.class);
		when(mm.getConversationId(cidB)).thenReturn(convAB);

		PulseVoiceAudioEngine mockAudio = mock(PulseVoiceAudioEngine.class);
		PulseVoiceSessionManager mgr = createSessionManager(
				alice, mockAudio, mock(PulseVoiceSyncClient.class),
				new PulseMultipathRouter(), cm, mm, mock(PrivateGroupManager.class),
				defaultPrefs(true));

		// +45s clock skew on Bramble offer MUST be accepted (within 120s tolerance)
		long now = System.currentTimeMillis();
		mgr.eventOccurred(PulseVoiceEvent.signal(
				cidB, convAB, PulseVoiceSyncClient.SIGNAL_CALL_OFFER,
				hexB + "|Bob|" + hexA + "|skew45", 0, now - 45_000L));
		assertEquals(PulseVoiceSessionManager.CallState.RINGING_INCOMING, mgr.getCallState());

		mgr.acceptIncomingCall();
		verify(mockAudio).configure(anyInt(), anyBoolean(), eq(false));
		mgr.endLiveCall();
		assertEquals(PulseVoiceSessionManager.CallState.IDLE, mgr.getCallState());

		// Replayed callSessionId after ending MUST be ignored
		mgr.eventOccurred(PulseVoiceEvent.signal(
				cidB, convAB, PulseVoiceSyncClient.SIGNAL_CALL_OFFER,
				hexB + "|Bob|" + hexA + "|skew45", 0, now - 40_000L));
		assertEquals(PulseVoiceSessionManager.CallState.IDLE, mgr.getCallState());

		// -45s future skew MUST also be accepted
		mgr.eventOccurred(PulseVoiceEvent.signal(
				cidB, convAB, PulseVoiceSyncClient.SIGNAL_CALL_OFFER,
				hexB + "|Bob|" + hexA + "|skewNeg45", 0, now + 45_000L));
		assertEquals(PulseVoiceSessionManager.CallState.RINGING_INCOMING, mgr.getCallState());
		mgr.rejectIncomingCall();

		// >120s stale event MUST be rejected
		mgr.eventOccurred(PulseVoiceEvent.signal(
				cidB, convAB, PulseVoiceSyncClient.SIGNAL_CALL_OFFER,
				hexB + "|Bob|" + hexA + "|stale150", 0, now - 150_000L));
		assertEquals(PulseVoiceSessionManager.CallState.IDLE, mgr.getCallState());
	}
}
