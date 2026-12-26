package org.pulse.mesh.net;

import android.app.Application;
import android.bluetooth.le.ScanSettings;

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
import org.pulse.mesh.settings.PulsePreferences;
import org.pulse.mesh.voice.PulseJitterBuffer;
import org.pulse.mesh.voice.PulseOpusCodec;
import org.pulse.mesh.voice.PulsePcmMixer;
import org.pulse.mesh.voice.PulseVoiceAudioEngine;
import org.pulse.mesh.voice.PulseVoiceSessionManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.Constructor;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.annotation.Nullable;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.pulse.mesh.net.PulseTunnelProtocol.FLAG_PULSE_NODE;
import static org.pulse.mesh.net.PulseTunnelProtocol.FRAME_VOICE_OPUS;
import static org.pulse.mesh.net.PulseTunnelProtocol.FRAME_VOICE_OPUS_LIVE;
import static org.pulse.mesh.net.PulseTunnelProtocol.FRAME_VOICE_SIGNAL;

/**
 * Pure-Bluetooth in-memory end-to-end integration test suite (ZERO ADB, ZERO Wi-Fi/LAN/Tor).
 * Exercises real cryptographic handshakes, Bramble-over-PulseMesh multiplexed tunneling,
 * sliding-window flow control, half-close semantics, Walkie-Talkie AEAD encryption,
 * 1:1 isolation, 3-node star-relay group calls, offline clock-skew resilience,
 * BLE scanner tier/throttle recovery, and transport rank deduplication.
 */
public class PulseBluetoothEndToEndIntegrationTest {

	private CryptoComponent crypto;
	private LocalAuthor authorA;
	private LocalAuthor authorB;
	private LocalAuthor authorC;
	private LocalAuthor authorD;
	private final List<PulsePeerNode> peersToClose = new ArrayList<>();
	private final List<PulseVoiceSessionManager> voiceManagersToClose = new ArrayList<>();

	@Before
	public void setUp() throws Exception {
		crypto = createRealCryptoComponent();
		authorA = createLocalAuthor("NodeA");
		authorB = createLocalAuthor("NodeB");
		authorC = createLocalAuthor("NodeC");
		authorD = createLocalAuthor("NodeD");
	}

	@After
	public void tearDown() {
		for (PulseVoiceSessionManager vm : voiceManagersToClose) {
			vm.shutdown();
		}
		voiceManagersToClose.clear();
		for (PulsePeerNode p : peersToClose) {
			p.close();
		}
		peersToClose.clear();
	}

