package org.pulse.mesh.net;

import android.annotation.SuppressLint;
import android.app.Application;
import android.bluetooth.BluetoothAdapter;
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
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.ParcelUuid;

import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import javax.annotation.Nullable;

import static java.util.logging.Level.INFO;
import static java.util.logging.Level.WARNING;

/**
 * Pure Bluetooth transport for Pulse WAN mesh (RFCOMM data channel + BLE discovery).
 * Uses a dedicated Pulse WAN UUID so Briar's classic Bramble Bluetooth UUIDs remain
 * 100% untouched for retroactive compatibility.
 * Works even when Wi-Fi and Mobile Data are completely disabled.
 */
@SuppressLint("MissingPermission")
public class PulseBluetoothTransport {

	private static final Logger LOG = Logger.getLogger(PulseBluetoothTransport.class.getName());

	public static final UUID PULSE_WAN_RFCOMM_UUID =
			UUID.fromString("d8a4ea10-7c21-4f9b-9b1e-50554c534501");
	public static final ParcelUuid PULSE_BLE_SERVICE_UUID =
			ParcelUuid.fromString("00005055-0000-1000-8000-00805F9B34FB");

	public interface SocketHandler {
		void onBluetoothStreamConnected(String address, BluetoothSocket socket, boolean incoming);
	}

	private final Application app;
	private final SocketHandler handler;
	private final AtomicBoolean running = new AtomicBoolean(false);
	private final Set<String> activeAddresses = Collections.newSetFromMap(new ConcurrentHashMap<>());
	private final ExecutorService ioExecutor = Executors.newCachedThreadPool();
	private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

	@Nullable
	private volatile BluetoothServerSocket serverSocket;
	@Nullable
	private volatile AdvertiseCallback advertiseCallback;
	@Nullable
	private volatile ScanCallback scanCallback;

	public PulseBluetoothTransport(Application app, SocketHandler handler) {
		this.app = app;
		this.handler = handler;
	}

	public void start() {
		if (!running.compareAndSet(false, true)) return;
		ioExecutor.execute(this::acceptLoop);
		scheduler.scheduleWithFixedDelay(this::probeNearbyPeers, 2, 18, TimeUnit.SECONDS);
		startBleDiscovery();
	}

	public void stop() {
		if (!running.compareAndSet(true, false)) return;
		stopBleDiscovery();
		try {
			if (serverSocket != null) serverSocket.close();
		} catch (IOException ignored) {
		}
		activeAddresses.clear();
		scheduler.shutdownNow();
		ioExecutor.shutdownNow();
	}

	public void markDisconnected(String address) {
		if (address != null) activeAddresses.remove(address);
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
		return true;
	}

	private boolean hasAdvertisePermission() {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
			return ContextCompat.checkSelfPermission(app, "android.permission.BLUETOOTH_ADVERTISE")
					== PackageManager.PERMISSION_GRANTED;
		}
		return true;
	}

	private void acceptLoop() {
		while (running.get()) {
			try {
				BluetoothAdapter adapter = getAdapter();
				if (adapter == null || !adapter.isEnabled() || !hasConnectPermission()) {
					Thread.sleep(4000);
					continue;
				}
				serverSocket = adapter.listenUsingInsecureRfcommWithServiceRecord(
						"PulseMeshWAN", PULSE_WAN_RFCOMM_UUID);
				LOG.log(INFO, "Pulse Bluetooth WAN listening on RFCOMM");
				while (running.get() && adapter.isEnabled()) {
					BluetoothSocket sock = serverSocket.accept();
					String addr = sock.getRemoteDevice().getAddress();
					if (activeAddresses.add(addr)) {
						ioExecutor.execute(() -> handler.onBluetoothStreamConnected(addr, sock, true));
					} else {
						try {
							sock.close();
						} catch (IOException ignored) {
						}
					}
				}
			} catch (SecurityException se) {
				LOG.log(WARNING, "Missing Bluetooth connect permission", se);
				sleepQuietly(5000);
			} catch (Exception e) {
				sleepQuietly(3000);
			}
		}
	}

	private void probeNearbyPeers() {
		if (!running.get() || !hasConnectPermission()) return;
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null || !adapter.isEnabled()) return;
		try {
			Set<BluetoothDevice> bonded = adapter.getBondedDevices();
			if (bonded == null) return;
			for (BluetoothDevice device : bonded) {
				if (!running.get()) break;
				String addr = device.getAddress();
				if (activeAddresses.contains(addr)) continue;
				ioExecutor.execute(() -> connectToDevice(device));
			}
		} catch (SecurityException ignored) {
		}
	}

	private void connectToDevice(BluetoothDevice device) {
		if (!running.get() || !hasConnectPermission()) return;
		String addr = device.getAddress();
		if (!activeAddresses.add(addr)) return;
		BluetoothSocket sock = null;
		try {
			sock = device.createInsecureRfcommSocketToServiceRecord(PULSE_WAN_RFCOMM_UUID);
			sock.connect();
			handler.onBluetoothStreamConnected(addr, sock, false);
		} catch (Exception e) {
			activeAddresses.remove(addr);
			if (sock != null) {
				try {
					sock.close();
				} catch (IOException ignored) {
				}
			}
		}
	}

	private void startBleDiscovery() {
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null || !adapter.isEnabled()) return;
		if (hasAdvertisePermission()) {
			try {
				BluetoothLeAdvertiser advertiser = adapter.getBluetoothLeAdvertiser();
				if (advertiser != null) {
					AdvertiseSettings settings = new AdvertiseSettings.Builder()
							.setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
							.setConnectable(true)
							.setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
							.build();
					AdvertiseData data = new AdvertiseData.Builder()
							.addServiceUuid(PULSE_BLE_SERVICE_UUID)
							.setIncludeDeviceName(false)
							.build();
					advertiseCallback = new AdvertiseCallback() {
					};
					advertiser.startAdvertising(settings, data, advertiseCallback);
				}
			} catch (Exception ignored) {
			}
		}
		if (hasScanPermission()) {
			try {
				BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
				if (scanner != null) {
					ScanFilter filter = new ScanFilter.Builder()
							.setServiceUuid(PULSE_BLE_SERVICE_UUID)
							.build();
					ScanSettings settings = new ScanSettings.Builder()
							.setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
							.build();
					scanCallback = new ScanCallback() {
						@Override
						public void onScanResult(int callbackType, ScanResult result) {
							BluetoothDevice dev = result.getDevice();
							if (dev != null && !activeAddresses.contains(dev.getAddress())) {
								ioExecutor.execute(() -> connectToDevice(dev));
							}
						}
					};
					scanner.startScan(Collections.singletonList(filter), settings, scanCallback);
				}
			} catch (Exception ignored) {
			}
		}
	}

	private void stopBleDiscovery() {
		BluetoothAdapter adapter = getAdapter();
		if (adapter == null) return;
		try {
			if (advertiseCallback != null && hasAdvertisePermission()) {
				BluetoothLeAdvertiser adv = adapter.getBluetoothLeAdvertiser();
				if (adv != null) adv.stopAdvertising(advertiseCallback);
			}
			if (scanCallback != null && hasScanPermission()) {
				BluetoothLeScanner sc = adapter.getBluetoothLeScanner();
				if (sc != null) sc.stopScan(scanCallback);
			}
		} catch (Exception ignored) {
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
