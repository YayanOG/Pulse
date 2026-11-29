package org.pulse.mesh.net;

import android.app.Activity;
import android.app.Application;
import android.bluetooth.BluetoothSocket;
import android.os.Bundle;
import android.util.Log;

import org.briarproject.bramble.api.event.Event;
import org.briarproject.bramble.api.event.EventBus;
import org.briarproject.bramble.api.event.EventListener;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementAbortedEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementFailedEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementFinishedEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementListeningEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementStartedEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementStoppedListeningEvent;
import org.briarproject.bramble.api.keyagreement.event.KeyAgreementWaitingEvent;
import org.briarproject.bramble.api.lifecycle.Service;
import org.briarproject.briar.android.contact.add.nearby.AddNearbyContactActivity;
import org.briarproject.briar.android.contact.connect.ConnectViaBluetoothActivity;
import org.briarproject.briar.android.navdrawer.NavDrawerActivity;
import org.briarproject.briar.api.pulse.PulseCapabilityManager;
import org.briarproject.briar.api.pulse.PulsePeerCapabilities;
import org.pulse.mesh.community.CommunityCacheStore;
import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.community.PrivateNetworkFirewall;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.annotation.Nullable;

import static org.pulse.mesh.net.PulseTunnelProtocol.*;

/**
 * Orchestrates Pulse mesh transports (BLE L2CAP CoC + Classic RFCOMM + Wi-Fi Direct Turbo),
 * Briar KeyAgreement coexistence, capability handshake sync, Community Server policy enforcement,
 * and DTN bundle exchange. Runs inside {@code BriarService} foreground service (connectedDevice).
 */