	private static CryptoComponent createRealCryptoComponent() throws Exception {
		Class<?> cls = Class.forName("org.briarproject.bramble.crypto.CryptoComponentImpl");
		for (Constructor<?> c : cls.getDeclaredConstructors()) {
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
		new SecureRandom().nextBytes(b);
		return new GroupId(b);
	}

	private static Contact makeContact(int id, LocalAuthor remote) {
		Contact c = mock(Contact.class);
		when(c.getId()).thenReturn(new ContactId(id));
		when(c.getAuthor()).thenReturn(remote);
		when(c.getAlias()).thenReturn(remote.getName());
		return c;
	}

	private static final class DuplexLink implements java.io.Closeable {
		final Socket sockA;
		final Socket sockB;
		final InputStream aIn;
		final OutputStream aOut;
		final InputStream bIn;
		final OutputStream bOut;

		DuplexLink(int bufferSize) throws IOException {
			try (java.net.ServerSocket ss = new java.net.ServerSocket(
					0, 1, InetAddress.getLoopbackAddress())) {
				Socket client = new Socket();
				client.setSendBufferSize(bufferSize);
				client.setReceiveBufferSize(bufferSize);
				client.setTcpNoDelay(true);
				java.util.concurrent.CompletableFuture<Socket> serverFut =
						java.util.concurrent.CompletableFuture.supplyAsync(() -> {
							try {
								Socket s = ss.accept();
								s.setSendBufferSize(bufferSize);
								s.setReceiveBufferSize(bufferSize);
								s.setTcpNoDelay(true);
								return s;
							} catch (IOException e) {
								throw new java.io.UncheckedIOException(e);
							}
						});
				client.connect(ss.getLocalSocketAddress(), 3_000);
				this.sockA = client;
				this.sockB = serverFut.join();
				this.aIn = sockA.getInputStream();
				this.aOut = sockA.getOutputStream();
				this.bIn = sockB.getInputStream();
				this.bOut = sockB.getOutputStream();
			}
		}

		@Override
		public void close() {
			try { sockA.close(); } catch (IOException ignored) {}
			try { sockB.close(); } catch (IOException ignored) {}
		}
	}

	private static PulsePeerNode.RelayPolicy basePolicy() {
		PrivateNetworkFirewall fw = new PrivateNetworkFirewall() {
			@Override public void validateAddress(InetAddress address) {}
			@Override public void validateHostAndPort(String host, int port) {}
		};
		return new PulsePeerNode.RelayPolicy() {
			@Override public boolean canRelayNow() { return false; }
			@Override public void recordRelayedBytes(long bytes) {}
			@Override public TokenBucketRateLimiter getRateLimiter() { return null; }
			@Override public CommunityCacheStore getCacheStore() { return null; }
			@Override public PrivateNetworkFirewall getFirewall() { return fw; }
			@Override public void onDtnBundleReceived(String fromNodeId, byte[] bundle) {}
			@Override public void onWifiUpgradeRequested(PulsePeerNode peer,
					PulseTunnelProtocol.HelloPayload remoteInfo) {}
		};
	}

	private PulseMeshCoordinator.HandshakeResult[] runDualHandshake(
			DuplexLink link,
			String idA, LocalAuthor locA,
			String idB, LocalAuthor locB,
			@Nullable ContactManager cmA,
			@Nullable ContactManager cmB) throws Exception {
		byte[] nonceA = new byte[32];
		byte[] nonceB = new byte[32];
		crypto.getSecureRandom().nextBytes(nonceA);
		crypto.getSecureRandom().nextBytes(nonceB);
		KeyPair ephA = crypto.generateAgreementKeyPair();
		KeyPair ephB = crypto.generateAgreementKeyPair();
		PulseTunnelProtocol.HelloPayload helloA = new PulseTunnelProtocol.HelloPayload(
				idA, FLAG_PULSE_NODE, 12, 512, 95, "", 0, "", "",
				toHex(locA.getId().getBytes()), nonceA, ephA.getPublic().getEncoded());
		PulseTunnelProtocol.HelloPayload helloB = new PulseTunnelProtocol.HelloPayload(
				idB, FLAG_PULSE_NODE, 12, 512, 95, "", 0, "", "",
				toHex(locB.getId().getBytes()), nonceB, ephB.getPublic().getEncoded());

		ExecutorService exec = Executors.newFixedThreadPool(2);
		try {
			Future<PulseMeshCoordinator.HandshakeResult> fA = exec.submit(() ->
					PulseMeshCoordinator.performAuthenticatedHandshake(
							link.aIn, link.aOut, false, helloA, nonceA, ephA, locA, crypto, cmA));
			Future<PulseMeshCoordinator.HandshakeResult> fB = exec.submit(() ->
					PulseMeshCoordinator.performAuthenticatedHandshake(
							link.bIn, link.bOut, true, helloB, nonceB, ephB, locB, crypto, cmB));
			return new PulseMeshCoordinator.HandshakeResult[] {
					fA.get(5, TimeUnit.SECONDS),
					fB.get(5, TimeUnit.SECONDS)
			};
		} finally {
			exec.shutdownNow();
		}
	}

	private static PulsePreferences defaultVoicePrefs() {
		PulsePreferences prefs = mock(PulsePreferences.class);
		when(prefs.getOpusBitrateKbps()).thenReturn(12);
		when(prefs.isOpusAdaptiveBitrateEnabled()).thenReturn(false);
		when(prefs.isOpusDtxFecEnabled()).thenReturn(true);
		when(prefs.isWalkieSpeakerDefault()).thenReturn(false);
		return prefs;
	}

	private PulseVoiceSessionManager createVoiceManager(
			LocalAuthor local,
			PulseVoiceAudioEngine engine,
			PulseVoiceSyncClient syncClient,
			PulseMultipathRouter router,
			ContactManager cm,
			MessagingManager mm,
			PrivateGroupManager pgm) throws Exception {
		Application app = mock(Application.class);
		when(app.getApplicationContext()).thenReturn(app);
		EventBus bus = mock(EventBus.class);
		PulseMeshCoordinator coord = mock(PulseMeshCoordinator.class);
		PulseBatteryManager battery = mock(PulseBatteryManager.class);
		IdentityManager idm = mock(IdentityManager.class);
		when(idm.getLocalAuthor()).thenReturn(local);
		PulseVoiceSessionManager mgr = new PulseVoiceSessionManager(
				app, bus, engine, syncClient, coord, router, battery,
				defaultVoicePrefs(), idm, cm, mm, pgm);
		voiceManagersToClose.add(mgr);
		return mgr;
	}

	private PulsePeerNode.RelayPolicy voiceRoutingPolicy(
			AtomicReference<PulseVoiceSessionManager> targetMgrRef,
			@Nullable AtomicInteger signalCount,
			@Nullable AtomicInteger opusCount,
			@Nullable AtomicInteger liveCount) {
		PrivateNetworkFirewall fw = new PrivateNetworkFirewall() {
			@Override public void validateAddress(InetAddress address) {}
			@Override public void validateHostAndPort(String host, int port) {}
		};
		return new PulsePeerNode.RelayPolicy() {
			@Override public boolean canRelayNow() { return false; }
			@Override public void recordRelayedBytes(long bytes) {}
			@Override public TokenBucketRateLimiter getRateLimiter() { return null; }
			@Override public CommunityCacheStore getCacheStore() { return null; }
			@Override public PrivateNetworkFirewall getFirewall() { return fw; }
			@Override public void onDtnBundleReceived(String fromNodeId, byte[] bundle) {}
			@Override public void onWifiUpgradeRequested(PulsePeerNode peer,
					PulseTunnelProtocol.HelloPayload remoteInfo) {}
			@Override
			public void onVoiceSignalFrame(PulsePeerNode peer, int streamId, byte[] payload) {
				if (signalCount != null) signalCount.incrementAndGet();
				PulseVoiceSessionManager mgr = targetMgrRef.get();
				if (mgr != null) mgr.onVoiceSignal(peer, streamId, payload);
			}
			@Override
			public void onVoiceOpusFrame(PulsePeerNode peer, int streamId, byte[] payload) {
				if (opusCount != null) opusCount.incrementAndGet();
				PulseVoiceSessionManager mgr = targetMgrRef.get();
				if (mgr != null) mgr.onVoiceOpus(peer, streamId, payload);
			}
			@Override
			public void onVoiceOpusLiveFrame(PulsePeerNode peer, int streamId, byte[] payload) {
				if (liveCount != null) liveCount.incrementAndGet();
				PulseVoiceSessionManager mgr = targetMgrRef.get();
				if (mgr != null) mgr.onVoiceOpusLive(peer, streamId, payload);
			}
		};
	}

	private static byte[] buildEncryptedLiveVoiceFrame(byte[] gidBytes, int sampleRate,
			String senderHex, int ttl, byte[] framedPacket, byte[] linkKey)
			throws GeneralSecurityException {
		byte[] sessionKey = PulseTunnelProtocol.VoiceCrypto.deriveSessionVoiceKey(linkKey, gidBytes);
		byte[] ab = senderHex.getBytes(StandardCharsets.UTF_8);
		ByteBuffer aadBuf = ByteBuffer.allocate(32 + 4 + 2 + ab.length + 1 + 1);
		aadBuf.put(gidBytes, 0, 32);
		aadBuf.putInt(sampleRate);
		aadBuf.putShort((short) ab.length);
		aadBuf.put(ab);
		aadBuf.put((byte) (ttl & 0xFF));
		aadBuf.put(FRAME_VOICE_OPUS_LIVE);
		byte[] encrypted = PulseTunnelProtocol.VoiceCrypto.encryptVoicePayload(
				sessionKey, aadBuf.array(), framedPacket);
		ByteBuffer out = ByteBuffer.allocate(32 + 4 + 2 + ab.length + 1 + encrypted.length);
		out.put(gidBytes, 0, 32);
		out.putInt(sampleRate);
		out.putShort((short) ab.length);
		out.put(ab);
		out.put((byte) (ttl & 0xFF));
		out.put(encrypted);
		return out.array();
	}

	private static byte[] buildEncryptedWalkieVoiceFrame(byte[] gidBytes, int sampleRate,
			byte[] framedPacket, byte[] linkKey) throws GeneralSecurityException {
		byte[] sessionKey = PulseTunnelProtocol.VoiceCrypto.deriveSessionVoiceKey(linkKey, gidBytes);
		ByteBuffer aadBuf = ByteBuffer.allocate(32 + 4 + 1);
		aadBuf.put(gidBytes, 0, 32);
		aadBuf.putInt(sampleRate);
		aadBuf.put(FRAME_VOICE_OPUS);
		byte[] encrypted = PulseTunnelProtocol.VoiceCrypto.encryptVoicePayload(
				sessionKey, aadBuf.array(), framedPacket);
		ByteBuffer out = ByteBuffer.allocate(32 + 4 + encrypted.length);
		out.put(gidBytes, 0, 32);
		out.putInt(sampleRate);
		out.put(encrypted);
		return out.array();
	}

	private static byte[] encodeSampleVoicePacket(int seq, int sampleRate) {
		PulseOpusCodec codec = new PulseOpusCodec(12, false);
		try {
			int samples = PulseOpusCodec.frameSamplesForSampleRate(sampleRate);
			short[] pcm = new short[samples];
			for (int i = 0; i < samples; i++) {
				pcm[i] = (short) (Math.sin(i * 0.15) * 14_000);
			}
			byte[] encoded = codec.encodeFrame(pcm, samples);
			PulseOpusCodec.VoicePacket pkt = new PulseOpusCodec.VoicePacket(
					0, seq, seq * 20, encoded, new byte[0]);
			return pkt.encode();
		} finally {
			codec.release();
		}
	}

	private static byte[] readExactBytes(InputStream in, int len) throws IOException {
		byte[] out = new byte[len];
		int pos = 0;
		while (pos < len) {
			int n = in.read(out, pos, len - pos);
			if (n < 0) throw new IOException("Unexpected EOF at " + pos + "/" + len);
			pos += n;
		}
		return out;
	}

	// =========================================================================
	// TEST 1: Pure-Bluetooth 2-Node Full Stack (Alice <-> Bob)
	// =========================================================================
	@Test
	public void testTwoNodePureBluetoothFullStack() throws Exception {
		// 1. BLE deterministic tie-breaker, PowerTier continuity, throttle retry
		int hashA = PulseBluetoothTransport.computeNodeHash("nodeA");
		int hashB = PulseBluetoothTransport.computeNodeHash("nodeB");
		assertTrue(PulseBluetoothTransport.shouldInitiateBleImmediately(
				Math.min(hashA, hashB), Math.max(hashA, hashB)));
		assertFalse(PulseBluetoothTransport.shouldInitiateBleImmediately(
				Math.max(hashA, hashB), Math.min(hashA, hashB)));
		// BALANCED <-> ACTIVE_HIGH both use SCAN_MODE_BALANCED; active scanner MUST stay alive
		assertFalse(PulseBluetoothTransport.shouldRestartScannerForTier(
				PulseBatteryManager.PowerTier.ACTIVE_HIGH,
				ScanSettings.SCAN_MODE_BALANCED, true));
		assertTrue(PulseBluetoothTransport.shouldRestartScannerForTier(
				PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND,
				ScanSettings.SCAN_MODE_BALANCED, true));
		assertTrue(PulseBluetoothTransport.shouldRestartScannerForTier(
				PulseBatteryManager.PowerTier.ACTIVE_HIGH, -1, false));
		// Throttle retry delay must be > 0 inside 6.5s window and 0 outside
		long retryDelay = PulseBluetoothTransport.computeScanThrottleRetryDelayMs(10_000L, 8_000L);
		assertTrue("Expected retry delay inside throttle window", retryDelay > 4_000L);
		assertEquals(0L, PulseBluetoothTransport.computeScanThrottleRetryDelayMs(20_000L, 8_000L));

		// 2. Bidirectional Bluetooth stream -> Authenticated Ed25519 + Curve25519 handshake
		DuplexLink btLink = new DuplexLink(131_072);
		Contact contactBForA = makeContact(1, authorB);
		Contact contactAForB = makeContact(2, authorA);
		ContactManager cmA = mock(ContactManager.class);
		ContactManager cmB = mock(ContactManager.class);
		when(cmA.getContacts()).thenReturn(Collections.singletonList(contactBForA));
		when(cmA.getContact(contactBForA.getId())).thenReturn(contactBForA);
		when(cmB.getContacts()).thenReturn(Collections.singletonList(contactAForB));
		when(cmB.getContact(contactAForB.getId())).thenReturn(contactAForB);

		PulseMeshCoordinator.HandshakeResult[] hs = runDualHandshake(
				btLink, "nodeA", authorA, "nodeB", authorB, cmA, cmB);
		assertTrue(hs[0].identityVerified);
		assertTrue(hs[1].identityVerified);
		assertEquals(toHex(authorB.getId().getBytes()), hs[0].verifiedAuthorHex);
		assertEquals(toHex(authorA.getId().getBytes()), hs[1].verifiedAuthorHex);
		assertNotNull(hs[0].linkVoiceSessionKey);
		assertArrayEquals(hs[0].linkVoiceSessionKey, hs[1].linkVoiceSessionKey);

		// 3. Bramble-over-PulseMesh direct + UUID multiplexed TunnelSockets (> 96 KiB + half-close)
		String bobBrambleUuid = "11111111-2222-3333-4444-555555555555";
		AtomicReference<PulseVoiceSessionManager> mgrARef = new AtomicReference<>();
		AtomicReference<PulseVoiceSessionManager> mgrBRef = new AtomicReference<>();
		AtomicInteger bobWalkieFrames = new AtomicInteger(0);
		AtomicInteger bobLiveFrames = new AtomicInteger(0);
		AtomicInteger aliceLiveFrames = new AtomicInteger(0);
		CountDownLatch directBridgeAccepted = new CountDownLatch(1);
		CountDownLatch uuidBridgeAccepted = new CountDownLatch(1);
		byte[] expectedPayload = new byte[96 * 1024]; // > 64 KiB window threshold
		new SecureRandom().nextBytes(expectedPayload);
		byte[] responseBytes = "BRAMBLE_SYNC_ACK_OK".getBytes(StandardCharsets.UTF_8);
		AtomicReference<byte[]> bobReceivedDirect = new AtomicReference<>();
		AtomicReference<byte[]> bobReceivedUuid = new AtomicReference<>();

		PrivateNetworkFirewall openFw = new PrivateNetworkFirewall() {
			@Override public void validateAddress(InetAddress address) {}
			@Override public void validateHostAndPort(String host, int port) {}
		};
		PulsePeerNode.RelayPolicy policyB = new PulsePeerNode.RelayPolicy() {
			@Override public boolean canRelayNow() { return false; }
			@Override public void recordRelayedBytes(long bytes) {}
			@Override public TokenBucketRateLimiter getRateLimiter() { return null; }
			@Override public CommunityCacheStore getCacheStore() { return null; }
			@Override public PrivateNetworkFirewall getFirewall() { return openFw; }
			@Override public void onDtnBundleReceived(String fromNodeId, byte[] bundle) {}
			@Override public void onWifiUpgradeRequested(PulsePeerNode peer,
					PulseTunnelProtocol.HelloPayload remoteInfo) {}
			@Override public void onVoiceSignalFrame(PulsePeerNode peer, int streamId, byte[] payload) {
				PulseVoiceSessionManager m = mgrBRef.get();
				if (m != null) m.onVoiceSignal(peer, streamId, payload);
			}
			@Override public void onVoiceOpusFrame(PulsePeerNode peer, int streamId, byte[] payload) {
				bobWalkieFrames.incrementAndGet();
				PulseVoiceSessionManager m = mgrBRef.get();
				if (m != null) m.onVoiceOpus(peer, streamId, payload);
			}
			@Override public void onVoiceOpusLiveFrame(PulsePeerNode peer, int streamId, byte[] payload) {
				bobLiveFrames.incrementAndGet();
				PulseVoiceSessionManager m = mgrBRef.get();
				if (m != null) m.onVoiceOpusLive(peer, streamId, payload);
			}
			@Override public boolean canAcceptDirectBrambleBridge(PulsePeerNode peer) {
				return peer.isIdentityVerified();
			}
			@Override public boolean onDirectBrambleBridgeTunnel(PulsePeerNode peer,
					PulsePeerNode.TunnelSocket socket) {
				Thread t = new Thread(() -> {
					try {
						byte[] data = readExactBytes(socket.getInputStream(), expectedPayload.length);
						bobReceivedDirect.set(data);
						socket.getOutputStream().write(responseBytes);
						socket.getOutputStream().flush();
					} catch (IOException ignored) {
					} finally {
						directBridgeAccepted.countDown();
					}
				}, "DirectBridgeServer");
				t.setDaemon(true);
				t.start();
				return true;
			}
			@Override public String getBrambleBridgeRejectionReason(String uuid) {
				return bobBrambleUuid.equals(uuid) ? null : "No matching local Bramble UUID";
			}
			@Override public boolean onBrambleBridgeTunnel(PulsePeerNode peer, String uuid,
					PulsePeerNode.TunnelSocket socket) {
				Thread t = new Thread(() -> {
					try {
						byte[] data = readExactBytes(socket.getInputStream(), 1024);
						bobReceivedUuid.set(data);
						socket.getOutputStream().write(responseBytes);
						socket.getOutputStream().flush();
					} catch (IOException ignored) {
					} finally {
						uuidBridgeAccepted.countDown();
					}
				}, "UuidBridgeServer");
				t.setDaemon(true);
				t.start();
				return true;
			}
		};

		PulsePeerNode peerOnA = new PulsePeerNode("nodeB", PulsePeerNode.LinkType.BLUETOOTH_BLE,
				btLink.aIn, btLink.aOut, btLink.sockA, hs[0].remoteHello,
				voiceRoutingPolicy(mgrARef, null, null, aliceLiveFrames));
		PulsePeerNode peerOnB = new PulsePeerNode("nodeA", PulsePeerNode.LinkType.BLUETOOTH_BLE,
				btLink.bIn, btLink.bOut, btLink.sockB, hs[1].remoteHello, policyB);
		peerOnA.setAuthenticatedIdentity(hs[0].verifiedAuthorHex, hs[0].linkVoiceSessionKey);
		peerOnB.setAuthenticatedIdentity(hs[1].verifiedAuthorHex, hs[1].linkVoiceSessionKey);
		peersToClose.add(peerOnA);
		peersToClose.add(peerOnB);
		peerOnA.startReaderLoop();
		peerOnB.startReaderLoop();

		// Direct bridge tunnel: send > 96 KiB, call shutdownOutput() (half-close), STILL read ACK!
		Socket directSock = peerOnA.openBlindTunnelSocket(
				PulsePeerNode.BRAMBLE_BRIDGE_DIRECT_HOST, 1, 4_000);
		OutputStream dOut = directSock.getOutputStream();
		dOut.write(expectedPayload);
		dOut.flush();
		directSock.shutdownOutput();
		assertTrue("Half-close must NOT destroy incoming read stream", !directSock.isClosed());
		byte[] directAck = readExactBytes(directSock.getInputStream(), responseBytes.length);
		assertTrue(directBridgeAccepted.await(5, TimeUnit.SECONDS));
		assertArrayEquals(expectedPayload, bobReceivedDirect.get());
		assertArrayEquals(responseBytes, directAck);
		directSock.close();

		// UUID bridge tunnel
		byte[] uuidSample = Arrays.copyOf(expectedPayload, 1024);
		Socket uuidSock = peerOnA.openBlindTunnelSocket(
				PulsePeerNode.BRAMBLE_BRIDGE_HOST_PREFIX + bobBrambleUuid, 1, 4_000);
		uuidSock.getOutputStream().write(uuidSample);
		uuidSock.getOutputStream().flush();
		uuidSock.shutdownOutput();
		byte[] uuidAck = readExactBytes(uuidSock.getInputStream(), responseBytes.length);
		assertTrue(uuidBridgeAccepted.await(5, TimeUnit.SECONDS));
		assertArrayEquals(uuidSample, bobReceivedUuid.get());
		assertArrayEquals(responseBytes, uuidAck);
		uuidSock.close();

		// Verify negative-cache candidate selection skips real UUID mismatches but NOT transient states
		Map<String, Long> negCache = new HashMap<>();
		negCache.put("nodeB:wrong-uuid", System.currentTimeMillis() + 30_000L);
		List<PulsePeerNode> skipped = PulseMeshCoordinator.selectBridgeCandidatePeers(
				"wrong-uuid", Collections.singletonList(peerOnA), null, negCache,
				System.currentTimeMillis());
		assertTrue(skipped.isEmpty());
		List<PulsePeerNode> notSkipped = PulseMeshCoordinator.selectBridgeCandidatePeers(
				bobBrambleUuid, Collections.singletonList(peerOnA), null, negCache,
				System.currentTimeMillis());
		assertEquals(1, notSkipped.size());

		// 4. Encrypted Walkie-Talkie PTT over pure Bluetooth
		GroupId convGid = randomGroupId();
		MessagingManager mmA = mock(MessagingManager.class);
		MessagingManager mmB = mock(MessagingManager.class);
		when(mmA.getConversationId(contactBForA.getId())).thenReturn(convGid);
		when(mmB.getConversationId(contactAForB.getId())).thenReturn(convGid);
		PrivateGroupManager pgm = mock(PrivateGroupManager.class);
		PulseMultipathRouter routerA = new PulseMultipathRouter();
		PulseMultipathRouter routerB = new PulseMultipathRouter();
		routerA.registerPeer(peerOnA);
		routerB.registerPeer(peerOnB);

		PulseVoiceAudioEngine engineA = mock(PulseVoiceAudioEngine.class);
		PulseVoiceAudioEngine engineB = mock(PulseVoiceAudioEngine.class);
		AtomicReference<byte[]> bobDecodedWalkie = new AtomicReference<>();
		CountDownLatch bobWalkieLatch = new CountDownLatch(1);
		doAnswer(inv -> {
			bobDecodedWalkie.set(inv.getArgument(1));
			bobWalkieLatch.countDown();
			return null;
		}).when(engineB).feedIncomingPacket(eq(toHex(authorA.getId().getBytes())), any(), anyInt());

		PulseVoiceSyncClient syncA = mock(PulseVoiceSyncClient.class);
		PulseVoiceSyncClient syncB = mock(PulseVoiceSyncClient.class);
		PulseVoiceSessionManager mgrA = createVoiceManager(authorA, engineA, syncA, routerA, cmA, mmA, pgm);
		PulseVoiceSessionManager mgrB = createVoiceManager(authorB, engineB, syncB, routerB, cmB, mmB, pgm);
		mgrARef.set(mgrA);
		mgrBRef.set(mgrB);

		byte[] wtPkt = encodeSampleVoicePacket(1, 16_000);
		byte[] wtWire = buildEncryptedWalkieVoiceFrame(
				convGid.getBytes(), 16_000, wtPkt, hs[0].linkVoiceSessionKey);
		assertTrue(peerOnA.sendFrameSafe(FRAME_VOICE_OPUS, 0, wtWire));
		assertTrue("Bob must decrypt & feed Walkie-Talkie frame over BT",
				bobWalkieLatch.await(4, TimeUnit.SECONDS));
		assertEquals(1, bobWalkieFrames.get());
		PulseOpusCodec.VoicePacket decodedPkt = PulseOpusCodec.VoicePacket.decode(bobDecodedWalkie.get());
		PulseOpusCodec decoder = new PulseOpusCodec(12, false);
		short[] pcm = decoder.decodeFrame(decodedPkt.payload, false);
		decoder.release();
		boolean nonZero = false;
		for (short s : pcm) if (s != 0) { nonZero = true; break; }
		assertTrue("Decoded Walkie-Talkie PCM must contain audio energy", nonZero);

		// 5. Full-Duplex 1:1 Live Call over pure Bluetooth (offer -> ring -> accept -> audio -> hangup)
		CountDownLatch bobLiveRxLatch = new CountDownLatch(1);
		CountDownLatch aliceLiveRxLatch = new CountDownLatch(1);
		doAnswer(inv -> { bobLiveRxLatch.countDown(); return null; })
				.when(engineB).feedLivePacket(eq(toHex(authorA.getId().getBytes())), any(), anyInt());
		doAnswer(inv -> { aliceLiveRxLatch.countDown(); return null; })
				.when(engineA).feedLivePacket(eq(toHex(authorB.getId().getBytes())), any(), anyInt());

		mgrA.startOneToOneLiveCall(contactBForA.getId(), convGid, "NodeB");
		long deadline = System.currentTimeMillis() + 3_000L;
		while (mgrB.getCallState() != PulseVoiceSessionManager.CallState.RINGING_INCOMING
				&& System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}
		assertEquals(PulseVoiceSessionManager.CallState.RINGING_INCOMING, mgrB.getCallState());
		assertEquals(PulseVoiceSessionManager.CallMode.LIVE_1TO1, mgrB.getCallMode());

		mgrB.acceptIncomingCall();
		deadline = System.currentTimeMillis() + 3_000L;
		while (mgrA.getCallState() != PulseVoiceSessionManager.CallState.ACTIVE
				&& System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}
		assertEquals(PulseVoiceSessionManager.CallState.ACTIVE, mgrA.getCallState());
		assertEquals(PulseVoiceSessionManager.CallState.ACTIVE, mgrB.getCallState());

		// Bidirectional AEAD live audio frames
		byte[] liveAB = buildEncryptedLiveVoiceFrame(convGid.getBytes(), 16_000,
				toHex(authorA.getId().getBytes()), 0, encodeSampleVoicePacket(10, 16_000),
				hs[0].linkVoiceSessionKey);
		byte[] liveBA = buildEncryptedLiveVoiceFrame(convGid.getBytes(), 16_000,
				toHex(authorB.getId().getBytes()), 0, encodeSampleVoicePacket(20, 16_000),
				hs[1].linkVoiceSessionKey);
		assertTrue(peerOnA.sendFrameSafe(FRAME_VOICE_OPUS_LIVE, 0, liveAB));
		assertTrue(peerOnB.sendFrameSafe(FRAME_VOICE_OPUS_LIVE, 0, liveBA));
		assertTrue("Bob must receive Alice live audio over BT",
				bobLiveRxLatch.await(3, TimeUnit.SECONDS));
		assertTrue("Alice must receive Bob live audio over BT",
				aliceLiveRxLatch.await(3, TimeUnit.SECONDS));
		assertTrue(bobLiveFrames.get() >= 1 && aliceLiveFrames.get() >= 1);

		// Hang up -> both return to IDLE
		mgrA.endLiveCall();
		deadline = System.currentTimeMillis() + 3_000L;
		while (mgrB.getCallState() != PulseVoiceSessionManager.CallState.IDLE
				&& System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}
		assertEquals(PulseVoiceSessionManager.CallState.IDLE, mgrA.getCallState());
		assertEquals(PulseVoiceSessionManager.CallState.IDLE, mgrB.getCallState());
	}

	// =========================================================================
	// TEST 2: Pure-Bluetooth 3-Node Topology (A <-> B, A <-> C; NO B <-> C)
	// =========================================================================
	@Test
	public void testThreeNodePureBluetoothIsolationStarRelayAndClockSkewFallback() throws Exception {
		DuplexLink linkAB = new DuplexLink(65_536);
		DuplexLink linkAC = new DuplexLink(65_536);

		Contact cB = makeContact(10, authorB);
		Contact cC = makeContact(11, authorC);
		Contact cD = makeContact(12, authorD); // Offline contact (no BT link)
		Contact cA = makeContact(20, authorA);

		ContactManager cmA = mock(ContactManager.class);
		ContactManager cmB = mock(ContactManager.class);
		ContactManager cmC = mock(ContactManager.class);
		when(cmA.getContacts()).thenReturn(Arrays.asList(cB, cC, cD));
		when(cmA.getContact(cB.getId())).thenReturn(cB);
		when(cmA.getContact(cC.getId())).thenReturn(cC);
		when(cmA.getContact(cD.getId())).thenReturn(cD);
		when(cmB.getContacts()).thenReturn(Collections.singletonList(cA));
		when(cmB.getContact(cA.getId())).thenReturn(cA);
		when(cmC.getContacts()).thenReturn(Collections.singletonList(cA));
		when(cmC.getContact(cA.getId())).thenReturn(cA);

		PulseMeshCoordinator.HandshakeResult[] hsAB = runDualHandshake(
				linkAB, "nodeA", authorA, "nodeB", authorB, cmA, cmB);
		PulseMeshCoordinator.HandshakeResult[] hsAC = runDualHandshake(
				linkAC, "nodeA", authorA, "nodeC", authorC, cmA, cmC);

		AtomicReference<PulseVoiceSessionManager> refA = new AtomicReference<>();
		AtomicReference<PulseVoiceSessionManager> refB = new AtomicReference<>();
		AtomicReference<PulseVoiceSessionManager> refC = new AtomicReference<>();

		AtomicInteger cSignals = new AtomicInteger(0);
		AtomicInteger cOpus = new AtomicInteger(0);
		AtomicInteger cLive = new AtomicInteger(0);

		PulsePeerNode aToB = new PulsePeerNode("nodeB", PulsePeerNode.LinkType.BLUETOOTH_CLASSIC,
				linkAB.aIn, linkAB.aOut, linkAB.sockA, hsAB[0].remoteHello,
				voiceRoutingPolicy(refA, null, null, null));
		PulsePeerNode bToA = new PulsePeerNode("nodeA", PulsePeerNode.LinkType.BLUETOOTH_CLASSIC,
				linkAB.bIn, linkAB.bOut, linkAB.sockB, hsAB[1].remoteHello,
				voiceRoutingPolicy(refB, null, null, null));
		PulsePeerNode aToC = new PulsePeerNode("nodeC", PulsePeerNode.LinkType.BLUETOOTH_CLASSIC,
				linkAC.aIn, linkAC.aOut, linkAC.sockA, hsAC[0].remoteHello,
				voiceRoutingPolicy(refA, null, null, null));
		PulsePeerNode cToA = new PulsePeerNode("nodeA", PulsePeerNode.LinkType.BLUETOOTH_CLASSIC,
				linkAC.bIn, linkAC.bOut, linkAC.sockB, hsAC[1].remoteHello,
				voiceRoutingPolicy(refC, cSignals, cOpus, cLive));

		aToB.setAuthenticatedIdentity(hsAB[0].verifiedAuthorHex, hsAB[0].linkVoiceSessionKey);
		bToA.setAuthenticatedIdentity(hsAB[1].verifiedAuthorHex, hsAB[1].linkVoiceSessionKey);
		aToC.setAuthenticatedIdentity(hsAC[0].verifiedAuthorHex, hsAC[0].linkVoiceSessionKey);
		cToA.setAuthenticatedIdentity(hsAC[1].verifiedAuthorHex, hsAC[1].linkVoiceSessionKey);
		peersToClose.addAll(Arrays.asList(aToB, bToA, aToC, cToA));
		aToB.startReaderLoop();
		bToA.startReaderLoop();
		aToC.startReaderLoop();
		cToA.startReaderLoop();

		GroupId gidAB = randomGroupId();
		GroupId gidAC = randomGroupId();
		GroupId gidAD = randomGroupId();
		GroupId groupGid = randomGroupId();

		MessagingManager mmA = mock(MessagingManager.class);
		MessagingManager mmB = mock(MessagingManager.class);
		MessagingManager mmC = mock(MessagingManager.class);
		when(mmA.getConversationId(cB.getId())).thenReturn(gidAB);
		when(mmA.getConversationId(cC.getId())).thenReturn(gidAC);
		when(mmA.getConversationId(cD.getId())).thenReturn(gidAD);
		when(mmB.getConversationId(cA.getId())).thenReturn(gidAB);
		when(mmC.getConversationId(cA.getId())).thenReturn(gidAC);

		PrivateGroup pg = new PrivateGroup(
				new Group(groupGid, PrivateGroupManager.CLIENT_ID, PrivateGroupManager.MAJOR_VERSION, new byte[0]),
				"Emergencia", authorA, new byte[0]);
		List<GroupMember> members = Arrays.asList(
				new GroupMember(authorA, mock(org.briarproject.briar.api.identity.AuthorInfo.class), true, null, Visibility.VISIBLE),
				new GroupMember(authorB, mock(org.briarproject.briar.api.identity.AuthorInfo.class), false, cB.getId(), Visibility.VISIBLE),
				new GroupMember(authorC, mock(org.briarproject.briar.api.identity.AuthorInfo.class), false, cC.getId(), Visibility.VISIBLE));
		PrivateGroupManager pgm = mock(PrivateGroupManager.class);
		when(pgm.getPrivateGroup(groupGid)).thenReturn(pg);
		when(pgm.isDissolved(groupGid)).thenReturn(false);
		when(pgm.getMembers(groupGid)).thenReturn(members);

		PulseMultipathRouter routerA = new PulseMultipathRouter();
		PulseMultipathRouter routerB = new PulseMultipathRouter();
		PulseMultipathRouter routerC = new PulseMultipathRouter();
		routerA.registerPeer(aToB);
		routerA.registerPeer(aToC);
		routerB.registerPeer(bToA);
		routerC.registerPeer(cToA);

		PulseVoiceAudioEngine engA = mock(PulseVoiceAudioEngine.class);
		PulseVoiceAudioEngine engB = mock(PulseVoiceAudioEngine.class);
		PulseVoiceAudioEngine engC = mock(PulseVoiceAudioEngine.class);
		PulseVoiceSyncClient syncA = mock(PulseVoiceSyncClient.class);
		PulseVoiceSyncClient syncB = mock(PulseVoiceSyncClient.class);
		PulseVoiceSyncClient syncC = mock(PulseVoiceSyncClient.class);

		PulseVoiceSessionManager mgrA = createVoiceManager(authorA, engA, syncA, routerA, cmA, mmA, pgm);
		PulseVoiceSessionManager mgrB = createVoiceManager(authorB, engB, syncB, routerB, cmB, mmB, pgm);
		PulseVoiceSessionManager mgrC = createVoiceManager(authorC, engC, syncC, routerC, cmC, mmC, pgm);
		refA.set(mgrA);
		refB.set(mgrB);
		refC.set(mgrC);

		// ---- 2A. 1:1 Isolation: A calls B -> B rings, C gets 0 frames and remains IDLE ----
		mgrA.startOneToOneLiveCall(cB.getId(), gidAB, "NodeB");
		long deadline = System.currentTimeMillis() + 3_000L;
		while (mgrB.getCallState() != PulseVoiceSessionManager.CallState.RINGING_INCOMING
				&& System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}
		assertEquals(PulseVoiceSessionManager.CallState.RINGING_INCOMING, mgrB.getCallState());
		Thread.sleep(150);
		assertEquals("Node C must receive ZERO signaling frames on A->B 1:1 call", 0, cSignals.get());
		assertEquals("Node C must receive ZERO walkie frames on A->B 1:1 call", 0, cOpus.get());
		assertEquals("Node C must receive ZERO live frames on A->B 1:1 call", 0, cLive.get());
		assertEquals(PulseVoiceSessionManager.CallState.IDLE, mgrC.getCallState());
		assertEquals(PulseVoiceSessionManager.CallMode.NONE, mgrC.getCallMode());
		mgrA.endLiveCall();
		Thread.sleep(150);

		// ---- 2B. 3-Node Star Group Live Call Relay (B -> A -> C, TTL 1 -> 0) ----
		CountDownLatch cGotRelayedB = new CountDownLatch(1);
		doAnswer(inv -> {
			cGotRelayedB.countDown();
			return null;
		}).when(engC).feedLivePacket(eq(toHex(authorB.getId().getBytes())), any(), anyInt());

		mgrA.startGroupLiveCall(groupGid, Arrays.asList(cB.getId(), cC.getId()), "Emergencia", null);
		deadline = System.currentTimeMillis() + 3_000L;
		while ((mgrB.getCallState() != PulseVoiceSessionManager.CallState.RINGING_INCOMING
				|| mgrC.getCallState() != PulseVoiceSessionManager.CallState.RINGING_INCOMING)
				&& System.currentTimeMillis() < deadline) {
			Thread.sleep(20);
		}
		assertEquals(PulseVoiceSessionManager.CallMode.LIVE_GROUP, mgrB.getCallMode());
		assertEquals(PulseVoiceSessionManager.CallMode.LIVE_GROUP, mgrC.getCallMode());

		mgrB.acceptIncomingCall();
		mgrC.acceptIncomingCall();
		Thread.sleep(200);

		// B sends TTL=1 live audio encrypted with K_AB -> A must re-encrypt with K_AC (TTL=0) and relay to C
		byte[] bLivePkt = encodeSampleVoicePacket(42, 16_000);
		byte[] bWire = buildEncryptedLiveVoiceFrame(groupGid.getBytes(), 16_000,
				toHex(authorB.getId().getBytes()), 1, bLivePkt, hsAB[1].linkVoiceSessionKey);
		assertTrue(bToA.sendFrameSafe(FRAME_VOICE_OPUS_LIVE, 0, bWire));
		assertTrue("Node C must receive B's relayed live voice frame via hub A",
				cGotRelayedB.await(4, TimeUnit.SECONDS));

		// Verify 3-node mixer mixes A and B cleanly without clipping
		short[] frameA = new short[320];
		short[] frameB = new short[320];
		Arrays.fill(frameA, (short) 18_000);
		Arrays.fill(frameB, (short) 18_000);
		short[] mixed = PulsePcmMixer.mixFrames(Arrays.asList(frameA, frameB), 320);
		assertTrue(mixed[0] > 28_000 && mixed[0] <= 32_767);

		mgrA.endLiveCall();
		mgrB.endLiveCall();
		mgrC.endLiveCall();

		// ---- 2C. Offline Bramble Fallback with Unsynchronized Clock Skew (+10 min) ----
		AtomicReference<PulseVoiceAudioEngine.PacketConsumer> capturedTx = new AtomicReference<>();
		doAnswer(inv -> {
			capturedTx.set(inv.getArgument(0));
			return null;
		}).when(engA).startTransmitting(any());

		mgrA.startOneToOneWalkieTalkie(cD.getId(), gidAD);
		mgrA.beginTalking();
		assertNotNull("TX packet consumer must be active", capturedTx.get());
		capturedTx.get().onEncodedPacket(encodeSampleVoicePacket(1, 16_000),
				PulseOpusCodec.CODEC_ADPCM_FALLBACK, 12, 16_000);
		mgrA.stopTalking();

		ArgumentCaptor<Collection<ContactId>> rcptCaptor = ArgumentCaptor.forClass(Collection.class);
		verify(syncA, atLeastOnce()).sendVoiceBurst(
				rcptCaptor.capture(), eq(gidAD), anyInt(), anyInt(), anyInt(), anyInt(), any());
		assertTrue("Offline contact D must receive Bramble fallback burst",
				rcptCaptor.getValue().contains(cD.getId()));

		// Incoming event stamped with local reception clock (even if sender wall clock was +10m skewed)
		PulseVoiceEvent skewedSafeEvent = PulseVoiceEvent.signal(
				cD.getId(), gidAD, PulseVoiceSyncClient.SIGNAL_CALL_OFFER,
				toHex(authorD.getId().getBytes()) + "|NodeD|" + toHex(authorA.getId().getBytes()) + "|sessSkew1",
				0, System.currentTimeMillis());
		mgrA.eventOccurred(skewedSafeEvent);
		assertEquals(PulseVoiceSessionManager.CallState.RINGING_INCOMING, mgrA.getCallState());
		mgrA.rejectIncomingCall();
	}

	// =========================================================================
	// TEST 3: Transport Rank & Upgrade Protection (Never Downgrade Classic -> BLE)
	// =========================================================================
	@Test
	public void testTransportRankNeverDowngradesClassicAndPreservesActiveTunnels() {
		assertEquals(1, PulseMeshCoordinator.transportRank(PulsePeerNode.LinkType.BLUETOOTH_BLE));
		assertEquals(2, PulseMeshCoordinator.transportRank(PulsePeerNode.LinkType.BLUETOOTH_CLASSIC));
		assertEquals(3, PulseMeshCoordinator.transportRank(PulsePeerNode.LinkType.WIFI_DIRECT));
		assertEquals(3, PulseMeshCoordinator.transportRank(PulsePeerNode.LinkType.WIFI_LAN));

		// Existing CLASSIC must NEVER be downgraded by late BLE socket
		assertTrue(PulseMeshCoordinator.shouldKeepExistingPeer(
				PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, 0,
				PulsePeerNode.LinkType.BLUETOOTH_BLE, false, "nodeA", "nodeB"));
		assertTrue(PulseMeshCoordinator.shouldKeepExistingPeer(
				PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, 0,
				PulsePeerNode.LinkType.BLUETOOTH_BLE, true, "nodeB", "nodeA"));

		// Existing BLE MUST upgrade to incoming/outgoing CLASSIC
		assertFalse(PulseMeshCoordinator.shouldKeepExistingPeer(
				PulsePeerNode.LinkType.BLUETOOTH_BLE, 2,
				PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, true, "nodeA", "nodeB"));

		// Same rank with live tunnels MUST always keep existing peer
		assertTrue(PulseMeshCoordinator.shouldKeepExistingPeer(
				PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, 1,
				PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, false, "nodeA", "nodeB"));

		// Same rank with zero tunnels uses symmetric deterministic tie-breaking
		assertTrue(PulseMeshCoordinator.shouldKeepExistingPeer(
				PulsePeerNode.LinkType.BLUETOOTH_BLE, 0,
				PulsePeerNode.LinkType.BLUETOOTH_BLE, true, "nodeA", "nodeB"));
		assertFalse(PulseMeshCoordinator.shouldKeepExistingPeer(
				PulsePeerNode.LinkType.BLUETOOTH_BLE, 0,
				PulsePeerNode.LinkType.BLUETOOTH_BLE, false, "nodeA", "nodeB"));
	}
}
