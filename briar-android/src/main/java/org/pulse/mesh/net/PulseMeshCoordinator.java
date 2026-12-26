package org.pulse.mesh.net;

import android.app.Activity;
import android.app.Application;
import android.bluetooth.BluetoothSocket;
import android.os.Bundle;
import android.util.Log;

import org.briarproject.bramble.api.connection.ConnectionManager;
import org.briarproject.bramble.api.connection.ConnectionRegistry;
import org.briarproject.bramble.api.contact.Contact;
import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.contact.ContactManager;
import org.briarproject.bramble.api.crypto.CryptoComponent;
import org.briarproject.bramble.api.crypto.KeyPair;
import org.briarproject.bramble.api.crypto.PublicKey;
import org.briarproject.bramble.api.crypto.SecretKey;
import org.briarproject.bramble.api.event.Event;
import org.briarproject.bramble.api.event.EventBus;
import org.briarproject.bramble.api.event.EventListener;
import org.briarproject.bramble.api.identity.AuthorId;
import org.briarproject.bramble.api.identity.IdentityManager;
import org.briarproject.bramble.api.identity.LocalAuthor;
import org.briarproject.bramble.util.ByteUtils;
import org.briarproject.bramble.util.StringUtils;
import org.briarproject.briar.BuildConfig;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementAbortedEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementFailedEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementFinishedEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementListeningEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementStartedEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementStoppedListeningEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementWaitingEvent;
import org.briarproject.bramble.api.lifecycle.Service;
import org.briarproject.bramble.api.plugin.BluetoothConstants;
import org.briarproject.bramble.api.plugin.LanTcpConstants;
import org.briarproject.bramble.api.plugin.Plugin;
import org.briarproject.bramble.api.plugin.PluginManager;
import org.briarproject.bramble.util.AndroidUtils;
import org.briarproject.bramble.api.plugin.duplex.AbstractDuplexTransportConnection;
import org.briarproject.bramble.api.plugin.duplex.DuplexTransportConnection;
import org.briarproject.bramble.api.plugin.event.ConnectionClosedEvent;
import org.briarproject.bramble.api.plugin.event.ConnectionOpenedEvent;
import org.briarproject.bramble.api.plugin.event.TransportPollRequestedEvent;
import org.briarproject.bramble.plugin.bluetooth.BluetoothPlugin;
import org.briarproject.briar.android.contact.add.nearby.AddNearbyContactActivity;
import org.briarproject.briar.android.contact.connect.ConnectViaBluetoothActivity;
import org.briarproject.briar.android.navdrawer.NavDrawerActivity;
import org.briarproject.briar.api.pulse.PulseCapabilityManager;
import org.briarproject.briar.api.pulse.PulsePeerCapabilities;
import org.pulse.mesh.community.CommunityCacheStore;
import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.community.PrivateNetworkFirewall;
import org.pulse.mesh.diagnostics.PulseDiagnosticsStore;
import org.pulse.mesh.settings.PulsePreferences;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.annotation.Nullable;

import static org.pulse.mesh.net.PulseTunnelProtocol.*;

/**
 * Orchestrates Pulse mesh transports (Classic EDR RFCOMM + BLE L2CAP CoC + Wi-Fi Direct Turbo),
 * strict Briar KeyAgreement & Bramble Bluetooth coexistence, adaptive battery power tiers,
 * capability handshake sync, Community Server policy enforcement, and Voice/Media frame routing.
 */