public class PulseMeshCoordinator implements Service, PulsePeerNode.RelayPolicy,
		EventListener, Application.ActivityLifecycleCallbacks,
		PulseBluetoothTransport.SocketHandler {

	private static final String TAG = "PulseMesh";

	private final String localNodeId;
	private final PulseMultipathRouter router;
	private final CommunityServerManager communityServerManager;
	private final PulseDtnManager dtnManager;
	private final PulseCapabilityManager capabilityManager;
	private final PulseBluetoothTransport bluetoothTransport;
	private final PulseWifiDirectTransport wifiDirectTransport;
	private final ExecutorService handshakeExecutor = Executors.newCachedThreadPool();
	private final ScheduledExecutorService keepaliveScheduler =
			Executors.newSingleThreadScheduledExecutor();
	private final AtomicBoolean started = new AtomicBoolean(false);
	private volatile boolean lastBroadcastBaseStation = false;
	private volatile boolean lastBroadcastShareNet = false;

	public PulseMeshCoordinator(Application app,
			EventBus eventBus,
			PulseMultipathRouter router,
			CommunityServerManager communityServerManager,
			PulseDtnManager dtnManager,
			PulseCapabilityManager capabilityManager) {
		this.localNodeId = UUID.randomUUID().toString().substring(0, 12);
		this.router = router;
		this.communityServerManager = communityServerManager;
		this.dtnManager = dtnManager;
		this.capabilityManager = capabilityManager;
		this.bluetoothTransport = new PulseBluetoothTransport(app, localNodeId, this);
		this.wifiDirectTransport = new PulseWifiDirectTransport(
				app, localNodeId, this::onWifiDirectSocket);

		eventBus.addListener(this);
		app.registerActivityLifecycleCallbacks(this);

		this.lastBroadcastBaseStation = communityServerManager.isBaseStationEnabled();
		this.lastBroadcastShareNet = communityServerManager.isShareInternetEnabled();

		this.communityServerManager.addListener(stats -> {
			boolean roleChanged = (stats.baseStationEnabled != lastBroadcastBaseStation)
					|| (stats.shareInternetEnabled != lastBroadcastShareNet);
			if (roleChanged) {
				lastBroadcastBaseStation = stats.baseStationEnabled;
				lastBroadcastShareNet = stats.shareInternetEnabled;
				syncCapabilitiesAndTransports();
			}
		});
	}

	@Override
	public void startService() {
		if (!started.compareAndSet(false, true)) return;
		int initialFlags = currentNodeFlags();
		Log.i(TAG, "Starting PulseMeshCoordinator nodeId=" + localNodeId
				+ " initialFlags=0x" + Integer.toHexString(initialFlags));
		syncCapabilitiesToCore(initialFlags);
		wifiDirectTransport.start(initialFlags);
		bluetoothTransport.start(initialFlags);
		keepaliveScheduler.scheduleWithFixedDelay(this::sendKeepalivePings, 15, 15, TimeUnit.SECONDS);
	}

	@Override
	public void stopService() {
		if (!started.compareAndSet(true, false)) return;
		Log.i(TAG, "Stopping PulseMeshCoordinator");
		keepaliveScheduler.shutdownNow();
		bluetoothTransport.stop();
		wifiDirectTransport.stop();
		router.shutdown();
		handshakeExecutor.shutdownNow();
	}

	public void refreshTransports() {
		if (!started.get()) return;
		syncCapabilitiesAndTransports();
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

	private void sendKeepalivePings() {
		if (!started.get()) return;
		for (PulsePeerNode peer : router.getConnectedPeers()) {
			peer.sendPing();
		}
	}

	private HelloPayload buildHello() {
		boolean wifiReady = wifiDirectTransport.isWifiHardwareEnabled()
				&& wifiDirectTransport.getListeningPort() > 0;
		CommunityServerManager.CommunityStats s = communityServerManager.getStats();
		String host = wifiDirectTransport.getGroupOwnerAddress() != null
				? wifiDirectTransport.getGroupOwnerAddress() : "";
		return new HelloPayload(
				localNodeId,
				communityServerManager.buildNodeFlags(wifiReady),
				s.maxSpeedMbps,
				s.cacheMaxGb * 1024,
				s.currentBatteryPct,
				host,
				wifiDirectTransport.getListeningPort(),
				wifiDirectTransport.getLocalAuthToken()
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
	public void onBluetoothStreamConnected(String remoteKey, BluetoothSocket socket,
			boolean incoming) {
		handshakeExecutor.execute(() -> {
			try {
				InputStream in = socket.getInputStream();
				OutputStream out = socket.getOutputStream();
				writeFrame(out, FRAME_HELLO, 0, buildHello().encode());
				Frame ack = readFrame(in);
				if (ack.type != FRAME_HELLO && ack.type != FRAME_HELLO_ACK) {
					throw new IOException("Expected HELLO frame, got " + ack.type);
				}
				HelloPayload remoteHello = HelloPayload.decode(ack.payload);
				if (localNodeId.equals(remoteHello.nodeId)) {
					socket.close();
					return;
				}
				// Deduplicate simultaneous bidirectional connection cleanly
				PulsePeerNode existing = findPeerById(remoteHello.nodeId);
				if (existing != null && existing.isConnected()) {
					if ((incoming && localNodeId.compareTo(remoteHello.nodeId) < 0)
							|| (!incoming && localNodeId.compareTo(remoteHello.nodeId) > 0)) {
						Log.i(TAG, "Deduplicating simultaneous BT connection with " + remoteHello.nodeId);
						bluetoothTransport.markDisconnected(remoteKey);
						socket.close();
						return;
					}
				}

				Log.i(TAG, "Bluetooth Mesh Peer REGISTERED: id=" + remoteHello.nodeId
						+ " communityGateway=" + ((remoteHello.nodeFlags & NODE_TYPE_COMMUNITY_GATEWAY) != 0)
						+ " internetUplink=" + ((remoteHello.nodeFlags & FLAG_INTERNET_UPLINK) != 0)
						+ " maxMbps=" + remoteHello.maxSharedMbps);

				PulsePeerNode peer = new PulsePeerNode(
						remoteHello.nodeId,
						PulsePeerNode.LinkType.BLUETOOTH,
						in, out, socket, remoteHello, this);
				router.registerPeer(peer);
				peer.startReaderLoop();
				dtnManager.syncWithPeer(peer);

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

	@Override
	public void eventOccurred(Event e) {
		if (e instanceof KeyAgreementListeningEvent
				|| e instanceof KeyAgreementWaitingEvent
				|| e instanceof KeyAgreementStartedEvent) {
			bluetoothTransport.setPausedForBriarHandshake(true);
		} else if (e instanceof KeyAgreementFinishedEvent
				|| e instanceof KeyAgreementFailedEvent
				|| e instanceof KeyAgreementAbortedEvent
				|| e instanceof KeyAgreementStoppedListeningEvent) {
			bluetoothTransport.setPausedForBriarHandshake(false);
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
			bluetoothTransport.setPausedForBriarHandshake(true);
		} else if (activity instanceof NavDrawerActivity) {
			bluetoothTransport.setPausedForBriarHandshake(false);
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
				bluetoothTransport.setPausedForBriarHandshake(false);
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
