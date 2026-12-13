package org.pulse.mesh.net;

import android.app.Application;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.net.NetworkCapabilities;

import org.junit.Test;
import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.settings.PulsePreferences;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class PulseBluetoothCoexistenceTest {

	@Test
	public void testBeaconEncodingLayout() {
		int flags = PulseTunnelProtocol.FLAG_PULSE_NODE | PulseTunnelProtocol.NODE_TYPE_COMMUNITY_GATEWAY;
		int psm = 0x0081;
		int hash = 0x12345678;
		byte[] svc = PulseBluetoothTransport.encodeBeaconServiceData(flags, psm, hash);
		assertEquals(8, svc.length);
		assertEquals(0x51, svc[0] & 0xFF);
		assertEquals(flags & 0xFF, svc[1] & 0xFF);
		assertEquals(psm, ((svc[2] & 0xFF) << 8) | (svc[3] & 0xFF));
		int decodedHash = ((svc[4] & 0xFF) << 24)
				| ((svc[5] & 0xFF) << 16)
				| ((svc[6] & 0xFF) << 8)
				| (svc[7] & 0xFF);
		assertEquals(hash, decodedHash);
	}

	@Test
	public void testAdaptiveBatteryTierSelection() {
		// Unplugged & background -> LOW_POWER_BACKGROUND (SCAN_MODE_LOW_POWER)
		assertEquals(PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND,
				PulseBatteryManager.computePowerTier(
						PulsePreferences.PROFILE_AUTO, true, false, false,
						false, false, false, false, false));

		// Unplugged, screen on, browsing -> BALANCED
		assertEquals(PulseBatteryManager.PowerTier.BALANCED,
				PulseBatteryManager.computePowerTier(
						PulsePreferences.PROFILE_AUTO, true, false, false,
						true, true, false, false, false));

		// Plugged-in Base Station -> ACTIVE_HIGH
		assertEquals(PulseBatteryManager.PowerTier.ACTIVE_HIGH,
				PulseBatteryManager.computePowerTier(
						PulsePreferences.PROFILE_AUTO, true, true, false,
						false, false, false, true, true));

		// Eco profile in background -> LOW_POWER_BACKGROUND
		assertEquals(PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND,
				PulseBatteryManager.computePowerTier(
						PulsePreferences.PROFILE_ECO, true, true, false,
						true, false, false, false, false));
	}

	@Test
	public void testBluetoothLinkTypeClassification() {
		assertTrue(PulsePeerNode.LinkType.BLUETOOTH_CLASSIC.isBluetooth());
		assertTrue(PulsePeerNode.LinkType.BLUETOOTH_BLE.isBluetooth());
		assertTrue(PulsePeerNode.LinkType.BLUETOOTH.isBluetooth());
		assertFalse(PulsePeerNode.LinkType.WIFI_DIRECT.isBluetooth());
	}

	@Test
	public void testMultiPeerBluetoothMeshAllowedUpToMaxPeers() {
		assertEquals(4, PulseBluetoothTransport.MAX_BT_MESH_PEERS);

		Application app = mock(Application.class);
		AtomicInteger connectedCount = new AtomicInteger(1); // 1 peer already connected
		Set<Integer> connectedHashes = new HashSet<>();
		int peer1Hash = PulseBluetoothTransport.computeNodeHash("peer-1");
		int peer2Hash = PulseBluetoothTransport.computeNodeHash("peer-2");
		int peer3Hash = PulseBluetoothTransport.computeNodeHash("peer-3");
		int peer4Hash = PulseBluetoothTransport.computeNodeHash("peer-4");
		int peer5Hash = PulseBluetoothTransport.computeNodeHash("peer-5");
		connectedHashes.add(peer1Hash);

		PulseBluetoothTransport.SocketHandler handler = new PulseBluetoothTransport.SocketHandler() {
			@Override
			public void onBluetoothStreamConnected(String remoteKey, BluetoothSocket socket,
					PulsePeerNode.LinkType linkType, boolean incoming) {
			}

			@Override
			public boolean isNodeHashConnected(int nodeHash) {
				return connectedHashes.contains(nodeHash);
			}

			@Override
			public boolean hasClassicConnectionForNode(int nodeHash) {
				return false;
			}

			@Override
			public int getConnectedMeshPeerCount() {
				return connectedCount.get();
			}
		};

		PulseBluetoothTransport transport =
				new PulseBluetoothTransport(app, "local-node", handler);

		// Duplicate connected nodeHash must still be rejected
		assertFalse(transport.canInitiatePeerConnection(false, peer1Hash, "rfcomm:00:00:00:00:00:01"));

		// With 1 peer connected, 2nd and 3rd peers must be allowed to connect
		BluetoothDevice dev2 = mock(BluetoothDevice.class);
		assertTrue(transport.canInitiatePeerConnection(false, peer2Hash, "rfcomm:00:00:00:00:00:02"));
		assertTrue(transport.scheduleRfcommConnect(dev2, "rfcomm:00:00:00:00:00:02", false, peer2Hash));
		// Duplicate active key must be blocked while in progress
		assertFalse(transport.scheduleRfcommConnect(dev2, "rfcomm:00:00:00:00:00:02", false, peer2Hash));

		connectedCount.set(2);
		connectedHashes.add(peer2Hash);
		BluetoothDevice dev3 = mock(BluetoothDevice.class);
		assertTrue(transport.scheduleRfcommConnect(dev3, "rfcomm:00:00:00:00:00:03", false, peer3Hash));

		connectedCount.set(3);
		connectedHashes.add(peer3Hash);
		BluetoothDevice dev4 = mock(BluetoothDevice.class);
		assertTrue(transport.scheduleRfcommConnect(dev4, "rfcomm:00:00:00:00:00:04", false, peer4Hash));

		// At MAX_BT_MESH_PEERS (4), a 5th non-upgrade peer must be blocked
		connectedCount.set(4);
		connectedHashes.add(peer4Hash);
		BluetoothDevice dev5 = mock(BluetoothDevice.class);
		assertFalse(transport.canInitiatePeerConnection(false, peer5Hash, "rfcomm:00:00:00:00:00:05"));
		assertFalse(transport.scheduleRfcommConnect(dev5, "rfcomm:00:00:00:00:00:05", false, peer5Hash));

		// Upgrades to existing peer still allowed
		assertTrue(transport.canInitiatePeerConnection(true, peer1Hash, "rfcomm:00:00:00:00:00:99"));
	}

	@Test
	public void testSystemInternetUplinkRequiresValidatedCapability() {
		assertFalse(CommunityServerManager.hasValidatedInternetCapabilities(null));

		NetworkCapabilities unvalidatedWifi = mock(NetworkCapabilities.class);
		when(unvalidatedWifi.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
				.thenReturn(true);
		when(unvalidatedWifi.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
				.thenReturn(false);
		when(unvalidatedWifi.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
				.thenReturn(true);
		assertFalse(CommunityServerManager.hasValidatedInternetCapabilities(unvalidatedWifi));

		NetworkCapabilities validatedWifi = mock(NetworkCapabilities.class);
		when(validatedWifi.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
				.thenReturn(true);
		when(validatedWifi.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
				.thenReturn(true);
		when(validatedWifi.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
				.thenReturn(true);
		assertTrue(CommunityServerManager.hasValidatedInternetCapabilities(validatedWifi));
	}
}
