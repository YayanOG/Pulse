package org.pulse.mesh.net;

import org.junit.Test;
import org.pulse.mesh.settings.PulsePreferences;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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
}