public class PulseMeshCoordinator implements Service, PulsePeerNode.RelayPolicy,
		EventListener, Application.ActivityLifecycleCallbacks,
		PulseBluetoothTransport.SocketHandler, PulseBatteryManager.TierListener,
		PulsePreferences.Listener {

	private static final String TAG = "PulseMesh";
	private static final long BACKGROUND_ISOLATION_SAFETY_MS = 15_000L;
	private static final long BRAMBLE_BRIDGE_NEGATIVE_TTL_MS = 30_000L;
	private static final long BT_HANDSHAKE_WATCHDOG_MS = 12_000L;
	private static final int BRIDGE_READ_TIMEOUT_MS = 60_000;

	public interface MeshFrameListener {
		default void onVoiceSignal(PulsePeerNode peer, int streamId, byte[] payload) {
		}
		default void onVoiceOpus(PulsePeerNode peer, int streamId, byte[] payload) {
		}
		default void onVoiceOpusLive(PulsePeerNode peer, int streamId, byte[] payload) {
		}
		default void onMediaChunk(PulsePeerNode peer, int streamId, byte[] payload) {
		}
	}

	private final Application app;
	private final EventBus eventBus;
	private final String localNodeId;
	private final PulseMultipathRouter router;
	private final CommunityServerManager communityServerManager;
	private final PulseDtnManager dtnManager;
	private final PulseCapabilityManager capabilityManager;
	private final PulsePreferences pulsePreferences;
	private final PulseBatteryManager batteryManager;
	private final PluginManager pluginManager;
	private final IdentityManager identityManager;
	private final CryptoComponent crypto;
	private final ContactManager contactManager;
	@Nullable
	private final ConnectionManager connectionManager;
	@Nullable
	private final ConnectionRegistry connectionRegistry;
	private final PulseBluetoothTransport bluetoothTransport;
	private final PulseWifiDirectTransport wifiDirectTransport;
	private final ExecutorService handshakeExecutor = new ThreadPoolExecutor(
			2, 16, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(),
			r -> {
				Thread t = new Thread(r, "PulseMeshHandshake");
				t.setDaemon(true);
				return t;
			},
			new ThreadPoolExecutor.CallerRunsPolicy());
	private final ScheduledExecutorService keepaliveScheduler =
			Executors.newSingleThreadScheduledExecutor(r -> {
				Thread t = new Thread(r, "PulseKeepalive");
				t.setDaemon(true);
				return t;
			});

	private final AtomicBoolean started = new AtomicBoolean(false);
	private final AtomicBoolean nearbyActivityActive = new AtomicBoolean(false);
	private final AtomicBoolean keyAgreementActive = new AtomicBoolean(false);
	private final AtomicInteger activePulseBridgeSessions = new AtomicInteger(0);
	private final Object peerRegistrationLock = new Object();
	private final Set<String> activeDirectBridgeAttempts =
			Collections.newSetFromMap(new ConcurrentHashMap<>());
	private final CopyOnWriteArrayList<MeshFrameListener> frameListeners = new CopyOnWriteArrayList<>();

	@Nullable
	private volatile ScheduledFuture<?> delayedUnpauseFuture;
	@Nullable
	private volatile ScheduledFuture<?> backgroundIsolationSafetyFuture;
	private final Map<String, String> brambleUuidToPeerId = new ConcurrentHashMap<>();
	private final Map<String, Long> brambleUuidNegativeCache = new ConcurrentHashMap<>();
	private volatile boolean lastBroadcastBaseStation = false;
	private volatile boolean lastBroadcastShareNet = false;
	private volatile long lastPingRunMs = 0L;
	private volatile String cachedAuthorHex = "";

	public PulseMeshCoordinator(Application app,
			EventBus eventBus,
			PulseMultipathRouter router,
			CommunityServerManager communityServerManager,
			PulseDtnManager dtnManager,
			PulseCapabilityManager capabilityManager,
			PulsePreferences pulsePreferences,
			PulseBatteryManager batteryManager,
			PluginManager pluginManager,
			IdentityManager identityManager,
			CryptoComponent crypto,
			ContactManager contactManager) {
		this(app, eventBus, router, communityServerManager, dtnManager,
				capabilityManager, pulsePreferences, batteryManager,
				pluginManager, identityManager, crypto, contactManager,
				null, null);
	}

	public PulseMeshCoordinator(Application app,
			EventBus eventBus,
			PulseMultipathRouter router,
			CommunityServerManager communityServerManager,
			PulseDtnManager dtnManager,
			PulseCapabilityManager capabilityManager,
			PulsePreferences pulsePreferences,
			PulseBatteryManager batteryManager,
			PluginManager pluginManager,
			IdentityManager identityManager,
			CryptoComponent crypto,
			ContactManager contactManager,
			@Nullable ConnectionManager connectionManager,
			@Nullable ConnectionRegistry connectionRegistry) {
		this.app = app;
		this.eventBus = eventBus;
		this.localNodeId = UUID.randomUUID().toString().substring(0, 12);
		this.router = router;
		this.communityServerManager = communityServerManager;
		this.dtnManager = dtnManager;
		this.capabilityManager = capabilityManager;
		this.pulsePreferences = pulsePreferences;
		this.batteryManager = batteryManager;
		this.pluginManager = pluginManager;
		this.identityManager = identityManager;
		this.crypto = crypto;
		this.contactManager = contactManager;
		this.connectionManager = connectionManager;
		this.connectionRegistry = connectionRegistry;
		this.bluetoothTransport = new PulseBluetoothTransport(app, localNodeId, this);
		this.wifiDirectTransport = new PulseWifiDirectTransport(
				app, localNodeId, this::onWifiSocketAccepted);

		eventBus.addListener(this);
		app.registerActivityLifecycleCallbacks(this);
		pulsePreferences.addListener(this);

		this.lastBroadcastBaseStation = communityServerManager.isBaseStationEnabled();
		this.lastBroadcastShareNet = communityServerManager.isShareInternetEnabled();

		this.communityServerManager.addListener(stats -> {
			boolean roleChanged = (stats.baseStationEnabled != lastBroadcastBaseStation)
					|| (stats.shareInternetEnabled != lastBroadcastShareNet);
			if (roleChanged) {
				lastBroadcastBaseStation = stats.baseStationEnabled;
				lastBroadcastShareNet = stats.shareInternetEnabled;
				batteryManager.refresh();
				syncCapabilitiesAndTransports();
			}
		});
		this.communityServerManager.addUplinkListener(hasUplink -> syncCapabilitiesAndTransports());
	}

	public PulseBluetoothTransport getBluetoothTransport() {
		return bluetoothTransport;
	}

	public PulseWifiDirectTransport getWifiDirectTransport() {
		return wifiDirectTransport;
	}

	public void addFrameListener(MeshFrameListener listener) {
		frameListeners.addIfAbsent(listener);
	}

	public void removeFrameListener(MeshFrameListener listener) {
		frameListeners.remove(listener);
	}

	public void setMeshUiActive(boolean active) {
		batteryManager.setMeshUiActive(active);
		if (active && started.get() && !bluetoothTransport.isPausedForBriar()
				&& router.getConnectedPeers().isEmpty()) {
			bluetoothTransport.probeBondedPhonesNow();
		}
	}

	@Override
	public void startService() {
		if (!started.compareAndSet(false, true)) return;
		int initialFlags = currentNodeFlags();
		if (BuildConfig.DEBUG) {
			Log.i(TAG, "Starting PulseMeshCoordinator initialFlags=0x"
					+ Integer.toHexString(initialFlags));
		}
		bluetoothTransport.setPreferClassicEdr(pulsePreferences.isPreferBluetoothClassicEdr());
		batteryManager.start();
		batteryManager.addListener(this);
		registerBrambleBridge();
		syncCapabilitiesToCore(initialFlags);
		wifiDirectTransport.start(initialFlags);
		bluetoothTransport.start(initialFlags);
		keepaliveScheduler.scheduleWithFixedDelay(this::sendKeepalivePingsIfNeeded, 30, 30, TimeUnit.SECONDS);
	}

	@Override
	public void stopService() {
		if (!started.compareAndSet(true, false)) return;
		Log.i(TAG, "Stopping PulseMeshCoordinator");
		batteryManager.removeListener(this);
		batteryManager.stop();
		pulsePreferences.removeListener(this);
		keepaliveScheduler.shutdownNow();
		bluetoothTransport.stop();
		wifiDirectTransport.stop();
		router.shutdown();
		handshakeExecutor.shutdownNow();
	}

	public void refreshTransports() {
		if (!started.get()) return;
		registerBrambleBridge();
		notifyBrambleBtPermissionsGranted();
		notifyBrambleLanPermissionsGranted();
		syncCapabilitiesAndTransports();
	}

	private void registerBrambleBridge() {
		Plugin plugin = pluginManager.getPlugin(BluetoothConstants.ID);
		if (plugin instanceof BluetoothPlugin) {
			((BluetoothPlugin) plugin).setMeshBridgeConnector(this::openBrambleBridgeConnection);
		}
	}

	@Nullable
	private DuplexTransportConnection openBrambleBridgeConnection(String uuid) {
		Plugin plugin = pluginManager.getPlugin(BluetoothConstants.ID);
		if (!(plugin instanceof BluetoothPlugin)) return null;
		BluetoothPlugin btPlugin = (BluetoothPlugin) plugin;
		long now = System.currentTimeMillis();
		List<PulsePeerNode> candidates = selectBridgeCandidatePeers(
				uuid, router.getConnectedPeers(), brambleUuidToPeerId.get(uuid),
				brambleUuidNegativeCache, now);
		int readTimeoutMs = Math.max(BRIDGE_READ_TIMEOUT_MS, btPlugin.getMaxIdleTime() * 2);
		for (PulsePeerNode peer : candidates) {
			if (!peer.isConnected()) continue;
			try {
				Socket sock = peer.openBlindTunnelSocket(
						PulsePeerNode.BRAMBLE_BRIDGE_HOST_PREFIX + uuid, 1, 2_500);
				sock.setSoTimeout(readTimeoutMs);
				brambleUuidToPeerId.put(uuid, peer.getPeerId());
				brambleUuidNegativeCache.remove(peer.getPeerId() + ":" + uuid);
				Log.i(TAG, "Opened Bramble-over-PulseMesh bridge via " + peer.getLinkType());
				return new PulseBridgeTransportConnection(
						btPlugin, sock, activePulseBridgeSessions, btPlugin::onBridgeConnectionClosed);
			} catch (IOException e) {
				String msg = e.getMessage();
				if (msg != null && msg.contains("No matching local Bramble UUID")) {
					brambleUuidNegativeCache.put(peer.getPeerId() + ":" + uuid,
							System.currentTimeMillis() + BRAMBLE_BRIDGE_NEGATIVE_TTL_MS);
					brambleUuidToPeerId.remove(uuid, peer.getPeerId());
				}
			}
		}
		return null;
	}

	public static List<PulsePeerNode> selectBridgeCandidatePeers(String uuid,
			List<PulsePeerNode> connectedPeers,
			@Nullable String preferredPeerId,
			Map<String, Long> negativeCache,
			long nowMs) {
		List<PulsePeerNode> preferred = new ArrayList<>();
		List<PulsePeerNode> others = new ArrayList<>();
		for (PulsePeerNode p : connectedPeers) {
			if (!p.isConnected()) continue;
			if (preferredPeerId != null && preferredPeerId.equals(p.getPeerId())) {
				preferred.add(p);
				continue;
			}
			Long blockedUntil = negativeCache.get(p.getPeerId() + ":" + uuid);
			if (blockedUntil != null && blockedUntil > nowMs) {
				continue;
			}
			others.add(p);
		}
		others.sort((a, b) -> {
			int authCmp = Boolean.compare(!a.isIdentityVerified(), !b.isIdentityVerified());
			if (authCmp != 0) return authCmp;
			return Boolean.compare(!a.getLinkType().isBluetooth(), !b.getLinkType().isBluetooth());
		});
		List<PulsePeerNode> ordered = new ArrayList<>(preferred.size() + others.size());
		ordered.addAll(preferred);
		ordered.addAll(others);
		return ordered;
	}

	private void clearBridgeNegativeCacheForPeer(String peerId) {
		String prefix = peerId + ":";
		brambleUuidNegativeCache.keySet().removeIf(k -> k.startsWith(prefix));
	}

	public void notifyBrambleBtPermissionsGranted() {
		Plugin plugin = pluginManager.getPlugin(BluetoothConstants.ID);
		if (plugin instanceof BluetoothPlugin) {
			((BluetoothPlugin) plugin).onBluetoothPermissionGranted();
		}
	}

	public void notifyBrambleLanPermissionsGranted() {
		if (!AndroidUtils.hasLocalNetworkPermission(app)) return;
		Plugin plugin = pluginManager.getPlugin(LanTcpConstants.ID);
		if (plugin != null && plugin.getState() == Plugin.State.DISABLED) {
			pluginManager.setPluginEnabled(LanTcpConstants.ID, true);
		}
	}

	@Override
	public void onPowerTierChanged(PulseBatteryManager.PowerTier tier) {
		bluetoothTransport.setPowerTier(tier);
		wifiDirectTransport.setPowerTier(tier);
	}

	@Override
	public void onPulsePreferencesChanged() {
		bluetoothTransport.setPreferClassicEdr(pulsePreferences.isPreferBluetoothClassicEdr());
	}

	private int currentNodeFlags() {
		boolean wifiReady = wifiDirectTransport.isWifiHardwareEnabled()
				&& wifiDirectTransport.getListeningPort() > 0;
		return communityServerManager.buildNodeFlags(wifiReady);
	}

	private void syncCapabilitiesAndTransports() {
		int flags = currentNodeFlags();
		syncCapabilitiesToCore(flags);
		if (started.get()) {
			bluetoothTransport.ensureActive(flags);
			wifiDirectTransport.ensureActive(flags);
		}
		byte[] hello = buildHello().encode();
		for (PulsePeerNode peer : router.getConnectedPeers()) {
			peer.sendFrameSafe(FRAME_HELLO, 0, hello);
		}
	}

	private void syncCapabilitiesToCore(int flags) {
		CommunityServerManager.CommunityStats s = communityServerManager.getStats();
		capabilityManager.updateLocalCapabilities(new PulsePeerCapabilities(
				flags,
				PulseBluetoothTransport.PULSE_WAN_RFCOMM_UUID.toString(),
				s.maxSpeedMbps * 1000,
				s.cacheMaxGb * 1024,
				System.currentTimeMillis()
		));
	}

	private void sendKeepalivePingsIfNeeded() {
		if (!started.get()) return;
		java.util.List<PulsePeerNode> connected = router.getConnectedPeers();
		if (connected.isEmpty()) return;
		long now = System.currentTimeMillis();
		long minInterval = batteryManager.getCurrentTier() == PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND
				? 60_000L : 30_000L;
		if (now - lastPingRunMs < minInterval - 2_000L) return;
		lastPingRunMs = now;
		for (PulsePeerNode peer : connected) {
			peer.sendPing();
		}
	}

	private String getLocalAuthorHex() {
		String cached = cachedAuthorHex;
		if (!cached.isEmpty()) return cached;
		try {
			byte[] bytes = identityManager.getLocalAuthor().getId().getBytes();
			StringBuilder sb = new StringBuilder(bytes.length * 2);
			for (byte b : bytes) {
				sb.append(String.format("%02x", b & 0xFF));
			}
			cachedAuthorHex = sb.toString();
			return cachedAuthorHex;
		} catch (Exception e) {
			return "";
		}
	}

	@Nullable
	private LocalAuthor getLocalAuthorOrNull() {
		try {
			return identityManager.getLocalAuthor();
		} catch (Exception e) {
			return null;
		}
	}

	private HelloPayload buildHello() {
		return buildHelloWithAuth(new byte[0], new byte[0]);
	}

	private HelloPayload buildHelloWithAuth(byte[] authNonce, byte[] ephPub) {
		boolean wifiReady = wifiDirectTransport.isWifiHardwareEnabled()
				&& wifiDirectTransport.getListeningPort() > 0;
		CommunityServerManager.CommunityStats s = communityServerManager.getStats();
		String host = wifiDirectTransport.getGroupOwnerAddress() != null
				? wifiDirectTransport.getGroupOwnerAddress() : "";
		String classicAddr = bluetoothTransport.getLocalClassicAddressIfAvailable();
		return new HelloPayload(
				localNodeId,
				communityServerManager.buildNodeFlags(wifiReady),
				s.maxSpeedMbps,
				s.cacheMaxGb * 1024,
				s.currentBatteryPct,
				host,
				wifiDirectTransport.getListeningPort(),
				wifiDirectTransport.getLocalAuthToken(),
				classicAddr == null ? "" : classicAddr,
				getLocalAuthorHex(),
				authNonce,
				ephPub
		);
	}

	public static final class HandshakeResult {
		public final HelloPayload remoteHello;
		public final boolean identityVerified;
		public final String verifiedAuthorHex;
		@Nullable
		public final byte[] linkVoiceSessionKey;

		public HandshakeResult(HelloPayload remoteHello, boolean identityVerified,
				String verifiedAuthorHex, @Nullable byte[] linkVoiceSessionKey) {
			this.remoteHello = remoteHello;
			this.identityVerified = identityVerified;
			this.verifiedAuthorHex = verifiedAuthorHex == null ? "" : verifiedAuthorHex;
			this.linkVoiceSessionKey = linkVoiceSessionKey;
		}
	}

	public static HandshakeResult performAuthenticatedHandshake(
			InputStream in, OutputStream out, boolean sendHelloAck,
			HelloPayload localHello, byte[] localNonce, @Nullable KeyPair localEphKeyPair,
			@Nullable LocalAuthor localAuthor, CryptoComponent crypto,
			@Nullable ContactManager contactManager) throws IOException {
		writeFrame(out, sendHelloAck ? FRAME_HELLO_ACK : FRAME_HELLO, 0, localHello.encode());
		Frame ack = readFrame(in);
		if (ack.type != FRAME_HELLO && ack.type != FRAME_HELLO_ACK) {
			throw new IOException("Expected HELLO frame, got " + ack.type);
		}
		HelloPayload remoteHello = HelloPayload.decode(ack.payload);
		if (localHello.nodeId.equals(remoteHello.nodeId)) {
			return new HandshakeResult(remoteHello, false, "", null);
		}
		if (localAuthor != null && localNonce != null && localNonce.length == 32
				&& localEphKeyPair != null
				&& remoteHello.authNonce != null && remoteHello.authNonce.length == 32
				&& remoteHello.ephemeralPublicKey != null
				&& remoteHello.ephemeralPublicKey.length == 32) {
			String localAuthorHex = toHexBytes(localAuthor.getId().getBytes());
			byte[] localEphPub = localEphKeyPair.getPublic().getEncoded();
			byte[] localTranscript = AuthProofPayload.buildAuthTranscript(
					localAuthorHex, localHello.nodeId, remoteHello.nodeId,
					localNonce, remoteHello.authNonce,
					localEphPub, remoteHello.ephemeralPublicKey);
			final byte[] signature;
			try {
				signature = crypto.sign(AUTH_SIGNATURE_LABEL, localTranscript,
						localAuthor.getPrivateKey());
			} catch (GeneralSecurityException e) {
				throw new IOException("Failed to sign peer auth challenge", e);
			}
			AuthProofPayload localProof = new AuthProofPayload(
					localAuthorHex,
					localAuthor.getFormatVersion(),
					localAuthor.getName(),
					localAuthor.getPublicKey().getEncoded(),
					signature,
					remoteHello.authNonce);
			writeFrame(out, FRAME_AUTH_PROOF, 0, localProof.encode());

			Frame proofFrame = readFrame(in);
			if (proofFrame.type != FRAME_AUTH_PROOF) {
				throw new IOException("Expected AUTH_PROOF frame, got " + proofFrame.type);
			}
			AuthProofPayload remoteProof = AuthProofPayload.decode(proofFrame.payload);
			if (!MessageDigest.isEqual(remoteProof.challengeNonceEcho, localNonce)) {
				throw new IOException("Peer identity verification failed: challenge nonce mismatch");
			}
			String claimedAuthorHex = remoteProof.authorIdHex.toLowerCase(Locale.US);
			if (claimedAuthorHex.isEmpty()
					|| !claimedAuthorHex.equalsIgnoreCase(remoteHello.authorIdHex)) {
				throw new IOException("Peer identity verification failed: authorIdHex mismatch");
			}
			byte[] verBytes = new byte[ByteUtils.INT_32_BYTES];
			ByteUtils.writeUint32(remoteProof.authorFormatVersion, verBytes, 0);
			byte[] expectedAuthorId = crypto.hash(AuthorId.LABEL, verBytes,
					StringUtils.toUtf8(remoteProof.authorName), remoteProof.authorPublicKey);
			if (!toHexBytes(expectedAuthorId).equalsIgnoreCase(claimedAuthorHex)) {
				throw new IOException("Peer identity verification failed: AuthorId hash mismatch");
			}
			try {
				PublicKey remoteSigKey = crypto.getSignatureKeyParser()
						.parsePublicKey(remoteProof.authorPublicKey);
				if (contactManager != null) {
					for (Contact c : contactManager.getContacts()) {
						String cHex = toHexBytes(c.getAuthor().getId().getBytes());
						if (cHex.equalsIgnoreCase(claimedAuthorHex)) {
							if (!MessageDigest.isEqual(c.getAuthor().getPublicKey().getEncoded(),
									remoteProof.authorPublicKey)) {
								throw new IOException(
										"Peer identity verification failed: contact key mismatch");
							}
							break;
						}
					}
				}
				byte[] expectedRemoteTranscript = AuthProofPayload.buildAuthTranscript(
						claimedAuthorHex, remoteHello.nodeId, localHello.nodeId,
						remoteHello.authNonce, localNonce,
						remoteHello.ephemeralPublicKey, localEphPub);
				if (!crypto.verifySignature(remoteProof.signature, AUTH_SIGNATURE_LABEL,
						expectedRemoteTranscript, remoteSigKey)) {
					throw new IOException("Peer identity verification failed: invalid Ed25519 signature");
				}
				PublicKey remoteEphPub = crypto.getAgreementKeyParser()
						.parsePublicKey(remoteHello.ephemeralPublicKey);
				boolean localFirst = localAuthorHex.compareToIgnoreCase(claimedAuthorHex) <= 0;
				byte[] n1 = localFirst ? localNonce : remoteHello.authNonce;
				byte[] n2 = localFirst ? remoteHello.authNonce : localNonce;
				SecretKey shared = crypto.deriveSharedSecret(
						VOICE_KEY_DERIVE_LABEL, remoteEphPub, localEphKeyPair, n1, n2);
				return new HandshakeResult(remoteHello, true, claimedAuthorHex, shared.getBytes());
			} catch (IOException e) {
				throw e;
			} catch (Exception e) {
				throw new IOException("Peer identity verification failed", e);
			}
		}
		return new HandshakeResult(remoteHello, false, "", null);
	}

	private static String toHexBytes(byte[] bytes) {
		StringBuilder sb = new StringBuilder(bytes.length * 2);
		for (byte b : bytes) {
			sb.append(String.format(Locale.US, "%02x", b & 0xFF));
		}
		return sb.toString();
	}

	@Override
	public int getConnectedMeshPeerCount() {
		return router.getConnectedPeers().size();
	}

	@Override
	public void onBluetoothAdapterTurnedOff() {
		for (PulsePeerNode peer : router.getConnectedPeers()) {
			if (peer.getLinkType().isBluetooth()) {
				peer.close();
			}
		}
	}

	public void triggerBrambleBridgeSync() {
		if (!started.get()) return;
		Plugin plugin = pluginManager.getPlugin(BluetoothConstants.ID);
		if (plugin instanceof BluetoothPlugin) {
			((BluetoothPlugin) plugin).onMeshPeerAvailable();
		}
		for (PulsePeerNode peer : router.getConnectedPeers()) {
			if (peer.isConnected() && peer.isIdentityVerified()) {
				scheduleDirectBrambleBridgeIfContact(peer);
			}
		}
		keepaliveScheduler.schedule(() -> {
			if (started.get()) {
				eventBus.broadcast(new TransportPollRequestedEvent(BluetoothConstants.ID));
			}
		}, 400, TimeUnit.MILLISECONDS);
	}

	@Nullable
	private Contact findContactByVerifiedAuthor(@Nullable String verifiedAuthorHex) {
		if (verifiedAuthorHex == null || verifiedAuthorHex.isEmpty()) return null;
		try {
			for (Contact c : contactManager.getContacts()) {
				String hex = toHexBytes(c.getAuthor().getId().getBytes());
				if (verifiedAuthorHex.equalsIgnoreCase(hex)) {
					return c;
				}
			}
		} catch (Exception ignored) {
		}
		return null;
	}

	private void scheduleDirectBrambleBridgeIfContact(PulsePeerNode peer) {
		if (!started.get() || connectionManager == null || connectionRegistry == null) return;
		if (!peer.isConnected() || !peer.isIdentityVerified()) return;
		String peerAuthorHex = peer.getVerifiedAuthorHex();
		Contact contact = findContactByVerifiedAuthor(peerAuthorHex);
		if (contact == null) return;
		ContactId cid = contact.getId();
		if (connectionRegistry.isConnected(cid, BluetoothConstants.ID)) return;

		String localHex = getLocalAuthorHex();
		boolean initiator = !localHex.isEmpty() && localHex.compareToIgnoreCase(peerAuthorHex) < 0;
		long delayMs = initiator ? 200L : 2_500L;
		keepaliveScheduler.schedule(() -> {
			if (!started.get() || !peer.isConnected()
					|| connectionRegistry.isConnected(cid, BluetoothConstants.ID)) {
				return;
			}
			handshakeExecutor.execute(() -> openDirectBrambleBridgeNow(peer, cid));
		}, delayMs, TimeUnit.MILLISECONDS);
	}

	private void openDirectBrambleBridgeNow(PulsePeerNode peer, ContactId contactId) {
		if (!started.get() || connectionManager == null || connectionRegistry == null) return;
		if (!peer.isConnected() || connectionRegistry.isConnected(contactId, BluetoothConstants.ID)) {
			return;
		}
		Plugin plugin = pluginManager.getPlugin(BluetoothConstants.ID);
		if (plugin == null) return;
		if (!activeDirectBridgeAttempts.add(peer.getPeerId())) return;
		try {
			if (connectionRegistry.isConnected(contactId, BluetoothConstants.ID)) return;
			int readTimeoutMs = Math.max(BRIDGE_READ_TIMEOUT_MS, plugin.getMaxIdleTime() * 2);
			Socket sock = peer.openBlindTunnelSocket(
					PulsePeerNode.BRAMBLE_BRIDGE_DIRECT_HOST, 1, 4_000);
			sock.setSoTimeout(readTimeoutMs);
			PulseBridgeTransportConnection conn =
					new PulseBridgeTransportConnection(plugin, sock, activePulseBridgeSessions, null);
			Log.i(TAG, "Opened direct AuthorId-authenticated Bramble bridge via " + peer.getLinkType());
			connectionManager.manageOutgoingConnection(contactId, BluetoothConstants.ID, conn);
		} catch (IOException ignored) {
		} finally {
			activeDirectBridgeAttempts.remove(peer.getPeerId());
		}
	}

	public static int transportRank(PulsePeerNode.LinkType type) {
		if (type == null) return 0;
		if (type.isWifi()) return 3;
		if (type == PulsePeerNode.LinkType.BLUETOOTH_CLASSIC) return 2;
		return 1;
	}

	public static boolean shouldKeepExistingPeer(PulsePeerNode.LinkType existingType,
			int existingActiveTunnels, PulsePeerNode.LinkType newType,
			boolean incoming, String localNodeId, String remoteNodeId) {
		int existingRank = transportRank(existingType);
		int newRank = transportRank(newType);
		if (existingRank > newRank) return true;
		if (existingRank < newRank) return false;
		if (existingActiveTunnels > 0) return true;
		return (incoming && localNodeId.compareTo(remoteNodeId) < 0)
				|| (!incoming && localNodeId.compareTo(remoteNodeId) > 0);
	}

	/**
	 * Immediately nudges bonded Bluetooth probes and Bramble BT polling when the user opens a
	 * voice session or sends an offline message.
	 */
	public void wakeMeshAndBridgeForMessaging() {
		if (!started.get()) return;
		batteryManager.setMeshUiActive(true);
		if (!bluetoothTransport.isPausedForBriar() && router.getConnectedPeers().isEmpty()) {
			bluetoothTransport.probeBondedPhonesNow();
		}
		triggerBrambleBridgeSync();
	}
	@Override
	public boolean isNodeHashConnected(int nodeHash) {
		for (PulsePeerNode p : router.getConnectedPeers()) {
			if (PulseBluetoothTransport.computeNodeHash(p.getPeerId()) == nodeHash) {
				return true;
			}
		}
		return false;
	}

	@Override
	public boolean hasClassicConnectionForNode(int nodeHash) {
		for (PulsePeerNode p : router.getConnectedPeers()) {
			if (PulseBluetoothTransport.computeNodeHash(p.getPeerId()) == nodeHash
					&& p.getLinkType() == PulsePeerNode.LinkType.BLUETOOTH_CLASSIC) {
				return true;
			}
		}
		return false;
	}

	@Override
	public void onBluetoothStreamConnected(String remoteKey, BluetoothSocket socket,
			PulsePeerNode.LinkType linkType, boolean incoming) {
		handshakeExecutor.execute(() -> {
			ScheduledFuture<?> handshakeWatchdog = null;
			try {
				if (bluetoothTransport.isPausedForBriar()) {
					bluetoothTransport.markDisconnected(remoteKey);
					socket.close();
					return;
				}
				registerBrambleBridge();
				final String remoteBtAddr = (linkType == PulsePeerNode.LinkType.BLUETOOTH_CLASSIC
						&& socket.getRemoteDevice() != null)
						? socket.getRemoteDevice().getAddress() : null;
				if (remoteBtAddr != null) {
					Plugin btPlugin = pluginManager.getPlugin(BluetoothConstants.ID);
					if (btPlugin instanceof BluetoothPlugin) {
						((BluetoothPlugin) btPlugin).registerKnownPeerAddress(remoteBtAddr);
					}
				}
				InputStream in = socket.getInputStream();
				OutputStream out = socket.getOutputStream();
				byte[] localNonce = new byte[32];
				crypto.getSecureRandom().nextBytes(localNonce);
				KeyPair localEph = crypto.generateAgreementKeyPair();
				HelloPayload localHello = buildHelloWithAuth(
						localNonce, localEph.getPublic().getEncoded());
				handshakeWatchdog = keepaliveScheduler.schedule(() -> {
					Log.w(TAG, "Bluetooth handshake watchdog expired (" + remoteKey + ")");
					try {
						socket.close();
					} catch (IOException ignored) {
					}
				}, BT_HANDSHAKE_WATCHDOG_MS, TimeUnit.MILLISECONDS);
				HandshakeResult hs = performAuthenticatedHandshake(
						in, out, false, localHello, localNonce, localEph,
						getLocalAuthorOrNull(), crypto, contactManager);
				handshakeWatchdog.cancel(false);
				handshakeWatchdog = null;
				HelloPayload remoteHello = hs.remoteHello;
				if (localNodeId.equals(remoteHello.nodeId)) {
					bluetoothTransport.markDisconnected(remoteKey);
					socket.close();
					return;
				}
				if (hs.identityVerified && remoteBtAddr != null) {
					bluetoothTransport.registerVerifiedPeerClassicMac(
							hs.verifiedAuthorHex, remoteBtAddr);
				}

				final PulsePeerNode registeredPeer;
				final boolean upgradedExisting;
				synchronized (peerRegistrationLock) {
					PulsePeerNode existing = findPeerById(remoteHello.nodeId);
					if (existing != null && existing.isConnected()) {
						if (shouldKeepExistingPeer(existing.getLinkType(),
								existing.getActiveTunnelCount(), linkType, incoming,
								localNodeId, remoteHello.nodeId)) {
							if (BuildConfig.DEBUG) {
								Log.i(TAG, "Keeping existing " + existing.getLinkType()
										+ " peer over duplicate/inferior " + linkType);
							}
							bluetoothTransport.markDisconnected(remoteKey);
							socket.close();
							return;
						}
						if (transportRank(linkType) > transportRank(existing.getLinkType())) {
							if (existing.isIdentityVerified() && (!hs.identityVerified
									|| !existing.getVerifiedAuthorHex().equalsIgnoreCase(hs.verifiedAuthorHex))) {
								bluetoothTransport.markDisconnected(remoteKey);
								socket.close();
								return;
							}
							if (hs.identityVerified) {
								existing.setAuthenticatedIdentity(hs.verifiedAuthorHex, hs.linkVoiceSessionKey);
							}
							if (BuildConfig.DEBUG) {
								Log.i(TAG, "Upgrading peer " + existing.getLinkType() + " -> " + linkType);
							}
							if (remoteBtAddr != null) {
								setBrambleAddressMeshManaged(remoteBtAddr, true);
							}
							existing.addDisconnectListener(p -> {
								bluetoothTransport.markDisconnected(remoteKey);
								if (remoteBtAddr != null) {
									setBrambleAddressMeshManaged(remoteBtAddr, false);
								}
							});
							existing.upgradeTransport(linkType, in, out, socket);
							registeredPeer = existing;
							upgradedExisting = true;
						} else {
							registeredPeer = createAndRegisterBluetoothPeerLocked(
									remoteKey, remoteBtAddr, linkType, in, out, socket, remoteHello, hs);
							upgradedExisting = false;
						}
					} else {
						registeredPeer = createAndRegisterBluetoothPeerLocked(
								remoteKey, remoteBtAddr, linkType, in, out, socket, remoteHello, hs);
						upgradedExisting = false;
					}
				}

				if (upgradedExisting) {
					router.notifyPeerUpdated();
					triggerBrambleBridgeSync();
					return;
				}

				Log.i(TAG, "Bluetooth Mesh Peer REGISTERED: link=" + linkType
						+ " verified=" + hs.identityVerified
						+ " communityGateway=" + ((remoteHello.nodeFlags & NODE_TYPE_COMMUNITY_GATEWAY) != 0)
						+ " internetUplink=" + ((remoteHello.nodeFlags & FLAG_INTERNET_UPLINK) != 0));

				dtnManager.syncWithPeer(registeredPeer);
				PulseDiagnosticsStore.recordEvent(app, "MESH",
						"Peer connected via " + linkType);
				triggerBrambleBridgeSync();

				// Deterministic initiator/follower BLE L2CAP -> Classic EDR RFCOMM upgrade
				if (linkType == PulsePeerNode.LinkType.BLUETOOTH_BLE
						&& pulsePreferences.isPreferBluetoothClassicEdr()) {
					final int remoteHash = PulseBluetoothTransport.computeNodeHash(remoteHello.nodeId);
					final String verifiedHex = hs.identityVerified ? hs.verifiedAuthorHex : null;
					boolean upgradeInitiator = localNodeId.compareTo(remoteHello.nodeId) < 0;
					long upgradeDelayMs = upgradeInitiator ? 300L : 4_000L;
					keepaliveScheduler.schedule(() -> {
						if (!started.get() || !registeredPeer.isConnected()
								|| hasClassicConnectionForNode(remoteHash)) {
							return;
						}
						bluetoothTransport.tryUpgradeBondedPeerToClassicRfcomm(
								remoteHello.nodeId, verifiedHex, remoteHello.classicBtAddress);
					}, upgradeDelayMs, TimeUnit.MILLISECONDS);
				}

				if ((remoteHello.nodeFlags & FLAG_WIFI_DIRECT_READY) != 0
						&& !remoteHello.wifiDirectHost.isEmpty()
						&& remoteHello.wifiDirectPort > 0) {
					onWifiUpgradeRequested(registeredPeer, remoteHello);
				}
			} catch (Throwable e) {
				Log.w(TAG, "Bluetooth mesh handshake failed (" + remoteKey + "): " + e.getMessage());
				bluetoothTransport.markDisconnected(remoteKey);
				try {
					socket.close();
				} catch (IOException ignored) {
				}
			} finally {
				if (handshakeWatchdog != null) {
					handshakeWatchdog.cancel(false);
				}
			}
		});
	}

	private PulsePeerNode createAndRegisterBluetoothPeerLocked(
			String remoteKey, @Nullable String remoteBtAddr,
			PulsePeerNode.LinkType linkType,
			InputStream in, OutputStream out, BluetoothSocket socket,
			HelloPayload remoteHello, HandshakeResult hs) {
		PulsePeerNode peer = new PulsePeerNode(
				remoteHello.nodeId,
				linkType,
				in, out, socket, remoteHello, this);
		if (hs.identityVerified) {
			peer.setAuthenticatedIdentity(hs.verifiedAuthorHex, hs.linkVoiceSessionKey);
		}
		if (remoteBtAddr != null) {
			setBrambleAddressMeshManaged(remoteBtAddr, true);
		}
		router.registerPeer(peer);
		clearBridgeNegativeCacheForPeer(peer.getPeerId());
		peer.addDisconnectListener(p -> {
			bluetoothTransport.markDisconnected(remoteKey);
			if (remoteBtAddr != null) {
				setBrambleAddressMeshManaged(remoteBtAddr, false);
			}
		});
		peer.startReaderLoop();
		return peer;
	}

	private void setBrambleAddressMeshManaged(String btAddr, boolean active) {
		Plugin btPlugin = pluginManager.getPlugin(BluetoothConstants.ID);
		if (btPlugin instanceof BluetoothPlugin) {
			((BluetoothPlugin) btPlugin).setPeerAddressMeshManaged(btAddr, active);
		}
	}

	private void onWifiSocketAccepted(Socket socket, String authToken,
			PulsePeerNode.LinkType linkType) {
		handshakeExecutor.execute(() -> {
			try {
				socket.setSoTimeout(10_000);
				InputStream in = socket.getInputStream();
				OutputStream out = socket.getOutputStream();
				byte[] localNonce = new byte[32];
				crypto.getSecureRandom().nextBytes(localNonce);
				KeyPair localEph = crypto.generateAgreementKeyPair();
				HelloPayload localHello = buildHelloWithAuth(
						localNonce, localEph.getPublic().getEncoded());
				HandshakeResult hs = performAuthenticatedHandshake(
						in, out, true, localHello, localNonce, localEph,
						getLocalAuthorOrNull(), crypto, contactManager);
				socket.setSoTimeout(0);
				HelloPayload remoteHello = hs.remoteHello;
				if (localNodeId.equals(remoteHello.nodeId)) {
					socket.close();
					return;
				}
				Log.i(TAG, "Wi-Fi (" + linkType + ") Mesh Peer REGISTERED: verified="
						+ hs.identityVerified);
				PulseDiagnosticsStore.recordEvent(app, "MESH",
						"Peer connected via " + linkType);
				PulsePeerNode newPeerToSync = null;
				boolean upgraded = false;
				synchronized (peerRegistrationLock) {
					PulsePeerNode existing = findPeerById(remoteHello.nodeId);
					if (existing != null && existing.isConnected()) {
						if (existing.getLinkType().isBluetooth()) {
							if (existing.isIdentityVerified() && (!hs.identityVerified
									|| !existing.getVerifiedAuthorHex().equalsIgnoreCase(hs.verifiedAuthorHex))) {
								socket.close();
								return;
							}
							if (hs.identityVerified) {
								existing.setAuthenticatedIdentity(hs.verifiedAuthorHex, hs.linkVoiceSessionKey);
							}
							existing.upgradeTransport(linkType, in, out, socket);
							upgraded = true;
						} else {
							socket.close();
							return;
						}
					} else {
						PulsePeerNode peer = new PulsePeerNode(
								remoteHello.nodeId,
								linkType,
								in, out, socket, remoteHello, this);
						if (hs.identityVerified) {
							peer.setAuthenticatedIdentity(hs.verifiedAuthorHex, hs.linkVoiceSessionKey);
						}
						router.registerPeer(peer);
						clearBridgeNegativeCacheForPeer(peer.getPeerId());
						peer.startReaderLoop();
						newPeerToSync = peer;
					}
				}
				if (upgraded) {
					router.notifyPeerUpdated();
				} else if (newPeerToSync != null) {
					dtnManager.syncWithPeer(newPeerToSync);
				}
				triggerBrambleBridgeSync();
			} catch (IOException e) {
				try {
					socket.close();
				} catch (IOException ignored) {
				}
			}
		});
	}

	@Nullable
	private PulsePeerNode findPeerById(String nodeId) {
		for (PulsePeerNode p : router.getConnectedPeers()) {
			if (p.getPeerId().equals(nodeId)) return p;
		}
		return null;
	}

	@Nullable
	public PulsePeerNode findPeerByAuthorHex(String authorHex) {
		if (authorHex == null || authorHex.isEmpty()) return null;
		for (PulsePeerNode p : router.getConnectedPeers()) {
			if (p.isConnected() && p.isIdentityVerified()
					&& authorHex.equalsIgnoreCase(p.getVerifiedAuthorHex())) {
				return p;
			}
		}
		return null;
	}

	private void enterBriarHandshakeIsolation() {
		ScheduledFuture<?> f = delayedUnpauseFuture;
		if (f != null) {
			f.cancel(false);
			delayedUnpauseFuture = null;
		}
		bluetoothTransport.setPausedForBriarHandshake(true);
		wifiDirectTransport.setPausedForBriarHandshake(true);
		// Close active Bluetooth mesh peers so Bramble KeyAgreement & ContactExchange have clean ACL slots
		for (PulsePeerNode peer : router.getConnectedPeers()) {
			if (peer.getLinkType().isBluetooth()) {
				peer.close();
			}
		}
	}

	private void exitBriarHandshakeIsolationSoon(long delayMs) {
		ScheduledFuture<?> prev = delayedUnpauseFuture;
		if (prev != null) prev.cancel(false);
		if (delayMs <= 0) {
			if (!nearbyActivityActive.get()) {
				keyAgreementActive.set(false);
				bluetoothTransport.setPausedForBriarHandshake(false);
				wifiDirectTransport.setPausedForBriarHandshake(false);
			}
			return;
		}
		delayedUnpauseFuture = keepaliveScheduler.schedule(() -> {
			keyAgreementActive.set(false);
			if (!nearbyActivityActive.get() && started.get()) {
				bluetoothTransport.setPausedForBriarHandshake(false);
				wifiDirectTransport.setPausedForBriarHandshake(false);
			}
		}, delayMs, TimeUnit.MILLISECONDS);
	}

	@Override
	public void eventOccurred(Event e) {
		if (e instanceof KeyAgreementListeningEvent
				|| e instanceof KeyAgreementWaitingEvent
				|| e instanceof KeyAgreementStartedEvent) {
			keyAgreementActive.set(true);
			enterBriarHandshakeIsolation();
		} else if (e instanceof KeyAgreementFinishedEvent) {
			// Keep Pulse BT isolated briefly while ContactExchangeManager finishes over RFCOMM,
			// then automatically resume mesh radio even if the user enters chat directly.
			Log.i(TAG, "KeyAgreementFinishedEvent: scheduling automatic mesh resume after ContactExchange");
			exitBriarHandshakeIsolationSoon(15_000L);
		} else if (e instanceof KeyAgreementFailedEvent
				|| e instanceof KeyAgreementAbortedEvent
				|| e instanceof KeyAgreementStoppedListeningEvent) {
			keyAgreementActive.set(false);
			if (!nearbyActivityActive.get()) {
				exitBriarHandshakeIsolationSoon(12_000L);
			}
		} else if (e instanceof ConnectionClosedEvent) {
			ConnectionClosedEvent cce = (ConnectionClosedEvent) e;
			if (cce.getTransportId().equals(BluetoothConstants.ID)) {
				bluetoothTransport.setYieldedForBrambleSync(false);
			}
		}
	}

	@Override
	public void onActivityCreated(Activity activity, @Nullable Bundle savedInstanceState) {
	}

	@Override
	public void onActivityStarted(Activity activity) {
	}

	@Override
	public void onActivityResumed(Activity activity) {
		if (activity instanceof AddNearbyContactActivity
				|| activity instanceof ConnectViaBluetoothActivity) {
			ScheduledFuture<?> safety = backgroundIsolationSafetyFuture;
			if (safety != null) {
				safety.cancel(false);
				backgroundIsolationSafetyFuture = null;
			}
			nearbyActivityActive.set(true);
			enterBriarHandshakeIsolation();
		} else {
			ScheduledFuture<?> safety = backgroundIsolationSafetyFuture;
			if (safety != null) {
				safety.cancel(false);
				backgroundIsolationSafetyFuture = null;
			}
			nearbyActivityActive.set(false);
			if (!keyAgreementActive.get()) {
				exitBriarHandshakeIsolationSoon(0L);
			}
			if (started.get() && !bluetoothTransport.isPausedForBriar()) {
				int flags = currentNodeFlags();
				bluetoothTransport.ensureActive(flags);
				wifiDirectTransport.ensureActive(flags);
			}
		}
	}

	@Override
	public void onActivityPaused(Activity activity) {
	}

	@Override
	public void onActivityStopped(Activity activity) {
		if (activity instanceof AddNearbyContactActivity
				|| activity instanceof ConnectViaBluetoothActivity) {
			ScheduledFuture<?> prevSafety = backgroundIsolationSafetyFuture;
			if (prevSafety != null) {
				prevSafety.cancel(false);
				backgroundIsolationSafetyFuture = null;
			}
			if (activity.isFinishing()) {
				nearbyActivityActive.set(false);
				exitBriarHandshakeIsolationSoon(5_000L);
			} else {
				backgroundIsolationSafetyFuture = keepaliveScheduler.schedule(() -> {
					if (started.get() && nearbyActivityActive.compareAndSet(true, false)) {
						Log.i(TAG, "Background safety timer expired: releasing Briar BT/Wi-Fi isolation");
						exitBriarHandshakeIsolationSoon(0L);
					}
				}, BACKGROUND_ISOLATION_SAFETY_MS, TimeUnit.MILLISECONDS);
			}
		}
	}

	@Override
	public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
	}

	@Override
	public void onActivityDestroyed(Activity activity) {
	}

	@Override
	public boolean canRelayNow() {
		return communityServerManager.canRelayNow();
	}

	@Override
	public boolean canPeerRelay(PulsePeerNode peer) {
		if (!communityServerManager.canRelayForPeer(peer.getPeerId())) {
			return false;
		}
		if (!pulsePreferences.isBaseStationContactsOnly()) {
			return true;
		}
		return isPeerAuthorizedForBaseStation(
				true,
				peer.isIdentityVerified(),
				peer.getVerifiedAuthorHex(),
				loadKnownContactAuthorHexes());
	}

	public static boolean isPeerAuthorizedForBaseStation(boolean contactsOnly,
			boolean peerVerified, @Nullable String verifiedAuthorHex,
			Set<String> knownContactAuthorHexes) {
		if (!contactsOnly) return true;
		if (!peerVerified || verifiedAuthorHex == null || verifiedAuthorHex.isEmpty()) {
			return false;
		}
		return knownContactAuthorHexes.contains(verifiedAuthorHex.toLowerCase(Locale.US));
	}

	private Set<String> loadKnownContactAuthorHexes() {
		Set<String> set = new HashSet<>();
		try {
			for (Contact c : contactManager.getContacts()) {
				set.add(toHexBytes(c.getAuthor().getId().getBytes()).toLowerCase(Locale.US));
			}
		} catch (Exception ignored) {
		}
		return set;
	}

	@Override
	public int getMaxRelayStreamsPerPeer() {
		return pulsePreferences.getBaseStationMaxStreamsPerPeer();
	}

	@Nullable
	@Override
	public TokenBucketRateLimiter getPeerRateLimiter(String peerId) {
		return communityServerManager.getPeerRateLimiter(peerId);
	}

	@Override
	public void recordRelayedBytes(long bytes) {
		communityServerManager.recordRelayedBytes(bytes);
	}

	@Override
	public void recordPeerRelayedBytes(String peerId, long bytes) {
		communityServerManager.recordPeerRelayedBytes(peerId, bytes);
	}

	@Override
	public void onPeerRelaySessionOpened(String peerId) {
		communityServerManager.onPeerRelaySessionOpened(peerId);
	}

	@Override
	public void onPeerRelaySessionClosed(String peerId, int remainingStreams) {
		communityServerManager.onPeerRelaySessionClosed(peerId, remainingStreams);
	}

	@Override
	public boolean isTunnelCompressionEnabled() {
		return pulsePreferences.isTunnelCompressionEnabled();
	}

	@Nullable
	@Override
	public TokenBucketRateLimiter getRateLimiter() {
		return communityServerManager.getRateLimiter();
	}

	@Nullable
	@Override
	public CommunityCacheStore getCacheStore() {
		return communityServerManager.isBaseStationEnabled()
				? communityServerManager.getCacheStore() : null;
	}

	@Override
	public PrivateNetworkFirewall getFirewall() {
		return communityServerManager.getFirewall();
	}

	@Override
	public void onDtnBundleReceived(String fromNodeId, byte[] bundle) {
		dtnManager.onBundleArrived(bundle);
	}

	@Override
	public void onVoiceSignalFrame(PulsePeerNode peer, int streamId, byte[] payload) {
		for (MeshFrameListener l : frameListeners) {
			l.onVoiceSignal(peer, streamId, payload);
		}
	}

	@Override
	public void onVoiceOpusFrame(PulsePeerNode peer, int streamId, byte[] payload) {
		for (MeshFrameListener l : frameListeners) {
			l.onVoiceOpus(peer, streamId, payload);
		}
	}

	@Override
	public void onVoiceOpusLiveFrame(PulsePeerNode peer, int streamId, byte[] payload) {
		for (MeshFrameListener l : frameListeners) {
			l.onVoiceOpusLive(peer, streamId, payload);
		}
	}

	@Override
	public void onMediaChunkFrame(PulsePeerNode peer, int streamId, byte[] payload) {
		for (MeshFrameListener l : frameListeners) {
			l.onMediaChunk(peer, streamId, payload);
		}
	}

	@Override
	public boolean canAcceptBrambleBridgeTunnel(String uuid) {
		return getBrambleBridgeRejectionReason(uuid) == null;
	}

	@Nullable
	@Override
	public String getBrambleBridgeRejectionReason(String uuid) {
		Plugin plugin = pluginManager.getPlugin(BluetoothConstants.ID);
		if (!(plugin instanceof BluetoothPlugin)) {
			return "Bramble bridge temporarily unavailable";
		}
		return ((BluetoothPlugin) plugin).getBridgeRejectionReason(uuid);
	}

	@Override
	public boolean onBrambleBridgeTunnel(PulsePeerNode peer, String uuid,
			PulsePeerNode.TunnelSocket socket) {
		Plugin plugin = pluginManager.getPlugin(BluetoothConstants.ID);
		if (!(plugin instanceof BluetoothPlugin)) return false;
		BluetoothPlugin btPlugin = (BluetoothPlugin) plugin;
		btPlugin.setMeshBridgeConnector(this::openBrambleBridgeConnection);
		socket.setSoTimeout(Math.max(BRIDGE_READ_TIMEOUT_MS, btPlugin.getMaxIdleTime() * 2));
		DuplexTransportConnection conn = new PulseBridgeTransportConnection(
				btPlugin, socket, activePulseBridgeSessions, btPlugin::onBridgeConnectionClosed);
		boolean accepted = btPlugin.acceptBridgeConnection(uuid, conn);
		if (accepted) {
			brambleUuidToPeerId.put(uuid, peer.getPeerId());
			brambleUuidNegativeCache.remove(peer.getPeerId() + ":" + uuid);
			Log.i(TAG, "Accepted Bramble-over-PulseMesh bridge via " + peer.getLinkType());
		} else {
			activePulseBridgeSessions.updateAndGet(v -> Math.max(0, v - 1));
		}
		return accepted;
	}

	@Override
	public boolean canAcceptDirectBrambleBridge(PulsePeerNode peer) {
		if (connectionManager == null || !peer.isConnected() || !peer.isIdentityVerified()) {
			return false;
		}
		Plugin plugin = pluginManager.getPlugin(BluetoothConstants.ID);
		return plugin != null && findContactByVerifiedAuthor(peer.getVerifiedAuthorHex()) != null;
	}

	@Override
	public boolean onDirectBrambleBridgeTunnel(PulsePeerNode peer,
			PulsePeerNode.TunnelSocket socket) {
		if (!canAcceptDirectBrambleBridge(peer) || connectionManager == null) {
			return false;
		}
		Plugin plugin = pluginManager.getPlugin(BluetoothConstants.ID);
		if (plugin == null) return false;
		socket.setSoTimeout(Math.max(BRIDGE_READ_TIMEOUT_MS, plugin.getMaxIdleTime() * 2));
		DuplexTransportConnection conn =
				new PulseBridgeTransportConnection(plugin, socket, activePulseBridgeSessions, null);
		Log.i(TAG, "Accepted direct AuthorId-authenticated Bramble bridge via " + peer.getLinkType());
		connectionManager.manageIncomingConnection(BluetoothConstants.ID, conn);
		return true;
	}

	private interface BridgeCloseCallback {
		void onClosed(DuplexTransportConnection conn);
	}

	private static final class PulseBridgeTransportConnection
			extends AbstractDuplexTransportConnection {
		private final Socket socket;
		private final AtomicInteger bridgeCounter;
		@Nullable
		private final BridgeCloseCallback closeCallback;
		private final AtomicBoolean closed = new AtomicBoolean(false);

		PulseBridgeTransportConnection(Plugin plugin, Socket socket,
				AtomicInteger bridgeCounter,
				@Nullable BridgeCloseCallback closeCallback) {
			super(plugin);
			this.socket = socket;
			this.bridgeCounter = bridgeCounter;
			this.closeCallback = closeCallback;
			bridgeCounter.incrementAndGet();
		}

		@Override
		protected InputStream getInputStream() throws IOException {
			return socket.getInputStream();
		}

		@Override
		protected OutputStream getOutputStream() throws IOException {
			return socket.getOutputStream();
		}

		@Override
		protected void closeConnection(boolean exception) throws IOException {
			try {
				socket.close();
			} finally {
				if (closed.compareAndSet(false, true)) {
					bridgeCounter.updateAndGet(v -> Math.max(0, v - 1));
					if (closeCallback != null) {
						closeCallback.onClosed(this);
					}
				}
			}
		}
	}

	@Override
	public void onWifiUpgradeRequested(PulsePeerNode peer, HelloPayload remoteInfo) {
		if (!wifiDirectTransport.isWifiHardwareEnabled()) return;
		if (peer.getLinkType().isWifi()) return;
		handshakeExecutor.execute(() -> {
			Socket turboSock = wifiDirectTransport.connectToPeerDirect(
					remoteInfo.wifiDirectHost,
					remoteInfo.wifiDirectPort,
					remoteInfo.wifiDirectToken);
			if (turboSock != null) {
				try {
					turboSock.setSoTimeout(10_000);
					InputStream in = turboSock.getInputStream();
					OutputStream out = turboSock.getOutputStream();
					byte[] localNonce = new byte[32];
					crypto.getSecureRandom().nextBytes(localNonce);
					KeyPair localEph = crypto.generateAgreementKeyPair();
					HelloPayload localHello = buildHelloWithAuth(
							localNonce, localEph.getPublic().getEncoded());
					HandshakeResult hs = performAuthenticatedHandshake(
							in, out, false, localHello, localNonce, localEph,
							getLocalAuthorOrNull(), crypto, contactManager);
					turboSock.setSoTimeout(0);
					if (peer.isIdentityVerified() && (!hs.identityVerified
							|| !peer.getVerifiedAuthorHex().equalsIgnoreCase(hs.verifiedAuthorHex))) {
						turboSock.close();
						return;
					}
					if (hs.identityVerified) {
						peer.setAuthenticatedIdentity(hs.verifiedAuthorHex, hs.linkVoiceSessionKey);
					}
					peer.upgradeTransport(PulsePeerNode.LinkType.WIFI_DIRECT,
							in, out, turboSock);
					router.notifyPeerUpdated();
				} catch (IOException e) {
					try {
						turboSock.close();
					} catch (IOException ignored) {
					}
				}
			}
		});
	}
}
