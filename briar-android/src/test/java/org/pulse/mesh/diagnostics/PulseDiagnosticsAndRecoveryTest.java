package org.pulse.mesh.diagnostics;

import org.junit.Test;
import org.pulse.mesh.net.PulsePeerNode;

import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for Pulse sanitized local diagnostics, async event persistence,
 * privacy masking of MACs/IPs/short IDs, and transport link-type classification.
 */
public class PulseDiagnosticsAndRecoveryTest {

	@Test
	public void testSanitizeStripsSensitiveAddressesIdsAndPaths() {
		String raw = "Peer AA:BB:CC:DD:EE:FF failed connecting from 192.168.49.1 "
				+ "or fe80::1ff:fe23:4567:890a author=0123456789abcdef0123456789abcdef "
				+ "nodeId=a1b2c3d4e5f6 from=deadbeef node=9f8e7d6c5b4a "
				+ "at /data/user/0/org.pulse.mesh/files/secret.db";
		String clean = PulseDiagnosticsStore.sanitize(raw);
		assertFalse(clean.contains("AA:BB:CC:DD:EE:FF"));
		assertFalse(clean.contains("192.168.49.1"));
		assertFalse(clean.contains("fe80::1ff:fe23:4567:890a"));
		assertFalse(clean.contains("0123456789abcdef0123456789abcdef"));
		assertFalse(clean.contains("a1b2c3d4e5f6"));
		assertFalse(clean.contains("deadbeef"));
		assertFalse(clean.contains("9f8e7d6c5b4a"));
		assertFalse(clean.contains("/data/user/0/org.pulse.mesh"));
		assertTrue(clean.contains("[MAC]"));
		assertTrue(clean.contains("[IP]"));
		assertTrue(clean.contains("[IP6]"));
		assertTrue(clean.contains("[ID]"));
		assertTrue(clean.contains("/data/app/[PKG]"));
	}

	@Test
	public void testAsyncEventsPersistenceAndSyncFlushOnCrash() throws Exception {
		File tmpDir = Files.createTempDirectory("pulse_diag_test").toFile();
		try {
			File eventsFile = new File(tmpDir, "events.log");
			File crashFile = new File(tmpDir, "crash.txt");
			PulseDiagnosticsStore.clearAllFiles(eventsFile, crashFile);

			// Recording an event must not synchronously block on disk write
			PulseDiagnosticsStore.recordEventToFile(
					eventsFile, "BT", "Connected 11:22:33:44:55:66 over RFCOMM");
			String buffered = PulseDiagnosticsStore.readRecentEventsFromFile(eventsFile);
			assertTrue(buffered.contains("[BT]"));
			assertTrue(buffered.contains("[MAC]"));
			assertFalse(buffered.contains("11:22:33:44:55:66"));

			// Flush synchronously (e.g., on crash) and verify persisted sanitized file
			PulseDiagnosticsStore.flushPendingEventsSync(eventsFile);
			PulseDiagnosticsStore.saveCrashReportTextToFile(
					crashFile, "NullPointerException peer=10.0.0.42 key=abcdef0123456789abcdef012345");

			String eventsText = PulseDiagnosticsStore.readTextFile(eventsFile, 16_384);
			String crashText = PulseDiagnosticsStore.readTextFile(crashFile, 16_384);

			assertTrue(eventsText.contains("[BT]"));
			assertTrue(eventsText.contains("[MAC]"));
			assertFalse(eventsText.contains("11:22:33:44:55:66"));

			assertTrue(crashText.contains("NullPointerException"));
			assertTrue(crashText.contains("[IP]"));
			assertTrue(crashText.contains("[ID]"));
			assertFalse(crashText.contains("10.0.0.42"));

			PulseDiagnosticsStore.clearAllFiles(eventsFile, crashFile);
			assertFalse(eventsFile.exists());
			assertFalse(crashFile.exists());
		} finally {
			File[] left = tmpDir.listFiles();
			if (left != null) {
				for (File f : left) {
					//noinspection ResultOfMethodCallIgnored
					f.delete();
				}
			}
			//noinspection ResultOfMethodCallIgnored
			tmpDir.delete();
		}
	}

	@Test
	public void testLinkTypeHelpersClassifyWifiLanAndBluetoothUniformly() {
		assertTrue(PulsePeerNode.LinkType.WIFI_DIRECT.isWifi());
		assertTrue(PulsePeerNode.LinkType.WIFI_LAN.isWifi());
		assertFalse(PulsePeerNode.LinkType.WIFI_LAN.isBluetooth());

		assertTrue(PulsePeerNode.LinkType.BLUETOOTH_CLASSIC.isBluetooth());
		assertTrue(PulsePeerNode.LinkType.BLUETOOTH_BLE.isBluetooth());
		assertFalse(PulsePeerNode.LinkType.BLUETOOTH_CLASSIC.isWifi());
	}
}
