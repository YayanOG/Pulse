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
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32;

import javax.annotation.Nullable;

import androidx.core.content.ContextCompat;

/**
 * Adaptive Bluetooth Mesh Transport for Pulse v1.1.0:
 * 1. Dedicated Pulse UUIDs (never touches Briar's classic Bramble Bluetooth UUIDs).
 * 2. Classic EDR RFCOMM prioritized for high-throughput multiplexed tunnels (~1.5-2 Mbps).
 * 3. BLE Advertising + L2CAP CoC (API 29+) used for fast zero-pairing discovery,
 *    address/flag exchange, and fallback when Classic EDR isn't available.
 * 4. Battery-adaptive duty-cycled BLE scanning (SCAN_MODE_LOW_POWER 5s on / 45s off in
 *    background/battery mode; SCAN_MODE_BALANCED only during active foreground usage).
 * 5. Strict Briar coexistence: pauses completely during QR/KeyAgreement/ContactExchange
 *    and yields BLE/RFCOMM probes while Bramble Bluetooth chat sync is active.
 */
@SuppressLint("MissingPermission")
public class PulseBluetoothTransport {

	private static final String TAG = "PulseBT";
	private static final byte BEACON_MAGIC_V101 = 0x51;

	public static final UUID PULSE_WAN_RFCOMM_UUID =
			UUID.fromString("d8a4ea10-7c21-4f9b-9b1e-50554c534501");
	public static final String PULSE_BLE_SERVICE_UUID_STR =
			"00005055-0000-1000-8000-00805F9B34FB";
	private static volatile ParcelUuid cachedBleServiceUuid;

	public static ParcelUuid getBleServiceUuid() {
		ParcelUuid uuid = cachedBleServiceUuid;
		if (uuid == null) {
			uuid = ParcelUuid.fromString(PULSE_BLE_SERVICE_UUID_STR);
			cachedBleServiceUuid = uuid;
		}
		return uuid;
	}

	private static final long LOW_POWER_SCAN_ON_MS = 5_000L;
	private static final long LOW_POWER_SCAN_OFF_MS = 45_000L;

	public interface SocketHandler {
		void onBluetoothStreamConnected(String remoteKey, BluetoothSocket socket,
				PulsePeerNode.LinkType linkType, boolean incoming);
		boolean isNodeHashConnected(int nodeHash);
		boolean hasClassicConnectionForNode(int nodeHash);
	}

	private final Application app;
	private final int localNodeHash;
	private final SocketHandler handler;
	private final AtomicBoolean running = new AtomicBoolean(false);
	private final AtomicBoolean pausedForBriar = new AtomicBoolean(false);
	private final AtomicBoolean yieldedForBrambleSync = new AtomicBoolean(false);
	private final AtomicBoolean preferClassicEdr = new AtomicBoolean(true);
	private final AtomicInteger advertisedNodeFlags = new AtomicInteger(PulseTunnelProtocol.FLAG_PULSE_NODE);
	private final AtomicInteger l2capPsm = new AtomicInteger(0);
	private volatile PulseBatteryManager.PowerTier powerTier =
			PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND;

	private final Set<String> activeConnections = Collections.newSetFromMap(new ConcurrentHashMap<>());
	private final Map<String, Long> nextAllowedAttemptMs = new ConcurrentHashMap<>();
	private final Map<String, Integer> consecutiveFailures = new ConcurrentHashMap<>();

	private final Object adapterWaitLock = new Object();

