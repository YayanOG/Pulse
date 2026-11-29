package org.pulse.mesh.net;

import android.app.Application;
import android.bluetooth.BluetoothSocket;

import org.briarproject.bramble.api.lifecycle.Service;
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
import java.util.concurrent.atomic.AtomicBoolean;

import javax.annotation.Nullable;

import static org.pulse.mesh.net.PulseTunnelProtocol.*;

/**
 * Orchestrates Pulse mesh transports (Bluetooth RFCOMM + Wi-Fi Direct Turbo),
 * capability handshake sync, Community Server policy enforcement, and DTN bundle exchange.
 * Registered as a Bramble {@link Service} so it starts and stops cleanly with BriarService.
 */
public class PulseMeshCoordinator implements Service, PulsePeerNode.RelayPolicy {

	private final String localNodeId;
	private final PulseMultipathRouter router;
	private final CommunityServerManager communityServerManager;
	private final PulseDtnManager dtnManager;
	private final PulseCapabilityManager capabilityManager;
	private final PulseBluetoothTransport bluetoothTransport;
	private final PulseWifiDirectTransport wifiDirectTransport;
	private final ExecutorService handshakeExecutor = Executors.newCachedThreadPool();
	private final AtomicBoolean started = new AtomicBoolean(false);

	public PulseMeshCoordinator(Application app,
			PulseMultipathRouter router,
			CommunityServerManager communityServerManager,
			PulseDtnManager dtnManager,
			PulseCapabilityManager capabilityManager) {
		this.localNodeId = UUID.randomUUID().toString().substring(0, 12);
		this.router = router;
		this.communityServerManager = communityServerManager;
		this.dtnManager = dtnManager;
		this.capabilityManager = capabilityManager;
		this.bluetoothTransport = new PulseBluetoothTransport(app, this::onBluetoothSocket);
		this.wifiDirectTransport = new PulseWifiDirectTransport(app, this::onWifiDirectSocket);
		this.communityServerManager.addListener(stats -> syncCapabilitiesToCore());
	}

	@Override
	public void startService() {
		if (!started.compareAndSet(false, true)) return;
		syncCapabilitiesToCore();
		wifiDirectTransport.start();
		bluetoothTransport.start();
	}

	@Override
	public void stopService() {
		if (!started.compareAndSet(true, false)) return;
		bluetoothTransport.stop();
		wifiDirectTransport.stop();
		router.shutdown();
		handshakeExecutor.shutdownNow();
	}

	private void syncCapabilitiesToCore() {
		int flags = communityServerManager.buildNodeFlags(
				wifiDirectTransport.isWifiHardwareEnabled());
		CommunityServerManager.CommunityStats s = communityServerManager.getStats();
		capabilityManager.updateLocalCapabilities(new PulsePeerCapabilities(
				flags,
				PulseBluetoothTransport.PULSE_WAN_RFCOMM_UUID.toString(),
				s.maxSpeedMbps * 1000,
				s.cacheMaxGb * 1024,
				System.currentTimeMillis()
		));
		// Also broadcast updated HELLO to any live peers
		byte[] hello = buildHello().encode();
		for (PulsePeerNode peer : router.getConnectedPeers()) {
			peer.sendFrameSafe(FRAME_HELLO, 0, hello);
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

	private void onBluetoothSocket(String address, BluetoothSocket socket, boolean incoming) {
		handshakeExecutor.execute(() -> {
			try {
				InputStream in = socket.getInputStream();
				OutputStream out = socket.getOutputStream();
				writeFrame(out, FRAME_HELLO, 0, buildHello().encode());
				Frame ack = readFrame(in);
				if (ack.type != FRAME_HELLO && ack.type != FRAME_HELLO_ACK) {
					throw new IOException("Expected HELLO frame");
				}
				HelloPayload remoteHello = HelloPayload.decode(ack.payload);
				PulsePeerNode peer = new PulsePeerNode(
						remoteHello.nodeId,
						PulsePeerNode.LinkType.BLUETOOTH,
						in, out, socket, remoteHello, this);
				router.registerPeer(peer);
				peer.startReaderLoop();
				dtnManager.syncWithPeer(peer);

				// Attempt automatic Wi-Fi Direct Turbo upgrade if both devices have Wi-Fi enabled
				if ((remoteHello.nodeFlags & FLAG_WIFI_DIRECT_READY) != 0
						&& !remoteHello.wifiDirectHost.isEmpty()
						&& remoteHello.wifiDirectPort > 0) {
					onWifiUpgradeRequested(peer, remoteHello);
				}
			} catch (IOException e) {
				bluetoothTransport.markDisconnected(address);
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
				InputStream in = socket.getInputStream();
				OutputStream out = socket.getOutputStream();
				writeFrame(out, FRAME_HELLO_ACK, 0, buildHello().encode());
				Frame helloFrame = readFrame(in);
				HelloPayload remoteHello = HelloPayload.decode(helloFrame.payload);
				PulsePeerNode existing = findPeerById(remoteHello.nodeId);
				if (existing != null) {
					existing.upgradeTransport(PulsePeerNode.LinkType.WIFI_DIRECT,
							in, out, socket);
				} else {
					PulsePeerNode peer = new PulsePeerNode(
							remoteHello.nodeId,
							PulsePeerNode.LinkType.WIFI_DIRECT,
							in, out, socket, remoteHello, this);
					router.registerPeer(peer);
					peer.startReaderLoop();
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
					InputStream in = turboSock.getInputStream();
					OutputStream out = turboSock.getOutputStream();
					readFrame(in); // consume HELLO_ACK
					writeFrame(out, FRAME_HELLO, 0, buildHello().encode());
					peer.upgradeTransport(PulsePeerNode.LinkType.WIFI_DIRECT,
							in, out, turboSock);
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
