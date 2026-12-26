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
import android.bluetooth.le.AdvertisingSet;
import android.bluetooth.le.AdvertisingSetCallback;
import android.bluetooth.le.AdvertisingSetParameters;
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
import org.briarproject.bramble.util.PrivacyUtils;
import org.briarproject.briar.BuildConfig;
import org.pulse.mesh.diagnostics.PulseDiagnosticsStore;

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
 * Adaptive, multi-OEM Bluetooth Mesh Transport for Pulse v1.2.0:
 * 1. Dedicated Pulse UUIDs (never touches Briar's classic Bramble Bluetooth UUIDs).
 * 2. Classic EDR RFCOMM prioritized for high-throughput multiplexed tunnels (~1.5-2 Mbps).
 * 3. BLE AdvertisingSet (API 26+) / legacy fallback + L2CAP CoC (API 29+) for zero-pairing discovery,
 *    with exponential backoff on L2CAP resource exhaustion and immediate Classic RFCOMM fallback.
 * 4. Reliable radio ON/OFF recovery and strict Android 12-16 runtime permission/OEM guards.
 */
@SuppressLint("MissingPermission")
public class PulseBluetoothTransport {

	private static final String TAG = "PulseBT";
	private static final byte BEACON_MAGIC_V101 = 0x51;
	public static final int MAX_BT_MESH_PEERS = 4;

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
	private static final long LOW_POWER_SCAN_OFF_MS = 35_000L;
	private static final long MIN_SCAN_RESTART_GAP_MS = 6_500L;
	private static final long BLE_FOLLOWER_FALLBACK_DELAY_MS = 3_000L;
	private static final String ANDROID_DUMMY_BT_MAC = "02:00:00:00:00:00";

	public interface SocketHandler {
		void onBluetoothStreamConnected(String remoteKey, BluetoothSocket socket,
				PulsePeerNode.LinkType linkType, boolean incoming);
		boolean isNodeHashConnected(int nodeHash);
		boolean hasClassicConnectionForNode(int nodeHash);
		default void onBluetoothAdapterTurnedOff() {
		}
		default int getConnectedMeshPeerCount() {
			return 0;
		}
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
	private volatile long lastScanStartMs = 0L;
	private volatile int activeScanMode = -1;

	private final Set<String> activeConnections = Collections.newSetFromMap(new ConcurrentHashMap<>());
	private final Set<String> pendingBleFallbacks = Collections.newSetFromMap(new ConcurrentHashMap<>());
	private final Map<String, Long> nextAllowedAttemptMs = new ConcurrentHashMap<>();
	private final Map<String, Integer> consecutiveFailures = new ConcurrentHashMap<>();
	private final Map<String, String> authorToClassicMac = new ConcurrentHashMap<>();

	private final Object adapterWaitLock = new Object();

	private final ExecutorService serverExecutor = new ThreadPoolExecutor(
			2, 16, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(),
			r -> {
				Thread t = new Thread(r, "PulseBtServer");
				t.setDaemon(true);
				return t;
			},
			new ThreadPoolExecutor.CallerRunsPolicy());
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
	private volatile Object advertisingSetCallback;
	@Nullable
	private volatile Object currentAdvertisingSet;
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
			if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) return;
			refreshBleAdvertising();
			if (shouldRestartScannerForTier(tier, activeScanMode, scanCallback != null)) {
				stopBleScanOnly();
				scheduleScanCycle();
			}
			scheduleBondedProbeIfNeeded();
		});
	}

	static int targetScanModeForTier(@Nullable PulseBatteryManager.PowerTier tier) {
		return tier == PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND
				? ScanSettings.SCAN_MODE_LOW_POWER
				: ScanSettings.SCAN_MODE_BALANCED;
	}

	public static boolean shouldRestartScannerForTier(
			@Nullable PulseBatteryManager.PowerTier newTier,
			int currentActiveScanMode,
			boolean hasActiveScanner) {
		if (!hasActiveScanner) return true;
		if (newTier == PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND) return true;
		return currentActiveScanMode != targetScanModeForTier(newTier);
	}

	public static long computeScanThrottleRetryDelayMs(long nowMs, long lastStartMs) {
		if (lastStartMs <= 0L) return 0L;
		long elapsed = nowMs - lastStartMs;
		if (elapsed >= MIN_SCAN_RESTART_GAP_MS) return 0L;
		return (MIN_SCAN_RESTART_GAP_MS - Math.max(0L, elapsed)) + 150L;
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
		if (prev != updatedFlags || (advertiseCallback == null && advertisingSetCallback == null)) {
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
		PulseDiagnosticsStore.recordEvent(app, "BT", "briarHandshakePaused=" + paused);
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
			}, 1200, TimeUnit.MILLISECONDS);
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
					scheduleBondedProbeIfNeeded();
				}
			}, 1000, TimeUnit.MILLISECONDS);
		}
	}

	public boolean isPausedForBriar() {
		return pausedForBriar.get();
	}

	public void registerVerifiedPeerClassicMac(@Nullable String authorIdHex, @Nullable String mac) {
		if (authorIdHex == null || authorIdHex.isEmpty() || !isUsableClassicMac(mac)) return;
		authorToClassicMac.put(authorIdHex.toLowerCase(java.util.Locale.US), mac);
	}

	@Nullable
	public String getClassicMacForAuthor(@Nullable String authorIdHex) {
		if (authorIdHex == null || authorIdHex.isEmpty()) return null;
		return authorToClassicMac.get(authorIdHex.toLowerCase(java.util.Locale.US));
	}

	public void tryUpgradeBondedPeerToClassicRfcomm(String peerNodeId,
			@Nullable String verifiedAuthorHex, @Nullable String hintedMac) {
		if (!running.get() || pausedForBriar.get() || !preferClassicEdr.get()) return;
		if (isUsableClassicMac(hintedMac)) {
			upgradePeerToClassicRfcomm(hintedMac, peerNodeId);
			return;
		}
		String cachedMac = getClassicMacForAuthor(verifiedAuthorHex);
		if (isUsableClassicMac(cachedMac)) {
			upgradePeerToClassicRfcomm(cachedMac, peerNodeId);
			return;
		}
		if (hasConnectPermission()) {
			probeBondedPhonesNow();
		}
	}

	static boolean isUsableClassicMac(@Nullable String addr) {
		return addr != null && !addr.isEmpty()
				&& !ANDROID_DUMMY_BT_MAC.equalsIgnoreCase(addr)
				&& BluetoothAdapter.checkBluetoothAddress(addr);
	}

	public static boolean shouldInitiateBleImmediately(int localHash, int remoteHash) {
		return localHash < remoteHash;
	}

	public void upgradePeerToClassicRfcomm(String btAddress, String peerKey) {
		if (!running.get() || pausedForBriar.get() || !preferClassicEdr.get()) return;
		if (!hasConnectPermission() || !isUsableClassicMac(btAddress)) return;
		BluetoothAdapter adapter = getAdapter();
		if (!isAdapterOn(adapter)) return;
		String classicKey = "rfcomm:" + btAddress;
		if (!canAttemptNow(classicKey, 15_000L)) return;
		try {
			BluetoothDevice dev = adapter.getRemoteDevice(btAddress);
			if (BuildConfig.DEBUG) {
				Log.i(TAG, "Initiating Classic EDR RFCOMM upgrade to "
						+ PrivacyUtils.scrubMacAddress(btAddress));
			}
			scheduleRfcommConnect(dev, classicKey, true);
		} catch (Exception ignored) {
		}
	}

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
		pendingBleFallbacks.clear();
		scheduler.shutdownNow();
		connectExecutor.shutdownNow();
		serverExecutor.shutdownNow();
	}

	public void markDisconnected(String remoteKey) {
		if (remoteKey != null) activeConnections.remove(remoteKey);
	}

	public String getStatusSummary() {
		BluetoothAdapter adapter = getAdapter();
		boolean on = isAdapterOn(adapter);
		boolean perm = hasConnectPermission() && hasScanPermission() && hasAdvertisePermission();
		return "enabled=" + on + ", perms=" + perm + ", psm=" + l2capPsm.get()
				+ ", activeKeys=" + activeConnections.size() + ", tier=" + powerTier
				+ ", paused=" + pausedForBriar.get() + ", yielded=" + yieldedForBrambleSync.get();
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
		if (!isAdapterOn(adapter) || !hasConnectPermission()) return null;
		String addr = AndroidUtils.getBluetoothAddress(app, adapter);
		return isUsableClassicMac(addr) ? addr : null;
	}

	@Nullable
	private BluetoothAdapter getAdapter() {
		try {
			BluetoothManager bm = (BluetoothManager) app.getSystemService(Context.BLUETOOTH_SERVICE);
			return bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
		} catch (Exception e) {
			return null;
		}
	}

	private boolean isAdapterOn(@Nullable BluetoothAdapter adapter) {
		if (adapter == null) return false;
		try {
			return adapter.isEnabled() && adapter.getState() == BluetoothAdapter.STATE_ON;
		} catch (RuntimeException e) {
			return false;
		}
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
					if (!running.get() || intent == null) return;
					String action = intent.getAction();
					if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
						int st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
						if (st == BluetoothAdapter.STATE_ON) {
							Log.i(TAG, "Bluetooth adapter turned ON — resetting backoff & recovering mesh");
							PulseDiagnosticsStore.recordEvent(app, "BT", "Adapter STATE_ON");
							activeConnections.clear();
							nextAllowedAttemptMs.clear();
							consecutiveFailures.clear();
							wakeAdapterWaiters();
							if (!pausedForBriar.get() && !yieldedForBrambleSync.get()) {
								scheduler.schedule(() -> {
									if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) return;
									refreshBleAdvertising();
									scheduleScanCycle();
									scheduleBondedProbeIfNeeded();
								}, 800, TimeUnit.MILLISECONDS);
							}
						} else if (st == BluetoothAdapter.STATE_OFF
								|| st == BluetoothAdapter.STATE_TURNING_OFF) {
							Log.i(TAG, "Bluetooth adapter OFF/TURNING_OFF — closing active BT slots");
							PulseDiagnosticsStore.recordEvent(app, "BT", "Adapter STATE_OFF");
							advertiseCallback = null;
							advertisingSetCallback = null;
							currentAdvertisingSet = null;
							scanCallback = null;
							activeScanMode = -1;
							l2capPsm.set(0);
							activeConnections.clear();
							cancelScheduledDiscovery();
							closeQuietly(rfcommServerSocket);
							closeQuietly(l2capServerSocket);
							rfcommServerSocket = null;
							l2capServerSocket = null;
							handler.onBluetoothAdapterTurnedOff();
						}
					} else if (BluetoothDevice.ACTION_FOUND.equals(action)) {
						if (pausedForBriar.get() || yieldedForBrambleSync.get() || !hasConnectPermission()) return;
						BluetoothDevice dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
						if (dev != null && isPhoneOrComputerDevice(dev)) {
							try {
								if (dev.getType() != BluetoothDevice.DEVICE_TYPE_LE) {
									String addr = dev.getAddress();
									if (addr != null) scheduleRfcommConnect(dev, "rfcomm:" + addr);
								}
							} catch (RuntimeException ignored) {
							}
						}
					}
				}
			};
			IntentFilter f = new IntentFilter();
			f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
			f.addAction(BluetoothDevice.ACTION_FOUND);
			// com.android.bluetooth broadcasts from UID 1002 (AID_BLUETOOTH); RECEIVER_EXPORTED is
			// required on Android 13-17 so system Bluetooth state/discovery intents are not dropped.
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
				if (!isAdapterOn(adapter) || !hasConnectPermission()) {
					l2capPsm.set(0);
					waitForAdapterOrPermission(30_000L);
					continue;
				}
				l2capServerSocket = adapter.listenUsingInsecureL2capChannel();
				int psm = l2capServerSocket.getPsm();
				l2capPsm.set(psm);
				Log.i(TAG, "Pulse BLE L2CAP CoC server listening on dynamic PSM=" + psm);
				PulseDiagnosticsStore.recordEvent(app, "BT", "L2CAP listening psm=" + psm);
				if (!pausedForBriar.get()) {
					refreshBleAdvertising();
				}
				while (running.get() && isAdapterOn(adapter)) {
					BluetoothSocket sock = l2capServerSocket.accept();
					String remoteAddr = safeAddress(sock);
					String key = "ble-in:" + remoteAddr + ":" + System.currentTimeMillis();
					Log.i(TAG, "Accepted incoming BLE L2CAP CoC mesh tunnel from "
							+ PrivacyUtils.scrubMacAddress(remoteAddr));
					activeConnections.add(key);
					serverExecutor.execute(() -> handler.onBluetoothStreamConnected(
							key, sock, PulsePeerNode.LinkType.BLUETOOTH_BLE, true));
				}
			} catch (Exception e) {
				l2capPsm.set(0);
				closeQuietly(l2capServerSocket);
				l2capServerSocket = null;
				if (running.get()) waitForAdapterOrPermission(5_000L);
			}
		}
	}

	private void rfcommAcceptLoop() {
		while (running.get()) {
			try {
				BluetoothAdapter adapter = getAdapter();
				if (!isAdapterOn(adapter) || !hasConnectPermission()) {
					waitForAdapterOrPermission(30_000L);
					continue;
				}
				rfcommServerSocket = adapter.listenUsingInsecureRfcommWithServiceRecord(
						"PulseMeshWAN", PULSE_WAN_RFCOMM_UUID);
				Log.i(TAG, "Pulse Classic EDR RFCOMM server listening on UUID " + PULSE_WAN_RFCOMM_UUID);
				PulseDiagnosticsStore.recordEvent(app, "BT", "RFCOMM server listening");
				while (running.get() && isAdapterOn(adapter)) {
					BluetoothSocket sock = rfcommServerSocket.accept();
					String addr = safeAddress(sock);
					String key = "rfcomm:" + addr;
					Log.i(TAG, "Accepted incoming Classic EDR RFCOMM tunnel from "
							+ PrivacyUtils.scrubMacAddress(addr));
					activeConnections.add(key);
					serverExecutor.execute(() -> handler.onBluetoothStreamConnected(
							key, sock, PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, true));
				}
			} catch (Exception e) {
				closeQuietly(rfcommServerSocket);
				rfcommServerSocket = null;
				if (running.get()) waitForAdapterOrPermission(5_000L);
			}
		}
	}

	private static String safeAddress(BluetoothSocket sock) {
		try {
			return sock.getRemoteDevice() != null && sock.getRemoteDevice().getAddress() != null
					? sock.getRemoteDevice().getAddress() : "unknown";
		} catch (Exception e) {
			return "unknown";
		}
	}

	public synchronized void refreshBleAdvertising() {
		if (!running.get() || pausedForBriar.get()) return;
		BluetoothAdapter adapter = getAdapter();
		if (!isAdapterOn(adapter) || !hasAdvertisePermission()) return;
		BluetoothLeAdvertiser advertiser;
		try {
			advertiser = adapter.getBluetoothLeAdvertiser();
		} catch (Exception e) {
			return;
		}
		if (advertiser == null) return;

		stopBleAdvertisingOnly(advertiser);

		int flags = advertisedNodeFlags.get();
		int psm = l2capPsm.get();
		byte[] serviceData = encodeBeaconServiceData(flags, psm, localNodeHash);

		AdvertiseData data = new AdvertiseData.Builder()
				.addServiceUuid(getBleServiceUuid())
				.addServiceData(getBleServiceUuid(), serviceData)
				.setIncludeDeviceName(false)
				.setIncludeTxPowerLevel(false)
				.build();

		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
			try {
				int interval = powerTier == PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND
						? AdvertisingSetParameters.INTERVAL_LOW
						: AdvertisingSetParameters.INTERVAL_MEDIUM;
				int txPower = (powerTier == PulseBatteryManager.PowerTier.ACTIVE_HIGH
						&& (flags & (PulseTunnelProtocol.FLAG_INTERNET_UPLINK
						| PulseTunnelProtocol.NODE_TYPE_COMMUNITY_GATEWAY)) != 0)
						? AdvertisingSetParameters.TX_POWER_HIGH
						: AdvertisingSetParameters.TX_POWER_MEDIUM;
				AdvertisingSetParameters params = new AdvertisingSetParameters.Builder()
						.setLegacyMode(true)
						.setConnectable(true)
						.setScannable(true)
						.setInterval(interval)
						.setTxPowerLevel(txPower)
						.build();
				AdvertisingSetCallback cb = new AdvertisingSetCallback() {
					@Override
					public void onAdvertisingSetStarted(AdvertisingSet advertisingSet, int txPowerLevel, int status) {
						if (status == AdvertisingSetCallback.ADVERTISE_SUCCESS) {
							currentAdvertisingSet = advertisingSet;
							Log.i(TAG, "BLE AdvertisingSet ACTIVE (tier=" + powerTier
									+ ", PSM=" + psm + ", nodeHash=0x" + Integer.toHexString(localNodeHash) + ")");
						} else {
							Log.w(TAG, "BLE AdvertisingSet failed status=" + status);
							advertisingSetCallback = null;
							startLegacyBleAdvertising(advertiser, data, flags, psm);
						}
					}

					@Override
					public void onAdvertisingEnabled(AdvertisingSet advertisingSet, boolean enabled, int status) {
						if (!enabled && running.get() && !pausedForBriar.get() && !yieldedForBrambleSync.get()) {
							try {
								advertisingSet.enableAdvertising(true, 0, 0);
							} catch (Exception ignored) {
							}
						}
					}
				};
				advertisingSetCallback = cb;
				advertiser.startAdvertisingSet(params, data, null, null, null, cb);
				return;
			} catch (Exception e) {
				advertisingSetCallback = null;
				Log.w(TAG, "BLE AdvertisingSet fallback to legacy: " + e.getMessage());
			}
		}

		startLegacyBleAdvertising(advertiser, data, flags, psm);
	}

	private void startLegacyBleAdvertising(BluetoothLeAdvertiser advertiser, AdvertiseData data,
			int flags, int psm) {
		try {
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

			advertiseCallback = new AdvertiseCallback() {
				@Override
				public void onStartSuccess(AdvertiseSettings settingsInEffect) {
					Log.i(TAG, "BLE Advertising ACTIVE (tier=" + powerTier
							+ ", PSM=" + psm + ", nodeHash=0x" + Integer.toHexString(localNodeHash) + ")");
				}

				@Override
				public void onStartFailure(int errorCode) {
					Log.w(TAG, "BLE Advertising failed with errorCode=" + errorCode);
					advertiseCallback = null;
				}
			};
			advertiser.startAdvertising(settings, data, advertiseCallback);
		} catch (Exception e) {
			Log.w(TAG, "Failed to start BLE advertising: " + e.getMessage());
		}
	}

	private synchronized void stopBleAdvertisingOnly(BluetoothLeAdvertiser advertiser) {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && advertisingSetCallback != null) {
			try {
				if (hasAdvertisePermission()) {
					advertiser.stopAdvertisingSet((AdvertisingSetCallback) advertisingSetCallback);
				}
			} catch (Exception ignored) {
			} finally {
				advertisingSetCallback = null;
				currentAdvertisingSet = null;
			}
		}
		if (advertiseCallback != null) {
			try {
				if (hasAdvertisePermission()) {
					advertiser.stopAdvertising(advertiseCallback);
				}
			} catch (Exception ignored) {
			} finally {
				advertiseCallback = null;
			}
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
		long intervalSec = powerTier == PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND ? 90L : 25L;
		bondedProbeFuture = scheduler.scheduleWithFixedDelay(() -> {
			if (handler.getConnectedMeshPeerCount() >= MAX_BT_MESH_PEERS) {
				return;
			}
			probeBondedPhonesPolitely();
		}, 5L, intervalSec, TimeUnit.SECONDS);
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
		long now = System.currentTimeMillis();
		long retryDelayMs = computeScanThrottleRetryDelayMs(now, lastScanStartMs);
		if (retryDelayMs > 0L) {
			if (dutyCycleFuture != null) {
				dutyCycleFuture.cancel(false);
			}
			dutyCycleFuture = scheduler.schedule(
					this::scheduleScanCycle, retryDelayMs, TimeUnit.MILLISECONDS);
			return;
		}
		BluetoothAdapter adapter = getAdapter();
		if (!isAdapterOn(adapter) || !hasScanPermission()) return;
		BluetoothLeScanner scanner;
		try {
			scanner = adapter.getBluetoothLeScanner();
		} catch (Exception e) {
			return;
		}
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
					activeScanMode = -1;
				}
			};
			lastScanStartMs = now;
			activeScanMode = scanMode;
			scanner.startScan(Collections.singletonList(filter), settings, scanCallback);
			String modeLabel = scanMode == ScanSettings.SCAN_MODE_LOW_POWER
					? "SCAN_MODE_LOW_POWER" : "SCAN_MODE_BALANCED";
			Log.i(TAG, "BLE Scanner ACTIVE mode=" + modeLabel + " tier=" + powerTier);
		} catch (Exception e) {
			scanCallback = null;
			activeScanMode = -1;
			Log.w(TAG, "Failed to start BLE scanner: " + e.getMessage());
		}
	}

	private void handleBleScanResult(ScanResult result) {
		if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) return;
		BluetoothDevice dev = result.getDevice();
		if (dev == null) return;
		String bleAddr;
		try {
			bleAddr = dev.getAddress();
		} catch (Exception e) {
			return;
		}
		if (bleAddr == null) return;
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
			if (handler.getConnectedMeshPeerCount() >= MAX_BT_MESH_PEERS) return;

			String peerKey = "node:" + Integer.toHexString(remoteHash);
			int fails = consecutiveFailures.getOrDefault(peerKey, 0);
			long cooldownMs = Math.min(120_000L, 12_000L * (1L << Math.min(3, fails)));
			if (!canAttemptNow(peerKey, cooldownMs)) return;

			if (BuildConfig.DEBUG) {
				Log.i(TAG, "Discovered Pulse BLE peer addr=" + PrivacyUtils.scrubMacAddress(bleAddr)
						+ " rssi=" + rssi + "dBm psm=" + remotePsm
						+ " flags=0x" + Integer.toHexString(remoteFlags));
			}

			if (preferClassicEdr.get() && hasConnectPermission()) {
				try {
					if (dev.getBondState() == BluetoothDevice.BOND_BONDED
							&& dev.getType() != BluetoothDevice.DEVICE_TYPE_LE) {
						if (shouldInitiateBleImmediately(localNodeHash, remoteHash)) {
							if (scheduleRfcommConnect(dev, "rfcomm:" + bleAddr, false, remoteHash)) {
								return;
							}
						} else if (pendingBleFallbacks.add("rfcomm-fb:" + peerKey)) {
							scheduler.schedule(() -> {
								pendingBleFallbacks.remove("rfcomm-fb:" + peerKey);
								if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) {
									return;
								}
								if (handler.isNodeHashConnected(remoteHash)
										|| handler.getConnectedMeshPeerCount() >= MAX_BT_MESH_PEERS) {
									return;
								}
								if (!scheduleRfcommConnect(dev, "rfcomm:" + bleAddr, false, remoteHash)
										&& Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
										&& remotePsm > 0) {
									scheduleBleL2capConnect(dev, remotePsm, peerKey, remoteHash);
								}
							}, BLE_FOLLOWER_FALLBACK_DELAY_MS, TimeUnit.MILLISECONDS);
							return;
						}
					}
				} catch (RuntimeException ignored) {
				}
			}
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && remotePsm > 0) {
				if (shouldInitiateBleImmediately(localNodeHash, remoteHash)) {
					scheduleBleL2capConnect(dev, remotePsm, peerKey, remoteHash);
				} else if (pendingBleFallbacks.add(peerKey)) {
					scheduler.schedule(() -> {
						pendingBleFallbacks.remove(peerKey);
						if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) {
							return;
						}
						if (handler.isNodeHashConnected(remoteHash)
								|| handler.getConnectedMeshPeerCount() >= MAX_BT_MESH_PEERS) {
							return;
						}
						scheduleBleL2capConnect(dev, remotePsm, peerKey, remoteHash);
					}, BLE_FOLLOWER_FALLBACK_DELAY_MS, TimeUnit.MILLISECONDS);
				}
			} else if (hasConnectPermission()) {
				try {
					if (dev.getType() != BluetoothDevice.DEVICE_TYPE_LE) {
						scheduleRfcommConnect(dev, "rfcomm:" + bleAddr, false, remoteHash);
					}
				} catch (RuntimeException ignored) {
				}
			}
		}
	}

	private boolean scheduleBleL2capConnect(BluetoothDevice dev, int psm, String peerKey,
			int remoteHash) {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false;
		if (!canInitiatePeerConnection(false, remoteHash, peerKey)) return false;
		if (!activeConnections.add(peerKey)) return false;

		connectExecutor.execute(() -> {
			if (!running.get() || pausedForBriar.get() || !hasConnectPermission()
					|| handler.getConnectedMeshPeerCount() >= MAX_BT_MESH_PEERS
					|| (remoteHash != 0 && handler.isNodeHashConnected(remoteHash))) {
				activeConnections.remove(peerKey);
				return;
			}
			BluetoothSocket sock = null;
			try {
				if (BuildConfig.DEBUG) {
					Log.i(TAG, "Opening BLE L2CAP CoC discovery/fallback socket to "
							+ PrivacyUtils.scrubMacAddress(dev.getAddress()) + " PSM=" + psm);
				}
				sock = dev.createInsecureL2capChannel(psm);
				sock.connect();
				consecutiveFailures.remove(peerKey);
				handler.onBluetoothStreamConnected(
						peerKey, sock, PulsePeerNode.LinkType.BLUETOOTH_BLE, false);
			} catch (Exception e) {
				int fails = consecutiveFailures.getOrDefault(peerKey, 0) + 1;
				consecutiveFailures.put(peerKey, fails);
				long backoff = Math.min(120_000L, 15_000L * (1L << Math.min(3, fails)));
				nextAllowedAttemptMs.put(peerKey, System.currentTimeMillis() + backoff);
				Log.w(TAG, "BLE L2CAP connect failed to "
						+ PrivacyUtils.scrubMacAddress(dev.getAddress()) + ": " + e.getMessage());
				PulseDiagnosticsStore.recordEvent(app, "BT",
						"L2CAP failed (" + fails + "): " + e.getMessage());
				activeConnections.remove(peerKey);
				closeQuietly(sock);
				// Immediately try Classic EDR RFCOMM on bonded phones when L2CAP reports congestion/failure
				if (preferClassicEdr.get()) {
					scheduler.execute(this::probeBondedPhonesPolitely);
				}
			}
		});
		return true;
	}

	private void probeBondedPhonesPolitely() {
		if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()
				|| !hasConnectPermission()
				|| handler.getConnectedMeshPeerCount() >= MAX_BT_MESH_PEERS) {
			return;
		}
		BluetoothAdapter adapter = getAdapter();
		if (!isAdapterOn(adapter)) return;
		try {
			if (hasScanPermission() && adapter.isDiscovering()) return;
			Set<BluetoothDevice> bonded = adapter.getBondedDevices();
			if (bonded == null || bonded.isEmpty()) return;
			for (BluetoothDevice device : bonded) {
				if (!running.get() || pausedForBriar.get() || yieldedForBrambleSync.get()) break;
				if (handler.getConnectedMeshPeerCount() >= MAX_BT_MESH_PEERS) break;
				if (device.getType() == BluetoothDevice.DEVICE_TYPE_LE) continue;
				if (!isPhoneOrComputerDevice(device)) continue;
				String addr = device.getAddress();
				if (addr == null) continue;
				String key = "rfcomm:" + addr;
				if (activeConnections.contains(key)) continue;
				int fails = consecutiveFailures.getOrDefault(key, 0);
				long backoffMs = Math.min(180_000L, 25_000L * (1L << Math.min(3, fails)));
				if (!canAttemptNow(key, backoffMs)) continue;
				scheduleRfcommConnect(device, key);
			}
		} catch (RuntimeException ignored) {
		}
	}

	boolean canInitiatePeerConnection(boolean isUpgrade, int remoteHash, String peerKey) {
		if (!isUpgrade && handler.getConnectedMeshPeerCount() >= MAX_BT_MESH_PEERS) {
			return false;
		}
		if (!isUpgrade && remoteHash != 0 && handler.isNodeHashConnected(remoteHash)) {
			return false;
		}
		return !activeConnections.contains(peerKey);
	}

	boolean scheduleRfcommConnect(BluetoothDevice device, String peerKey) {
		return scheduleRfcommConnect(device, peerKey, false, 0);
	}

	boolean scheduleRfcommConnect(BluetoothDevice device, String peerKey, boolean isUpgrade) {
		return scheduleRfcommConnect(device, peerKey, isUpgrade, 0);
	}

	boolean scheduleRfcommConnect(BluetoothDevice device, String peerKey,
			boolean isUpgrade, int remoteHash) {
		if (!canInitiatePeerConnection(isUpgrade, remoteHash, peerKey)) return false;
		if (!activeConnections.add(peerKey)) return false;
		nextAllowedAttemptMs.put(peerKey, System.currentTimeMillis() + 20_000L);

		connectExecutor.execute(() -> {
			if (!running.get() || pausedForBriar.get() || !hasConnectPermission()
					|| (!isUpgrade && handler.getConnectedMeshPeerCount() >= MAX_BT_MESH_PEERS)
					|| (!isUpgrade && remoteHash != 0 && handler.isNodeHashConnected(remoteHash))) {
				activeConnections.remove(peerKey);
				return;
			}
			BluetoothSocket sock = null;
			try {
				sock = device.createInsecureRfcommSocketToServiceRecord(PULSE_WAN_RFCOMM_UUID);
				sock.connect();
				consecutiveFailures.remove(peerKey);
				Log.i(TAG, "Connected Classic EDR RFCOMM mesh tunnel to "
						+ PrivacyUtils.scrubMacAddress(device.getAddress()));
				PulseDiagnosticsStore.recordEvent(app, "BT", "Connected Classic EDR RFCOMM");
				handler.onBluetoothStreamConnected(
						peerKey, sock, PulsePeerNode.LinkType.BLUETOOTH_CLASSIC, false);
			} catch (Exception e) {
				int fails = consecutiveFailures.getOrDefault(peerKey, 0) + 1;
				consecutiveFailures.put(peerKey, fails);
				long backoff = Math.min(180_000L, 25_000L * (1L << Math.min(3, fails)));
				nextAllowedAttemptMs.put(peerKey, System.currentTimeMillis() + backoff);
				activeConnections.remove(peerKey);
				closeQuietly(sock);
			}
		});
		return true;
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
		if (adapter == null) {
			scanCallback = null;
			activeScanMode = -1;
			return;
		}
		try {
			if (scanCallback != null && hasScanPermission()) {
				BluetoothLeScanner sc = adapter.getBluetoothLeScanner();
				if (sc != null) sc.stopScan(scanCallback);
			}
		} catch (Exception ignored) {
		} finally {
			scanCallback = null;
			activeScanMode = -1;
		}
	}

	private synchronized void stopBleDiscoveryInternal() {
		BluetoothAdapter adapter = getAdapter();
		if (adapter != null) {
			try {
				BluetoothLeAdvertiser adv = adapter.getBluetoothLeAdvertiser();
				if (adv != null) {
					stopBleAdvertisingOnly(adv);
				}
			} catch (Exception ignored) {
			}
		}
		advertiseCallback = null;
		advertisingSetCallback = null;
		currentAdvertisingSet = null;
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
