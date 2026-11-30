package org.pulse.mesh.net;

import android.app.Activity;
import android.app.Application;
import android.bluetooth.BluetoothSocket;
import android.os.Bundle;
import android.util.Log;

import org.briarproject.bramble.api.event.Event;
import org.briarproject.bramble.api.event.EventBus;
import org.briarproject.bramble.api.event.EventListener;
import org.briarproject.bramble.api.identity.IdentityManager;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementAbortedEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementFailedEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementFinishedEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementListeningEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementStartedEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementStoppedListeningEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementWaitingEvent;
import org.briarproject.bramble.api.lifecycle.Service;
import org.briarproject.bramble.api.plugin.BluetoothConstants;
import org.briarproject.bramble.api.plugin.Plugin;
import org.briarproject.bramble.api.plugin.PluginManager;
import org.briarproject.bramble.api.plugin.duplex.AbstractDuplexTransportConnection;
import org.briarproject.bramble.api.plugin.duplex.DuplexTransportConnection;
import org.briarproject.bramble.api.plugin.event.ConnectionClosedEvent;
import org.briarproject.bramble.api.plugin.event.ConnectionOpenedEvent;
import org.briarproject.bramble.plugin.bluetooth.BluetoothPlugin;
import org.briarproject.briar.android.contact.add.nearby.AddNearbyContactActivity;
import org.briarproject.briar.android.contact.connect.ConnectViaBluetoothActivity;
import org.briarproject.briar.android.navdrawer.NavDrawerActivity;
import org.briarproject.briar.api.pulse.PulseCapabilityManager;
import org.briarproject.briar.api.pulse.PulsePeerCapabilities;
import org.pulse.mesh.community.CommunityCacheStore;
import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.community.PrivateNetworkFirewall;
import org.pulse.mesh.settings.PulsePreferences;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.UUID;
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

	public interface MeshFrameListener {
		default void onVoiceSignal(PulsePeerNode peer, int streamId, byte[] payload) {
		}
		default void onVoiceOpus(PulsePeerNode peer, int streamId, byte[] payload) {
		}
		default void onMediaChunk(PulsePeerNode peer, int streamId, byte[] payload) {
		}
	}

	private final String localNodeId;
	private final PulseMultipathRouter router;
	private final CommunityServerManager communityServerManager;
	private final PulseDtnManager dtnManager;
	private final PulseCapabilityManager capabilityManager;
	private final PulsePreferences pulsePreferences;
	private final PulseBatteryManager batteryManager;
	private final PluginManager pluginManager;
	private final IdentityManager identityManager;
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
	private final AtomicInteger activeBrambleBtSessions = new AtomicInteger(0);
	private final CopyOnWriteArrayList<MeshFrameListener> frameListeners = new CopyOnWriteArrayList<>();

	@Nullable
	private volatile ScheduledFuture<?> delayedUnpauseFuture;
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
			IdentityManager identityManager) {
		this.localNodeId = UUID.randomUUID().toString().substring(0, 12);
		this.router = router;
		this.communityServerManager = communityServerManager;
		this.dtnManager = dtnManager;
		this.capabilityManager = capabilityManager;
		this.pulsePreferences = pulsePreferences;
		this.batteryManager = batteryManager;
		this.pluginManager = pluginManager;
		this.identityManager = identityManager;
		this.bluetoothTransport = new PulseBluetoothTransport(app, localNodeId, this);
		this.wifiDirectTransport = new PulseWifiDirectTransport(
				app, localNodeId, this::onWifiDirectSocket);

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
	}

	public PulseBluetoothTransport getBluetoothTransport() {
		return bluetoothTransport;
	}

	public void addFrameListener(MeshFrameListener listener) {
		frameListeners.addIfAbsent(listener);
	}

	public void removeFrameListener(MeshFrameListener listener) {
		frameListeners.remove(listener);
	}

	public void setMeshUiActive(boolean active) {
		batteryManager.setMeshUiActive(active);
		if (active && started.get() && !bluetoothTransport.isPausedForBriar()) {
			bluetoothTransport.probeBondedPhonesNow();
		}
	}

	@Override
	public void startService() {
		if (!started.compareAndSet(false, true)) return;
		int initialFlags = currentNodeFlags();
		Log.i(TAG, "Starting PulseMeshCoordinator nodeId=" + localNodeId
				+ " initialFlags=0x" + Integer.toHexString(initialFlags));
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
		java.util.List<PulsePeerNode> peers = new java.util.ArrayList<>(router.getConnectedPeers());
		peers.sort((a, b) -> Boolean.compare(!a.getLinkType().isBluetooth(), !b.getLinkType().isBluetooth()));
		for (PulsePeerNode peer : peers) {
			if (!peer.isConnected()) continue;
			try {
				Socket sock = peer.openBlindTunnelSocket(
						PulsePeerNode.BRAMBLE_BRIDGE_HOST_PREFIX + uuid, 1, 5_000);
				Log.i(TAG, "Opened Bramble-over-PulseMesh bridge to peer=" + peer.getPeerId()
						+ " via " + peer.getLinkType());
				return new PulseBridgeTransportConnection(plugin, sock);
			} catch (IOException ignored) {
				// Remote peer UUID mismatch or busy; try next peer or fallback
			}
		}
		return null;
	}

	public void notifyBrambleBtPermissionsGranted() {
		Plugin plugin = pluginManager.getPlugin(BluetoothConstants.ID);
		if (plugin instanceof BluetoothPlugin) {
			((BluetoothPlugin) plugin).onBluetoothPermissionGranted();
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

	private HelloPayload buildHello() {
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
				getLocalAuthorHex()
		);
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
			try {
				if (bluetoothTransport.isPausedForBriar()) {
					bluetoothTransport.markDisconnected(remoteKey);
					socket.close();
					return;
				}
				registerBrambleBridge();
				if (linkType == PulsePeerNode.LinkType.BLUETOOTH_CLASSIC
						&& socket.getRemoteDevice() != null) {
					String remoteBtAddr = socket.getRemoteDevice().getAddress();
					Plugin btPlugin = pluginManager.getPlugin(BluetoothConstants.ID);
					if (btPlugin instanceof BluetoothPlugin && remoteBtAddr != null) {
						((BluetoothPlugin) btPlugin).registerKnownPeerAddress(remoteBtAddr);
					}
				}
				InputStream in = socket.getInputStream();
				OutputStream out = socket.getOutputStream();
				writeFrame(out, FRAME_HELLO, 0, buildHello().encode());
				Frame ack = readFrame(in);
				if (ack.type != FRAME_HELLO && ack.type != FRAME_HELLO_ACK) {
					throw new IOException("Expected HELLO frame, got " + ack.type);
				}
				HelloPayload remoteHello = HelloPayload.decode(ack.payload);
				if (localNodeId.equals(remoteHello.nodeId)) {
					bluetoothTransport.markDisconnected(remoteKey);
					socket.close();
					return;
				}
				PulsePeerNode existing = findPeerById(remoteHello.nodeId);
				if (existing != null && existing.isConnected()) {
					// Upgrade BLE L2CAP -> Classic EDR RFCOMM cleanly when Classic connects!
					if (existing.getLinkType() == PulsePeerNode.LinkType.BLUETOOTH_BLE
							&& linkType == PulsePeerNode.LinkType.BLUETOOTH_CLASSIC) {
						Log.i(TAG, "Upgrading peer " + remoteHello.nodeId + " BLE -> Classic EDR RFCOMM");
						existing.addDisconnectListener(p -> bluetoothTransport.markDisconnected(remoteKey));
						existing.upgradeTransport(linkType, in, out, socket);
						router.notifyPeerUpdated();
						return;
					}
					if ((incoming && localNodeId.compareTo(remoteHello.nodeId) < 0)
							|| (!incoming && localNodeId.compareTo(remoteHello.nodeId) > 0)) {
						Log.i(TAG, "Deduplicating simultaneous BT connection with " + remoteHello.nodeId);
						bluetoothTransport.markDisconnected(remoteKey);
						socket.close();
						return;
					}
				}

				Log.i(TAG, "Bluetooth Mesh Peer REGISTERED: id=" + remoteHello.nodeId
						+ " link=" + linkType
						+ " communityGateway=" + ((remoteHello.nodeFlags & NODE_TYPE_COMMUNITY_GATEWAY) != 0)
						+ " internetUplink=" + ((remoteHello.nodeFlags & FLAG_INTERNET_UPLINK) != 0));

				PulsePeerNode peer = new PulsePeerNode(
						remoteHello.nodeId,
						linkType,
						in, out, socket, remoteHello, this);
				router.registerPeer(peer);
				peer.addDisconnectListener(p -> bluetoothTransport.markDisconnected(remoteKey));
				peer.startReaderLoop();
				dtnManager.syncWithPeer(peer);

				// If connected via BLE L2CAP and peer sent a Classic BT MAC, upgrade to Classic EDR RFCOMM
				if (linkType == PulsePeerNode.LinkType.BLUETOOTH_BLE
						&& pulsePreferences.isPreferBluetoothClassicEdr()
						&& !remoteHello.classicBtAddress.isEmpty()) {
					bluetoothTransport.upgradePeerToClassicRfcomm(
							remoteHello.classicBtAddress, remoteHello.nodeId);
				}

				if ((remoteHello.nodeFlags & FLAG_WIFI_DIRECT_READY) != 0
						&& !remoteHello.wifiDirectHost.isEmpty()
						&& remoteHello.wifiDirectPort > 0) {
					onWifiUpgradeRequested(peer, remoteHello);
				}
			} catch (IOException e) {
				Log.w(TAG, "Bluetooth mesh handshake failed (" + remoteKey + "): " + e.getMessage());
				bluetoothTransport.markDisconnected(remoteKey);
				try {
					socket.close();
				} catch (IOException ignored) {
				}
			}
		});
	}

	private void onWifiDirectSocket(Socket socket, String authToken) {
		handshakeExecutor.execute(() -> {
			try {
				socket.setSoTimeout(10_000);
				InputStream in = socket.getInputStream();
				OutputStream out = socket.getOutputStream();
				writeFrame(out, FRAME_HELLO_ACK, 0, buildHello().encode());
				Frame helloFrame = readFrame(in);
				if (helloFrame.type != FRAME_HELLO && helloFrame.type != FRAME_HELLO_ACK) {
					throw new IOException("Invalid Wi-Fi Direct HELLO frame");
				}
				socket.setSoTimeout(0);
				HelloPayload remoteHello = HelloPayload.decode(helloFrame.payload);
				Log.i(TAG, "Wi-Fi Direct Turbo Mesh Peer REGISTERED: id=" + remoteHello.nodeId);
				PulsePeerNode existing = findPeerById(remoteHello.nodeId);
				if (existing != null) {
					existing.upgradeTransport(PulsePeerNode.LinkType.WIFI_DIRECT,
							in, out, socket);
					router.notifyPeerUpdated();
				} else {
					PulsePeerNode peer = new PulsePeerNode(
							remoteHello.nodeId,
							PulsePeerNode.LinkType.WIFI_DIRECT,
							in, out, socket, remoteHello, this);
					router.registerPeer(peer);
					peer.startReaderLoop();
					dtnManager.syncWithPeer(peer);
				}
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
			if (authorHex.equalsIgnoreCase(p.getRemoteHello().authorIdHex)) {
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
				bluetoothTransport.setPausedForBriarHandshake(false);
				wifiDirectTransport.setPausedForBriarHandshake(false);
			}
			return;
		}
		delayedUnpauseFuture = keepaliveScheduler.schedule(() -> {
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
			enterBriarHandshakeIsolation();
		} else if (e instanceof KeyAgreementFinishedEvent) {
			// DO NOT unpause here: ContactExchangeManager runs over Bluetooth RFCOMM right AFTER KeyAgreementFinishedEvent!
			Log.i(TAG, "KeyAgreementFinishedEvent: keeping Pulse BT isolated during ContactExchange");
		} else if (e instanceof KeyAgreementFailedEvent
				|| e instanceof KeyAgreementAbortedEvent
				|| e instanceof KeyAgreementStoppedListeningEvent) {
			if (!nearbyActivityActive.get()) {
				exitBriarHandshakeIsolationSoon(12_000L);
			}
		} else if (e instanceof ConnectionOpenedEvent) {
			ConnectionOpenedEvent coe = (ConnectionOpenedEvent) e;
			if (coe.getTransportId().equals(BluetoothConstants.ID)) {
				if (activeBrambleBtSessions.incrementAndGet() > 0) {
					bluetoothTransport.setYieldedForBrambleSync(true);
				}
			}
		} else if (e instanceof ConnectionClosedEvent) {
			ConnectionClosedEvent cce = (ConnectionClosedEvent) e;
			if (cce.getTransportId().equals(BluetoothConstants.ID)) {
				int rem = activeBrambleBtSessions.updateAndGet(v -> Math.max(0, v - 1));
				if (rem == 0) {
					bluetoothTransport.setYieldedForBrambleSync(false);
				}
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
			nearbyActivityActive.set(true);
			enterBriarHandshakeIsolation();
		} else if (activity instanceof NavDrawerActivity) {
			nearbyActivityActive.set(false);
			exitBriarHandshakeIsolationSoon(0L);
			if (started.get()) {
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
			if (activity.isFinishing()) {
				nearbyActivityActive.set(false);
				exitBriarHandshakeIsolationSoon(5_000L);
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
	public void recordRelayedBytes(long bytes) {
		communityServerManager.recordRelayedBytes(bytes);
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
	public void onMediaChunkFrame(PulsePeerNode peer, int streamId, byte[] payload) {
		for (MeshFrameListener l : frameListeners) {
			l.onMediaChunk(peer, streamId, payload);
		}
	}

	@Override
	public boolean onBrambleBridgeTunnel(PulsePeerNode peer, String uuid,
			PulsePeerNode.TunnelSocket socket) {
		Plugin plugin = pluginManager.getPlugin(BluetoothConstants.ID);
		if (!(plugin instanceof BluetoothPlugin)) return false;
		BluetoothPlugin btPlugin = (BluetoothPlugin) plugin;
		btPlugin.setMeshBridgeConnector(this::openBrambleBridgeConnection);
		DuplexTransportConnection conn = new PulseBridgeTransportConnection(btPlugin, socket);
		boolean accepted = btPlugin.acceptBridgeConnection(uuid, conn);
		if (accepted) {
			Log.i(TAG, "Accepted Bramble-over-PulseMesh bridge from peer=" + peer.getPeerId()
					+ " via " + peer.getLinkType());
		}
		return accepted;
	}

	private static final class PulseBridgeTransportConnection
			extends AbstractDuplexTransportConnection {
		private final Socket socket;

		PulseBridgeTransportConnection(Plugin plugin, Socket socket) {
			super(plugin);
			this.socket = socket;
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
			socket.close();
		}
	}

	@Override
	public void onWifiUpgradeRequested(PulsePeerNode peer, HelloPayload remoteInfo) {
		if (!wifiDirectTransport.isWifiHardwareEnabled()) return;
		if (peer.getLinkType() == PulsePeerNode.LinkType.WIFI_DIRECT) return;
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
					writeFrame(out, FRAME_HELLO, 0, buildHello().encode());
					readFrame(in); // consume HELLO_ACK
					turboSock.setSoTimeout(0);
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
