package org.pulse.mesh.net;

import android.annotation.SuppressLint;
import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;
import android.util.Log;

import org.briarproject.bramble.util.AndroidUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

import javax.annotation.Nullable;

import androidx.core.content.ContextCompat;

/**
 * Unpaired & Bonded Bluetooth Mesh Transport for Pulse:
 * 1. Dedicated Pulse UUIDs (never touches Briar's classic Bramble Bluetooth UUIDs).
 * 2. Zero-pairing BLE Discovery + BLE L2CAP Connection-Oriented Channels (CoC, API 29+):
 *    Advertises an 8-byte Service Data beacon containing [magic=0x51, nodeFlags, l2capPsm, nodeHash]
 *    so nearby Android phones discover Mobile vs Community Server / Internet Sharing nodes and
 *    connect directly over BLE 2M PHY without manual Bluetooth pairing or system popups.
 * 3. Classic Bluetooth RFCOMM listener & polite sequential bonded-phone probe (strictly skipping
 *    headphones/speakers/wearables and pausing completely during Briar KeyAgreement / QR linking).
 */
@SuppressLint("MissingPermission")
public class PulseBluetoothTransport {

	private static final String TAG = "PulseBT";
	private static final byte BEACON_MAGIC_V101 = 0x51;

	public static final UUID PULSE_WAN_RFCOMM_UUID =
			UUID.fromString("d8a4ea10-7c21-4f9b-9b1e-50554c534501");
	public static final ParcelUuid PULSE_BLE_SERVICE_UUID =
			ParcelUuid.fromString("00005055-0000-1000-8000-00805F9B34FB");

	public interface SocketHandler {
		void onBluetoothStreamConnected(String remoteKey, BluetoothSocket socket, boolean incoming);
		boolean isNodeHashConnected(int nodeHash);
	}

	private final Application app;
	private final int localNodeHash;
	private final SocketHandler handler;
	private final AtomicBoolean running = new AtomicBoolean(false);
	private final AtomicBoolean pausedForBriar = new AtomicBoolean(false);
	private final AtomicInteger advertisedNodeFlags = new AtomicInteger(PulseTunnelProtocol.FLAG_PULSE_NODE);
	private final AtomicInteger l2capPsm = new AtomicInteger(0);

	private final Set<String> activeConnections = Collections.newSetFromMap(new ConcurrentHashMap<>());
	private final Map<String, Long> nextAllowedAttemptMs = new ConcurrentHashMap<>();
	private final Map<String, Integer> consecutiveFailures = new ConcurrentHashMap<>();

	private final ExecutorService serverExecutor = Executors.newCachedThreadPool();
	// Single-threaded outgoing connector prevents flooding Android's global ACL/SDP FIFO queue!
	private final ExecutorService connectExecutor = Executors.newSingleThreadExecutor();
	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

	@Nullable
	private volatile BluetoothServerSocket rfcommServerSocket;
	@Nullable
	private volatile BluetoothServerSocket l2capServerSocket;
	@Nullable
	private volatile AdvertiseCallback advertiseCallback;
	@Nullable
	private volatile ScanCallback scanCallback;
	@Nullable
	private volatile BroadcastReceiver btStateReceiver;
	private volatile long lastLegacyClassicScanMs = 0L;

	public PulseBluetoothTransport(Application app, String localNodeId, SocketHandler handler) {
		this.app = app;
		this.localNodeHash = computeNodeHash(localNodeId);
		this.handler = handler;
	}

	public static int computeNodeHash(String nodeId) {
		CRC32 crc = new CRC32();
		byte[] b = nodeId.getBytes(StandardCharsets.UTF_8);
		crc.update(b, 0, b.length);
		int v = (int) crc.getValue();
		return v == 0 ? 1 : v;
	}