	private final ExecutorService serverExecutor = new ThreadPoolExecutor(
			2, 16, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(),
			r -> {
				Thread t = new Thread(r, "PulseBtServer");
				t.setDaemon(true);
				return t;
			},
			new ThreadPoolExecutor.CallerRunsPolicy());
	// Single-threaded outgoing connector prevents flooding Android's global ACL/SDP FIFO queue
	private final ExecutorService connectExecutor = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "PulseBtConnect");
		t.setDaemon(true);
		return t;
	});
	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
		Thread t = new Thread(r, "PulseBtSched");
		t.setDaemon(true);
		return t;
	});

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
	@Nullable
	private volatile ScheduledFuture<?> dutyCycleFuture;
	@Nullable
	private volatile ScheduledFuture<?> bondedProbeFuture;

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

	public void setPreferClassicEdr(boolean prefer) {
		this.preferClassicEdr.set(prefer);
	}

	public void setPowerTier(PulseBatteryManager.PowerTier tier) {
		if (tier == null || this.powerTier == tier) return;
		this.powerTier = tier;
		Log.i(TAG, "Bluetooth PowerTier updated -> " + tier);
		if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) return;
		scheduler.execute(() -> {
			stopBleDiscoveryInternal();
			refreshBleAdvertising();
			scheduleScanCycle();
			scheduleBondedProbeIfNeeded();
		});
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
		scheduler.schedule(() -> {
			if (!pausedForBriar.get() && !yieldedForBrambleSync.get()) {
				refreshBleAdvertising();
				scheduleScanCycle();
				scheduleBondedProbeIfNeeded();
			}
		}, 600, TimeUnit.MILLISECONDS);
	}

	public void ensureActive(int updatedFlags) {
		int prev = advertisedNodeFlags.getAndSet(updatedFlags);
		wakeAdapterWaiters();
		if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) return;
		if (prev != updatedFlags || advertiseCallback == null) {
			refreshBleAdvertising();
		}
		if (scanCallback == null && dutyCycleFuture == null) {
			scheduleScanCycle();
		}
		scheduleBondedProbeIfNeeded();
	}

	public void setPausedForBriarHandshake(boolean paused) {
		boolean changed = pausedForBriar.getAndSet(paused) != paused;
		if (!changed) return;
		Log.i(TAG, "Briar Bluetooth handshake coexistence mode: paused=" + paused);
		if (paused) {
			cancelScheduledDiscovery();
			stopBleDiscoveryInternal();
			BluetoothAdapter adapter = getAdapter();
			if (adapter != null && hasScanPermission()) {
				try {
					if (adapter.isDiscovering()) adapter.cancelDiscovery();
				} catch (Exception ignored) {
				}
			}
		} else if (running.get() && !yieldedForBrambleSync.get()) {
			wakeAdapterWaiters();
			scheduler.schedule(() -> {
				if (running.get() && !pausedForBriar.get() && !yieldedForBrambleSync.get()) {
					refreshBleAdvertising();
					scheduleScanCycle();
					scheduleBondedProbeIfNeeded();
				}
			}, 1500, TimeUnit.MILLISECONDS);
		}
	}

	public void setYieldedForBrambleSync(boolean yielded) {
		boolean changed = yieldedForBrambleSync.getAndSet(yielded) != yielded;
		if (!changed) return;
		Log.i(TAG, "Briar Bluetooth sync yield mode: yielded=" + yielded);
		if (yielded) {
			cancelScheduledDiscovery();
			stopBleScanOnly();
		} else if (running.get() && !pausedForBriar.get()) {
			scheduler.schedule(() -> {
				if (running.get() && !pausedForBriar.get() && !yieldedForBrambleSync.get()) {
					refreshBleAdvertising();
					scheduleScanCycle();
				}
			}, 1500, TimeUnit.MILLISECONDS);
		}
	}

	public boolean isPausedForBriar() {
		return pausedForBriar.get();
	}

	/**
	 * Immediately upgrades or connects over Classic EDR RFCOMM when a BLE peer advertises
	 * a Classic Bluetooth MAC address or matches a bonded phone.
	 */
	public void upgradePeerToClassicRfcomm(String btAddress, String peerKey) {
		if (!running.get() || pausedForBriar.get() || !preferClassicEdr.get()) return;
		if (!hasConnectPermission() || !BluetoothAdapter.checkBluetoothAddress(btAddress)) return;
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null || !adapter.isEnabled()) return;
		String classicKey = "rfcomm:" + btAddress;
		if (!canAttemptNow(classicKey, 20_000L)) return;
		try {
			BluetoothDevice dev = adapter.getRemoteDevice(btAddress);
			Log.i(TAG, "Initiating Classic EDR RFCOMM upgrade to " + btAddress + " (" + peerKey + ")");
			scheduleRfcommConnect(dev, classicKey);
		} catch (Exception ignored) {
		}
	}

	/**
	 * Triggers an immediate one-shot probe of bonded phones when the user opens Browser or Voice.
	 */
	public void probeBondedPhonesNow() {
		if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) return;
		scheduler.execute(this::probeBondedPhonesPolitely);
	}

	public void stop() {
		if (!running.compareAndSet(true, false)) return;
		wakeAdapterWaiters();
		unregisterBtReceiver();
		cancelScheduledDiscovery();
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

	private void wakeAdapterWaiters() {
		synchronized (adapterWaitLock) {
			adapterWaitLock.notifyAll();
		}
	}

	private void waitForAdapterOrPermission(long maxMs) {
		synchronized (adapterWaitLock) {
			try {
				adapterWaitLock.wait(maxMs);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	@Nullable
	public String getLocalClassicAddressIfAvailable() {
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null || !hasConnectPermission()) return null;
		String addr = AndroidUtils.getBluetoothAddress(app, adapter);
		return (addr != null && !addr.isEmpty() && BluetoothAdapter.checkBluetoothAddress(addr))
				? addr : null;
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
						if (st == BluetoothAdapter.STATE_ON) {
							wakeAdapterWaiters();
							if (!pausedForBriar.get() && !yieldedForBrambleSync.get()) {
								Log.i(TAG, "Bluetooth adapter turned ON — starting adaptive mesh discovery");
								scheduler.schedule(() -> {
									refreshBleAdvertising();
									scheduleScanCycle();
								}, 800, TimeUnit.MILLISECONDS);
							}
						} else if (st == BluetoothAdapter.STATE_OFF) {
							advertiseCallback = null;
							scanCallback = null;
							cancelScheduledDiscovery();
							closeQuietly(rfcommServerSocket);
							closeQuietly(l2capServerSocket);
						}
					} else if (BluetoothDevice.ACTION_FOUND.equals(action)) {
						if (pausedForBriar.get() || yieldedForBrambleSync.get()) return;
						BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
						if (dev != null && isPhoneOrComputerDevice(dev)
								&& dev.getType() != BluetoothDevice.DEVICE_TYPE_LE) {
							String addr = dev.getAddress();
							scheduleRfcommConnect(dev, "rfcomm:" + addr);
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
					waitForAdapterOrPermission(60_000L);
					continue;
				}
				l2capServerSocket = adapter.listenUsingInsecureL2capChannel();
				int psm = l2capServerSocket.getPsm();
				l2capPsm.set(psm);
				Log.i(TAG, "Pulse BLE L2CAP CoC server listening on dynamic PSM=" + psm);
				if (!pausedForBriar.get() && !yieldedForBrambleSync.get()) {
					refreshBleAdvertising();
				}
				while (running.get() && adapter.isEnabled()) {
					BluetoothSocket sock = l2capServerSocket.accept();
					String remoteAddr = sock.getRemoteDevice().getAddress();
					String key = "ble-in:" + remoteAddr + ":" + System.currentTimeMillis();
					Log.i(TAG, "Accepted incoming BLE L2CAP CoC mesh tunnel from " + remoteAddr);
					activeConnections.add(key);
					serverExecutor.execute(() -> handler.onBluetoothStreamConnected(
							key, sock, PulsePeerNode.LinkType.BLUETOOTH_BLE, true));
				}
			} catch (Exception e) {
				l2capPsm.set(0);
				closeQuietly(l2capServerSocket);
				l2capServerSocket = null;
				if (running.get()) waitForAdapterOrPermission(15_000L);
			}
		}
	}

	private void rfcommAcceptLoop() {
		while (running.get()) {
			try {
				BluetoothAdapter adapter = getAdapter();
				if (adapter == null || !adapter.isEnabled() || !hasConnectPermission()) {
					waitForAdapterOrPermission(60_000L);
					continue;
				}
				rfcommServerSocket = adapter.listenUsingInsecureRfcommWithServiceRecord(
						"PulseMeshWAN", PULSE_WAN_RFCOMM_UUID);
				Log.i(TAG, "Pulse Classic EDR RFCOMM server listening on UUID " + PULSE_WAN_RFCOMM_UUID);
				while (running.get() && adapter.isEnabled()) {
					BluetoothSocket sock = rfcommServerSocket.accept();
					String addr = sock.getRemoteDevice().getAddress();
					String key = "rfcomm:" + addr;
					Log.i(TAG, "Accepted incoming Classic EDR RFCOMM tunnel from " + addr);
					activeConnections.add(key);
					serverExecutor.execute(() -> handler.onBluetoothStreamConnected(
							key, sock, PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, true));
				}
			} catch (Exception e) {
				closeQuietly(rfcommServerSocket);
				rfcommServerSocket = null;
				if (running.get()) waitForAdapterOrPermission(15_000L);
			}
		}
	}

	public synchronized void refreshBleAdvertising() {
		if (!running.get() || pausedForBriar.get()) return;
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null || !adapter.isEnabled() || !hasAdvertisePermission()) return;
		BluetoothLeAdvertiser advertiser = adapter.getBluetoothLeAdvertiser();
		if (advertiser == null) return;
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

			int advMode;
			int txPower;
			if (powerTier == PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND) {
				advMode = AdvertiseSettings.ADVERTISE_MODE_LOW_POWER;
				txPower = AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM;
			} else if (powerTier == PulseBatteryManager.PowerTier.ACTIVE_HIGH
					&& (flags & (PulseTunnelProtocol.FLAG_INTERNET_UPLINK
					| PulseTunnelProtocol.NODE_TYPE_COMMUNITY_GATEWAY)) != 0) {
				advMode = AdvertiseSettings.ADVERTISE_MODE_BALANCED;
				txPower = AdvertiseSettings.ADVERTISE_TX_POWER_HIGH;
			} else {
				advMode = AdvertiseSettings.ADVERTISE_MODE_BALANCED;
				txPower = AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM;
			}

			AdvertiseSettings settings = new AdvertiseSettings.Builder()
					.setAdvertiseMode(advMode)
					.setConnectable(true)
					.setTimeout(0)
					.setTxPowerLevel(txPower)
					.build();

			AdvertiseData data = new AdvertiseData.Builder()
					.addServiceUuid(getBleServiceUuid())
					.addServiceData(getBleServiceUuid(), serviceData)
					.setIncludeDeviceName(false)
					.setIncludeTxPowerLevel(false)
					.build();

			advertiseCallback = new AdvertiseCallback() {
				@Override
				public void onStartSuccess(AdvertiseSettings settingsInEffect) {
					Log.i(TAG, "BLE Advertising ACTIVE (tier=" + powerTier
							+ ", PSM=" + psm + ", nodeHash=0x" + Integer.toHexString(localNodeHash) + ")");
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

	private synchronized void cancelScheduledDiscovery() {
		if (dutyCycleFuture != null) {
			dutyCycleFuture.cancel(false);
			dutyCycleFuture = null;
		}
		if (bondedProbeFuture != null) {
			bondedProbeFuture.cancel(false);
			bondedProbeFuture = null;
		}
	}

	private synchronized void scheduleBondedProbeIfNeeded() {
		if (bondedProbeFuture != null) {
			bondedProbeFuture.cancel(false);
			bondedProbeFuture = null;
		}
		if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) return;
		// Only probe bonded phones periodically when in active foreground/charging tier
		if (powerTier != PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND) {
			bondedProbeFuture = scheduler.scheduleWithFixedDelay(
					this::probeBondedPhonesPolitely, 4, 60, TimeUnit.SECONDS);
		}
	}

	private synchronized void scheduleScanCycle() {
		if (dutyCycleFuture != null) {
			dutyCycleFuture.cancel(false);
			dutyCycleFuture = null;
		}
		if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) return;

		if (powerTier == PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND) {
			startBleScannerWithMode(ScanSettings.SCAN_MODE_LOW_POWER, ScanSettings.MATCH_MODE_STICKY);
			dutyCycleFuture = scheduler.schedule(() -> {
				stopBleScanOnly();
				if (running.get() && !pausedForBriar.get() && !yieldedForBrambleSync.get()) {
					dutyCycleFuture = scheduler.schedule(
							this::scheduleScanCycle, LOW_POWER_SCAN_OFF_MS, TimeUnit.MILLISECONDS);
				}
			}, LOW_POWER_SCAN_ON_MS, TimeUnit.MILLISECONDS);
		} else {
			startBleScannerWithMode(ScanSettings.SCAN_MODE_BALANCED, ScanSettings.MATCH_MODE_AGGRESSIVE);
		}
	}

	private synchronized void startBleScannerWithMode(int scanMode, int matchMode) {
		if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()
				|| scanCallback != null) {
			return;
		}
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null || !adapter.isEnabled() || !hasScanPermission()) return;
		BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
		if (scanner == null) return;
		try {
			ScanFilter filter = new ScanFilter.Builder()
					.setServiceUuid(getBleServiceUuid())
					.build();
			ScanSettings settings = new ScanSettings.Builder()
					.setScanMode(scanMode)
					.setMatchMode(matchMode)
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
			String modeLabel = scanMode == ScanSettings.SCAN_MODE_LOW_POWER
					? "SCAN_MODE_LOW_POWER" : "SCAN_MODE_BALANCED";
			Log.i(TAG, "BLE Scanner ACTIVE mode=" + modeLabel + " tier=" + powerTier);
		} catch (Exception e) {
			Log.w(TAG, "Failed to start BLE scanner: " + e.getMessage());
		}
	}

	private void handleBleScanResult(ScanResult result) {
		if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) return;
		BluetoothDevice dev = result.getDevice();
		if (dev == null) return;
		String bleAddr = dev.getAddress();
		int rssi = result.getRssi();
		ScanRecord record = result.getScanRecord();
		byte[] svcData = record != null ? record.getServiceData(getBleServiceUuid()) : null;

		if (svcData != null && svcData.length >= 8 && svcData[0] == BEACON_MAGIC_V101) {
			int remoteFlags = svcData[1] & 0xFF;
			int remotePsm = ((svcData[2] & 0xFF) << 8) | (svcData[3] & 0xFF);
			int remoteHash = ((svcData[4] & 0xFF) << 24)
					| ((svcData[5] & 0xFF) << 16)
					| ((svcData[6] & 0xFF) << 8)
					| (svcData[7] & 0xFF);

			if (remoteHash == localNodeHash) return;
			if (handler.isNodeHashConnected(remoteHash)) return;

			String peerKey = "node:" + Integer.toHexString(remoteHash);
			if (!canAttemptNow(peerKey, 12_000L)) return;

			Log.i(TAG, "Discovered Pulse BLE peer addr=" + bleAddr
					+ " rssi=" + rssi + "dBm psm=" + remotePsm
					+ " hash=0x" + Integer.toHexString(remoteHash)
					+ " flags=0x" + Integer.toHexString(remoteFlags));

			// Prefer Classic EDR RFCOMM if device is bonded & classic-capable
			if (preferClassicEdr.get()
					&& dev.getBondState() == BluetoothDevice.BOND_BONDED
					&& dev.getType() != BluetoothDevice.DEVICE_TYPE_LE) {
				scheduleRfcommConnect(dev, "rfcomm:" + bleAddr);
				return;
			}
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && remotePsm > 0) {
				scheduleBleL2capConnect(dev, remotePsm, peerKey);
			} else if (dev.getType() != BluetoothDevice.DEVICE_TYPE_LE) {
				scheduleRfcommConnect(dev, "rfcomm:" + bleAddr);
			}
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
				Log.i(TAG, "Opening BLE L2CAP CoC discovery/fallback socket to "
						+ dev.getAddress() + " PSM=" + psm);
				sock = dev.createInsecureL2capChannel(psm);
				sock.connect();
				consecutiveFailures.remove(peerKey);
				handler.onBluetoothStreamConnected(
						peerKey, sock, PulsePeerNode.LinkType.BLUETOOTH_BLE, false);
			} catch (Exception e) {
				Log.w(TAG, "BLE L2CAP connect failed to " + dev.getAddress() + ": " + e.getMessage());
				activeConnections.remove(peerKey);
				closeQuietly(sock);
			}
		});
	}

	private void probeBondedPhonesPolitely() {
		if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()
				|| !hasConnectPermission()) {
			return;
		}
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null || !adapter.isEnabled() || adapter.isDiscovering()) return;
		try {
			Set<BluetoothDevice> bonded = adapter.getBondedDevices();
			if (bonded == null || bonded.isEmpty()) return;
			for (BluetoothDevice device : bonded) {
				if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) break;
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
		nextAllowedAttemptMs.put(peerKey, System.currentTimeMillis() + 30_000L);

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
				Log.i(TAG, "Connected Classic EDR RFCOMM mesh tunnel to " + device.getAddress());
				handler.onBluetoothStreamConnected(
						peerKey, sock, PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, false);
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

	private synchronized void stopBleScanOnly() {
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null) return;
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
		stopBleScanOnly();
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
}