	public void start(int initialFlags) {
		advertisedNodeFlags.set(initialFlags);
		if (!running.compareAndSet(false, true)) {
			ensureActive(initialFlags);
			return;
		}
		registerBtReceiver();
		serverExecutor.execute(this::rfcommAcceptLoop);
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
			serverExecutor.execute(this::l2capAcceptLoop);
		}
		scheduler.scheduleWithFixedDelay(this::probeBondedPhonesPolitely, 8, 45, TimeUnit.SECONDS);
		// Slight delay so L2CAP server grabs its dynamic PSM before first BLE advertisement
		scheduler.schedule(() -> {
			refreshBleAdvertising();
			startBleScannerIfNeeded();
		}, 600, TimeUnit.MILLISECONDS);
	}

	public void ensureActive(int updatedFlags) {
		int prev = advertisedNodeFlags.getAndSet(updatedFlags);
		if (!running.get() || pausedForBriar.get()) return;
		if (prev != updatedFlags || advertiseCallback == null) {
			refreshBleAdvertising();
		}
		if (scanCallback == null) {
			startBleScannerIfNeeded();
		}
	}

	public void setPausedForBriarHandshake(boolean paused) {
		boolean changed = pausedForBriar.getAndSet(paused) != paused;
		if (!changed) return;
		Log.i(TAG, "Briar Bluetooth handshake coexistence mode: paused=" + paused);
		if (paused) {
			stopBleDiscoveryInternal();
			BluetoothAdapter adapter = getAdapter();
			if (adapter != null && hasScanPermission()) {
				try {
					if (adapter.isDiscovering()) adapter.cancelDiscovery();
				} catch (Exception ignored) {
				}
			}
		} else if (running.get()) {
			scheduler.schedule(() -> {
				if (running.get() && !pausedForBriar.get()) {
					refreshBleAdvertising();
					startBleScannerIfNeeded();
				}
			}, 1500, TimeUnit.MILLISECONDS);
		}
	}

	public void stop() {
		if (!running.compareAndSet(true, false)) return;
		unregisterBtReceiver();
		stopBleDiscoveryInternal();
		closeQuietly(rfcommServerSocket);
		closeQuietly(l2capServerSocket);
		activeConnections.clear();
		scheduler.shutdownNow();
		connectExecutor.shutdownNow();
		serverExecutor.shutdownNow();
	}

	public void markDisconnected(String remoteKey) {
		if (remoteKey != null) activeConnections.remove(remoteKey);
	}

	@Nullable
	private BluetoothAdapter getAdapter() {
		BluetoothManager bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
		return bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
	}

	private boolean hasConnectPermission() {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
			return ContextCompat.checkSelfPermission(app, "android.permission.BLUETOOTH_CONNECT")
					== PackageManager.PERMISSION_GRANTED;
		}
		return true;
	}

	private boolean hasScanPermission() {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
			return ContextCompat.checkSelfPermission(app, "android.permission.BLUETOOTH_SCAN")
					== PackageManager.PERMISSION_GRANTED;
		}
		return ContextCompat.checkSelfPermission(app, "android.permission.ACCESS_FINE_LOCATION")
				== PackageManager.PERMISSION_GRANTED;
	}

	private boolean hasAdvertisePermission() {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
			return ContextCompat.checkSelfPermission(app, "android.permission.BLUETOOTH_ADVERTISE")
					== PackageManager.PERMISSION_GRANTED;
		}
		return true;
	}

	private void registerBtReceiver() {
		try {
			btStateReceiver = new BroadcastReceiver() {
				@Override
				public void onReceive(Context context, Intent intent) {
					if (!running.get()) return;
					String action = intent.getAction();
					if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
						int st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
						if (st == BluetoothAdapter.STATE_ON && !pausedForBriar.get()) {
							Log.i(TAG, "Bluetooth adapter turned ON — restarting BLE mesh discovery");
							scheduler.schedule(() -> {
								refreshBleAdvertising();
								startBleScannerIfNeeded();
							}, 800, TimeUnit.MILLISECONDS);
						} else if (st == BluetoothAdapter.STATE_OFF) {
							advertiseCallback = null;
							scanCallback = null;
						}
					} else if (BluetoothDevice.ACTION_FOUND.equals(action)) {
						if (pausedForBriar.get()) return;
						BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
						if (dev != null && isPhoneOrComputerDevice(dev)
								&& dev.getType() != BluetoothDevice.DEVICE_TYPE_LE) {
							String addr = dev.getAddress();
							Log.i(TAG, "Classic BT inquiry found phone candidate: " + addr);
							scheduleRfcommConnect(dev, "classic:" + addr);
						}
					}
				}
			};
			IntentFilter f = new IntentFilter();
			f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
			f.addAction(BluetoothDevice.ACTION_FOUND);
			AndroidUtils.registerReceiver(app, btStateReceiver, f, true);
		} catch (Exception ignored) {
		}
	}

	private void unregisterBtReceiver() {
		if (btStateReceiver != null) {
			try {
				app.unregisterReceiver(btStateReceiver);
			} catch (Exception ignored) {
			}
			btStateReceiver = null;
		}
	}

	private void l2capAcceptLoop() {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
		while (running.get()) {
			try {
				BluetoothAdapter adapter = getAdapter();
				if (adapter == null || !adapter.isEnabled() || !hasConnectPermission()) {
					sleepQuietly(3000);
					continue;
				}
				l2capServerSocket = adapter.listenUsingInsecureL2capChannel();
				int psm = l2capServerSocket.getPsm();
				l2capPsm.set(psm);
				Log.i(TAG, "Pulse BLE L2CAP CoC server listening on dynamic PSM=" + psm);
				if (!pausedForBriar.get()) {
					refreshBleAdvertising();
				}
				while (running.get() && adapter.isEnabled()) {
					BluetoothSocket sock = l2capServerSocket.accept();
					String remoteAddr = sock.getRemoteDevice().getAddress();
					String key = "ble-in:" + remoteAddr + ":" + System.currentTimeMillis();
					Log.i(TAG, "Accepted incoming BLE L2CAP CoC mesh tunnel from " + remoteAddr);
					activeConnections.add(key);
					serverExecutor.execute(() -> handler.onBluetoothStreamConnected(key, sock, true));
				}
			} catch (Exception e) {
				l2capPsm.set(0);
				closeQuietly(l2capServerSocket);
				l2capServerSocket = null;
				sleepQuietly(3500);
			}
		}
	}

	private void rfcommAcceptLoop() {
		while (running.get()) {
			try {
				BluetoothAdapter adapter = getAdapter();
				if (adapter == null || !adapter.isEnabled() || !hasConnectPermission()) {
					sleepQuietly(3500);
					continue;
				}
				rfcommServerSocket = adapter.listenUsingInsecureRfcommWithServiceRecord(
						"PulseMeshWAN", PULSE_WAN_RFCOMM_UUID);
				Log.i(TAG, "Pulse Classic RFCOMM server listening on UUID " + PULSE_WAN_RFCOMM_UUID);
				while (running.get() && adapter.isEnabled()) {
					BluetoothSocket sock = rfcommServerSocket.accept();
					String addr = sock.getRemoteDevice().getAddress();
					String key = "rfcomm:" + addr;
					Log.i(TAG, "Accepted incoming Classic RFCOMM mesh tunnel from " + addr);
					activeConnections.add(key);
					serverExecutor.execute(() -> handler.onBluetoothStreamConnected(key, sock, true));
				}
			} catch (Exception e) {
				closeQuietly(rfcommServerSocket);
				rfcommServerSocket = null;
				sleepQuietly(3500);
			}
		}
	}

	public synchronized void refreshBleAdvertising() {
		if (!running.get() || pausedForBriar.get()) return;
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null || !adapter.isEnabled() || !hasAdvertisePermission()) return;
		BluetoothLeAdvertiser advertiser = adapter.getBluetoothLeAdvertiser();
		if (advertiser == null) {
			Log.w(TAG, "BLE Advertiser not supported on this chipset");
			return;
		}
		try {
			if (advertiseCallback != null) {
				try {
					advertiser.stopAdvertising(advertiseCallback);
				} catch (Exception ignored) {
				}
				advertiseCallback = null;
			}
			int flags = advertisedNodeFlags.get();
			int psm = l2capPsm.get();
			byte[] serviceData = encodeBeaconServiceData(flags, psm, localNodeHash);

			boolean highPriority = (flags & (PulseTunnelProtocol.FLAG_INTERNET_UPLINK
					| PulseTunnelProtocol.NODE_TYPE_COMMUNITY_GATEWAY)) != 0;

			AdvertiseSettings settings = new AdvertiseSettings.Builder()
					.setAdvertiseMode(highPriority
							? AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
							: AdvertiseSettings.ADVERTISE_MODE_BALANCED)
					.setConnectable(true)
					.setTimeout(0)
					.setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
					.build();

			AdvertiseData data = new AdvertiseData.Builder()
					.addServiceUuid(PULSE_BLE_SERVICE_UUID)
					.addServiceData(PULSE_BLE_SERVICE_UUID, serviceData)
					.setIncludeDeviceName(false)
					.setIncludeTxPowerLevel(false)
					.build();

			advertiseCallback = new AdvertiseCallback() {
				@Override
				public void onStartSuccess(AdvertiseSettings settingsInEffect) {
					boolean isBase = (flags & PulseTunnelProtocol.NODE_TYPE_COMMUNITY_GATEWAY) != 0;
					boolean sharesNet = (flags & PulseTunnelProtocol.FLAG_INTERNET_UPLINK) != 0;
					Log.i(TAG, "BLE Advertising ACTIVE (UUID=" + PULSE_BLE_SERVICE_UUID
							+ ", PSM=" + psm + ", role=" + (isBase ? "COMMUNITY_SERVER" : "MOBILE")
							+ ", shareInternet=" + sharesNet + ", nodeHash=0x"
							+ Integer.toHexString(localNodeHash) + ")");
				}

				@Override
				public void onStartFailure(int errorCode) {
					Log.w(TAG, "BLE Advertising failed with errorCode=" + errorCode);
				}
			};
			advertiser.startAdvertising(settings, data, advertiseCallback);
		} catch (Exception e) {
			Log.w(TAG, "Failed to start BLE advertising: " + e.getMessage());
		}
	}

	private synchronized void startBleScannerIfNeeded() {
		if (!running.get() || pausedForBriar.get() || scanCallback != null) return;
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null || !adapter.isEnabled() || !hasScanPermission()) return;
		BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
		if (scanner == null) return;
		try {
			ScanFilter filter = new ScanFilter.Builder()
					.setServiceUuid(PULSE_BLE_SERVICE_UUID)
					.build();
			ScanSettings settings = new ScanSettings.Builder()
					.setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
					.setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
					.build();
			scanCallback = new ScanCallback() {
				@Override
				public void onScanResult(int callbackType, ScanResult result) {
					handleBleScanResult(result);
				}

				@Override
				public void onScanFailed(int errorCode) {
					Log.w(TAG, "BLE Scan failed with errorCode=" + errorCode);
					scanCallback = null;
				}
			};
			scanner.startScan(Collections.singletonList(filter), settings, scanCallback);
			Log.i(TAG, "BLE Scanner ACTIVE for Pulse service " + PULSE_BLE_SERVICE_UUID);
		} catch (Exception e) {
			Log.w(TAG, "Failed to start BLE scanner: " + e.getMessage());
		}
	}

	private void handleBleScanResult(ScanResult result) {
		if (!running.get() || pausedForBriar.get()) return;
		BluetoothDevice dev = result.getDevice();
		if (dev == null) return;
		String bleAddr = dev.getAddress();
		int rssi = result.getRssi();
		ScanRecord record = result.getScanRecord();
		byte[] svcData = record != null ? record.getServiceData(PULSE_BLE_SERVICE_UUID) : null;

		if (svcData != null && svcData.length >= 8 && svcData[0] == BEACON_MAGIC_V101) {
			int remoteFlags = svcData[1] & 0xFF;
			int remotePsm = ((svcData[2] & 0xFF) << 8) | (svcData[3] & 0xFF);
			int remoteHash = ((svcData[4] & 0xFF) << 24)
					| ((svcData[5] & 0xFF) << 16)
					| ((svcData[6] & 0xFF) << 8)
					| (svcData[7] & 0xFF);

			if (remoteHash == localNodeHash) return; // Ignore own reflection
			if (handler.isNodeHashConnected(remoteHash)) return;

			String peerKey = "node:" + Integer.toHexString(remoteHash);
			if (!canAttemptNow(peerKey, 12_000L)) return;

			boolean isBase = (remoteFlags & PulseTunnelProtocol.NODE_TYPE_COMMUNITY_GATEWAY) != 0;
			boolean sharesNet = (remoteFlags & PulseTunnelProtocol.FLAG_INTERNET_UPLINK) != 0;
			Log.i(TAG, "Discovered Pulse v1.0.1+ BLE peer addr=" + bleAddr
					+ " rssi=" + rssi + "dBm role=" + (isBase ? "COMMUNITY_SERVER" : "MOBILE")
					+ " internet=" + sharesNet + " psm=" + remotePsm
					+ " hash=0x" + Integer.toHexString(remoteHash));

			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && remotePsm > 0) {
				scheduleBleL2capConnect(dev, remotePsm, peerKey);
			} else if (dev.getType() != BluetoothDevice.DEVICE_TYPE_LE) {
				scheduleRfcommConnect(dev, peerKey);
			}
		} else {
			// Legacy v1.0.0 Pulse beacon (no serviceData / PSM)
			String legacyKey = "legacy-ble:" + bleAddr;
			if (!canAttemptNow(legacyKey, 30_000L)) return;
			Log.i(TAG, "Discovered legacy Pulse BLE beacon (no L2CAP PSM) at " + bleAddr
					+ " rssi=" + rssi + "dBm; triggering Classic phone probe");
			triggerPoliteClassicDiscoveryForLegacyPeer();
		}
	}

	private void scheduleBleL2capConnect(BluetoothDevice dev, int psm, String peerKey) {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
		if (!activeConnections.add(peerKey)) return;
		nextAllowedAttemptMs.put(peerKey, System.currentTimeMillis() + 14_000L);

		connectExecutor.execute(() -> {
			if (!running.get() || pausedForBriar.get() || !hasConnectPermission()) {
				activeConnections.remove(peerKey);
				return;
			}
			BluetoothSocket sock = null;
			try {
				Log.i(TAG, "Opening unpaired BLE L2CAP CoC socket to " + dev.getAddress() + " PSM=" + psm);
				sock = dev.createInsecureL2capChannel(psm);
				sock.connect();
				consecutiveFailures.remove(peerKey);
				Log.i(TAG, "Connected BLE L2CAP CoC mesh tunnel to " + dev.getAddress());
				handler.onBluetoothStreamConnected(peerKey, sock, false);
			} catch (Exception e) {
				Log.w(TAG, "BLE L2CAP connect failed to " + dev.getAddress() + ": " + e.getMessage());
				activeConnections.remove(peerKey);
				closeQuietly(sock);
			}
		});
	}

	private void triggerPoliteClassicDiscoveryForLegacyPeer() {
		long now = System.currentTimeMillis();
		if (now - lastLegacyClassicScanMs < 60_000L) return;
		lastLegacyClassicScanMs = now;
		if (pausedForBriar.get() || !hasScanPermission() || !hasConnectPermission()) return;
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null || !adapter.isEnabled() || adapter.isDiscovering()) return;
		try {
			if (adapter.startDiscovery()) {
				scheduler.schedule(() -> {
					try {
						if (adapter.isDiscovering() && !pausedForBriar.get()) {
							adapter.cancelDiscovery();
						}
					} catch (Exception ignored) {
					}
				}, 6, TimeUnit.SECONDS);
			}
		} catch (Exception ignored) {
		}
	}

	private void probeBondedPhonesPolitely() {
		if (!running.get() || pausedForBriar.get() || !hasConnectPermission()) return;
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null || !adapter.isEnabled() || adapter.isDiscovering()) return;
		try {
			Set<BluetoothDevice> bonded = adapter.getBondedDevices();
			if (bonded == null || bonded.isEmpty()) return;
			for (BluetoothDevice device : bonded) {
				if (!running.get() || pausedForBriar.get()) break;
				if (device.getType() == BluetoothDevice.DEVICE_TYPE_LE) continue;
				if (!isPhoneOrComputerDevice(device)) continue;
				String key = "rfcomm:" + device.getAddress();
				int fails = consecutiveFailures.getOrDefault(key, 0);
				long backoffMs = Math.min(300_000L, 45_000L * (1L << Math.min(3, fails)));
				if (!canAttemptNow(key, backoffMs)) continue;
				scheduleRfcommConnect(device, key);
			}
		} catch (SecurityException ignored) {
		}
	}

	private void scheduleRfcommConnect(BluetoothDevice device, String peerKey) {
		if (!activeConnections.add(peerKey)) return;
		nextAllowedAttemptMs.put(peerKey, System.currentTimeMillis() + 45_000L);

		connectExecutor.execute(() -> {
			if (!running.get() || pausedForBriar.get() || !hasConnectPermission()) {
				activeConnections.remove(peerKey);
				return;
			}
			BluetoothSocket sock = null;
			try {
				sock = device.createInsecureRfcommSocketToServiceRecord(PULSE_WAN_RFCOMM_UUID);
				sock.connect();
				consecutiveFailures.remove(peerKey);
				Log.i(TAG, "Connected Classic RFCOMM mesh tunnel to " + device.getAddress());
				handler.onBluetoothStreamConnected(peerKey, sock, false);
			} catch (Exception e) {
				int fails = consecutiveFailures.getOrDefault(peerKey, 0) + 1;
				consecutiveFailures.put(peerKey, fails);
				long backoff = Math.min(300_000L, 45_000L * (1L << Math.min(3, fails)));
				nextAllowedAttemptMs.put(peerKey, System.currentTimeMillis() + backoff);
				activeConnections.remove(peerKey);
				closeQuietly(sock);
			}
		});
	}

	private static boolean isPhoneOrComputerDevice(BluetoothDevice device) {
		try {
			BluetoothClass bc = device.getBluetoothClass();
			if (bc == null) return true;
			int major = bc.getMajorDeviceClass();
			return major == BluetoothClass.Device.Major.PHONE
					|| major == BluetoothClass.Device.Major.COMPUTER
					|| major == BluetoothClass.Device.Major.UNCATEGORIZED;
		} catch (Exception e) {
			return false;
		}
	}

	private boolean canAttemptNow(String key, long defaultCooldownMs) {
		if (activeConnections.contains(key)) return false;
		long now = System.currentTimeMillis();
		Long allowedAt = nextAllowedAttemptMs.get(key);
		if (allowedAt != null && now < allowedAt) return false;
		nextAllowedAttemptMs.put(key, now + defaultCooldownMs);
		return true;
	}

	public static byte[] encodeBeaconServiceData(int flags, int psm, int nodeHash) {
		return new byte[]{
				BEACON_MAGIC_V101,
				(byte) (flags & 0xFF),
				(byte) ((psm >>> 8) & 0xFF),
				(byte) (psm & 0xFF),
				(byte) ((nodeHash >>> 24) & 0xFF),
				(byte) ((nodeHash >>> 16) & 0xFF),
				(byte) ((nodeHash >>> 8) & 0xFF),
				(byte) (nodeHash & 0xFF)
		};
	}

	private synchronized void stopBleDiscoveryInternal() {
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null) return;
		try {
			if (advertiseCallback != null && hasAdvertisePermission()) {
				BluetoothLeAdvertiser adv = adapter.getBluetoothLeAdvertiser();
				if (adv != null) adv.stopAdvertising(advertiseCallback);
			}
		} catch (Exception ignored) {
		} finally {
			advertiseCallback = null;
		}
		try {
			if (scanCallback != null && hasScanPermission()) {
				BluetoothLeScanner sc = adapter.getBluetoothLeScanner();
				if (sc != null) sc.stopScan(scanCallback);
			}
		} catch (Exception ignored) {
		} finally {
			scanCallback = null;
		}
	}

	private static void closeQuietly(@Nullable BluetoothServerSocket ss) {
		if (ss != null) {
			try {
				ss.close();
			} catch (IOException ignored) {
			}
		}
	}

	private static void closeQuietly(@Nullable BluetoothSocket s) {
		if (s != null) {
			try {
				s.close();
			} catch (IOException ignored) {
			}
		}
	}

	private static void sleepQuietly(long ms) {
		try {
			Thread.sleep(ms);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}
}
