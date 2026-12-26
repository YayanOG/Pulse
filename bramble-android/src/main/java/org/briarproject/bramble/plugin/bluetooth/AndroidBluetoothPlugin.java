package org.briarproject.bramble.plugin.bluetooth;

import android.annotation.SuppressLint;
import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;

import org.briarproject.bramble.api.plugin.Backoff;
import org.briarproject.bramble.api.plugin.PluginCallback;
import org.briarproject.bramble.api.plugin.PluginException;
import org.briarproject.bramble.api.plugin.duplex.DuplexTransportConnection;
import org.briarproject.bramble.api.system.AndroidExecutor;
import org.briarproject.bramble.api.system.Clock;
import org.briarproject.bramble.util.AndroidUtils;
import org.briarproject.bramble.util.IoUtils;
import org.briarproject.nullsafety.MethodsNotNullByDefault;
import org.briarproject.nullsafety.ParametersNotNullByDefault;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.logging.Logger;

import javax.annotation.Nullable;

import static android.bluetooth.BluetoothAdapter.ACTION_DISCOVERY_FINISHED;
import static android.bluetooth.BluetoothAdapter.ACTION_DISCOVERY_STARTED;
import static android.bluetooth.BluetoothAdapter.ACTION_SCAN_MODE_CHANGED;
import static android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED;
import static android.bluetooth.BluetoothAdapter.EXTRA_SCAN_MODE;
import static android.bluetooth.BluetoothAdapter.EXTRA_STATE;
import static android.bluetooth.BluetoothAdapter.SCAN_MODE_CONNECTABLE;
import static android.bluetooth.BluetoothAdapter.SCAN_MODE_CONNECTABLE_DISCOVERABLE;
import static android.bluetooth.BluetoothAdapter.SCAN_MODE_NONE;
import static android.bluetooth.BluetoothAdapter.STATE_OFF;
import static android.bluetooth.BluetoothAdapter.STATE_ON;
import static android.bluetooth.BluetoothDevice.ACTION_FOUND;
import static android.bluetooth.BluetoothDevice.DEVICE_TYPE_LE;
import static android.bluetooth.BluetoothDevice.EXTRA_DEVICE;
import static java.util.Collections.shuffle;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.logging.Level.INFO;
import static java.util.logging.Level.WARNING;
import static java.util.logging.Logger.getLogger;
import static org.briarproject.bramble.util.AndroidUtils.hasBtConnectPermission;
import static org.briarproject.bramble.util.AndroidUtils.registerReceiver;
import static org.briarproject.bramble.util.LogUtils.logException;
import static org.briarproject.bramble.util.PrivacyUtils.scrubMacAddress;

@MethodsNotNullByDefault
@ParametersNotNullByDefault
@SuppressLint("MissingPermission")
class AndroidBluetoothPlugin extends
		AbstractBluetoothPlugin<BluetoothSocket, BluetoothServerSocket> {

	private static final Logger LOG =
			getLogger(AndroidBluetoothPlugin.class.getName());

	private static final int MAX_DISCOVERY_MS = 10_000;

	private final AndroidExecutor androidExecutor;
	private final Application app;
	private final Clock clock;

	private volatile BluetoothStateReceiver receiver = null;

	// Non-null if the plugin started successfully
	private volatile BluetoothAdapter adapter = null;
	private volatile boolean stopDiscoverAndConnect;
	private final Set<String> knownPeerAddresses =
			Collections.synchronizedSet(new HashSet<>());
	private final Set<String> meshManagedAddresses =
			Collections.synchronizedSet(new HashSet<>());
	private final ConcurrentHashMap<String, Long> unknownAddrCooldowns =
			new ConcurrentHashMap<>();
	private final Semaphore unknownProbeSemaphore = new Semaphore(1);

	AndroidBluetoothPlugin(BluetoothConnectionLimiter connectionLimiter,
			BluetoothConnectionFactory<BluetoothSocket> connectionFactory,
			Executor ioExecutor,
			Executor wakefulIoExecutor,
			SecureRandom secureRandom,
			AndroidExecutor androidExecutor,
			Application app,
			Clock clock,
			Backoff backoff,
			PluginCallback callback,
			long maxLatency,
			int maxIdleTime) {
		super(connectionLimiter, connectionFactory, ioExecutor,
				wakefulIoExecutor, secureRandom, backoff, callback,
				maxLatency, maxIdleTime);
		this.androidExecutor = androidExecutor;
		this.app = app;
		this.clock = clock;
	}

	@Override
	protected boolean isBluetoothAccessible() {
		if (!hasBtConnectPermission(app)) return false;
		if (Build.VERSION.SDK_INT >= 31) {
			return app.checkPermission(
					android.Manifest.permission.BLUETOOTH_SCAN,
					android.os.Process.myPid(),
					android.os.Process.myUid()) == PackageManager.PERMISSION_GRANTED;
		}
		return true;
	}

	@Override
	public void start() throws PluginException {
		super.start();
		// Listen for changes to the Bluetooth state
		IntentFilter filter = new IntentFilter();
		filter.addAction(ACTION_STATE_CHANGED);
		filter.addAction(ACTION_SCAN_MODE_CHANGED);
		receiver = new BluetoothStateReceiver();
		registerReceiver(app, receiver, filter, true);
	}

	@Override
	public void stop() {
		super.stop();
		if (receiver != null) {
			try {
				app.unregisterReceiver(receiver);
			} catch (IllegalArgumentException ignored) {
			}
			receiver = null;
		}
	}

	@Override
	void initialiseAdapter() throws IOException {
		// BluetoothAdapter.getDefaultAdapter() must be called on a thread
		// with a message queue, so submit it to the AndroidExecutor
		try {
			adapter = androidExecutor.runOnBackgroundThread(
					BluetoothAdapter::getDefaultAdapter).get();
		} catch (InterruptedException | ExecutionException e) {
			throw new IOException(e);
		}
		if (adapter == null)
			throw new IOException("Bluetooth is not supported");
	}

	@Override
	boolean isAdapterEnabled() {
		try {
			return adapter != null && adapter.isEnabled();
		} catch (SecurityException e) {
			return false;
		}
	}

	@Override
	@Nullable
	String getBluetoothAddress() {
		if (adapter == null) return null;
		String address = AndroidUtils.getBluetoothAddress(app, adapter);
		return address.isEmpty() ? null : address;
	}

	@Override
	BluetoothServerSocket openServerSocket(String uuid) throws IOException {
		if (adapter == null || !isBluetoothAccessible()) {
			throw new IOException("Bluetooth not accessible");
		}
		try {
			return adapter.listenUsingInsecureRfcommWithServiceRecord(
					"RFCOMM", UUID.fromString(uuid));
		} catch (SecurityException e) {
			throw new IOException(e);
		}
	}

	@Override
	void tryToClose(@Nullable BluetoothServerSocket ss) {
		IoUtils.tryToClose(ss, LOG, WARNING);
	}

	@Override
	DuplexTransportConnection acceptConnection(BluetoothServerSocket ss)
			throws IOException {
		return connectionFactory.wrapSocket(this, ss.accept());
	}

	@Override
	boolean isValidAddress(String address) {
		return BluetoothAdapter.checkBluetoothAddress(address);
	}

	@Override
	DuplexTransportConnection connectTo(String address, String uuid)
			throws IOException {
		if (adapter == null || !isBluetoothAccessible()) {
			throw new IOException("Bluetooth not accessible");
		}
		BluetoothDevice d = adapter.getRemoteDevice(address);
		UUID u = UUID.fromString(uuid);
		BluetoothSocket s = null;
		try {
			s = d.createInsecureRfcommSocketToServiceRecord(u);
			s.connect();
			return connectionFactory.wrapSocket(this, s);
		} catch (SecurityException e) {
			IoUtils.tryToClose(s, LOG, WARNING);
			throw new IOException(e);
		} catch (IOException e) {
			IoUtils.tryToClose(s, LOG, WARNING);
			throw e;
		} catch (NullPointerException e) {
			// BluetoothSocket#connect() may throw an NPE under unknown
			// circumstances
			IoUtils.tryToClose(s, LOG, WARNING);
			throw new IOException(e);
		}
	}

	@Override
	public void registerKnownPeerAddress(String address) {
		if (isValidAddress(address)) {
			knownPeerAddresses.add(address);
		}
	}

	@Override
	public void setPeerAddressMeshManaged(String address, boolean active) {
		if (!isValidAddress(address)) return;
		if (active) meshManagedAddresses.add(address);
		else meshManagedAddresses.remove(address);
	}

	@Override
	@Nullable
	protected DuplexTransportConnection connectToUnknownAddress(String uuid) {
		if (adapter == null || !isAdapterEnabled() || !isBluetoothAccessible()
				|| isDiscovering()) {
			return null;
		}
		try {
			UUID.fromString(uuid);
		} catch (IllegalArgumentException e) {
			return null;
		}
		Set<String> activeMeshSnapshot;
		synchronized (meshManagedAddresses) {
			activeMeshSnapshot = new HashSet<>(meshManagedAddresses);
		}
		List<String> knownCandidates = new ArrayList<>();
		synchronized (knownPeerAddresses) {
			for (String addr : knownPeerAddresses) {
				if (!activeMeshSnapshot.contains(addr)) {
					knownCandidates.add(addr);
				}
			}
		}
		List<String> bondedFallback = new ArrayList<>();
		try {
			Collection<BluetoothDevice> bonded = adapter.getBondedDevices();
			if (bonded != null) {
				for (BluetoothDevice d : bonded) {
					if (isCandidatePhoneOrComputer(d)) {
						String addr = d.getAddress();
						if (isValidAddress(addr)
								&& !activeMeshSnapshot.contains(addr)
								&& !knownCandidates.contains(addr)
								&& !bondedFallback.contains(addr)) {
							bondedFallback.add(addr);
						}
					}
				}
			}
		} catch (SecurityException e) {
			logException(LOG, WARNING, e);
		}
		long now = clock.currentTimeMillis();
		for (String address : knownCandidates) {
			String key = "known:" + address;
			Long nextAllowed = unknownAddrCooldowns.get(key);
			if (nextAllowed != null && now < nextAllowed) continue;
			unknownAddrCooldowns.put(key, now + 45_000L);
			try {
				if (LOG.isLoggable(INFO)) {
					LOG.info("Probing known Pulse peer address "
							+ scrubMacAddress(address) + " for BT sync");
				}
				DuplexTransportConnection conn = connectTo(address, uuid);
				unknownAddrCooldowns.remove(key);
				return conn;
			} catch (IOException ignored) {
			}
		}
		if (!unknownProbeSemaphore.tryAcquire()) {
			return null;
		}
		try {
			shuffle(bondedFallback);
			for (String address : bondedFallback) {
				String key = "addr:" + address;
				Long nextAllowed = unknownAddrCooldowns.get(key);
				if (nextAllowed != null && now < nextAllowed) continue;
				unknownAddrCooldowns.put(key, now + 180_000L);
				try {
					if (LOG.isLoggable(INFO)) {
						LOG.info("Probing bonded candidate "
								+ scrubMacAddress(address) + " for BT sync");
					}
					DuplexTransportConnection conn = connectTo(address, uuid);
					unknownAddrCooldowns.remove(key);
					knownPeerAddresses.add(address);
					return conn;
				} catch (IOException ignored) {
					break;
				}
			}
		} finally {
			unknownProbeSemaphore.release();
		}
		return null;
	}

	@Override
	@Nullable
	DuplexTransportConnection discoverAndConnect(String uuid) {
		if (adapter == null) return null;
		if (!discoverSemaphore.tryAcquire()) {
			LOG.info("Discover already running");
			return null;
		}
		try {
			stopDiscoverAndConnect = false;
			for (String address : discoverDevices()) {
				if (stopDiscoverAndConnect) {
					break;
				}
				try {
					if (LOG.isLoggable(INFO))
						LOG.info("Connecting to " + scrubMacAddress(address));
					return connectTo(address, uuid);
				} catch (IOException e) {
					if (LOG.isLoggable(INFO)) {
						LOG.info("Could not connect to "
								+ scrubMacAddress(address));
					}
				}
			}
		} finally {
			discoverSemaphore.release();
		}
		LOG.info("Could not connect to any devices");
		return null;
	}

	@Override
	public void stopDiscoverAndConnect() {
		stopDiscoverAndConnect = true;
		if (adapter != null) {
			try {
				adapter.cancelDiscovery();
			} catch (SecurityException e) {
				logException(LOG, WARNING, e);
			}
		}
	}

	private static boolean isCandidatePhoneOrComputer(BluetoothDevice d) {
		try {
			if (d.getType() == DEVICE_TYPE_LE) return false;
			BluetoothClass bc = d.getBluetoothClass();
			if (bc == null) return true;
			int major = bc.getMajorDeviceClass();
			return major == BluetoothClass.Device.Major.PHONE
					|| major == BluetoothClass.Device.Major.COMPUTER
					|| major == BluetoothClass.Device.Major.UNCATEGORIZED;
		} catch (SecurityException e) {
			return false;
		}
	}

	private Collection<String> discoverDevices() {
		List<String> addresses = new ArrayList<>();
		// Seed bonded phones/computers first so paired peers connect without SDP starvation
		try {
			Collection<BluetoothDevice> bonded = adapter.getBondedDevices();
			if (bonded != null) {
				List<String> bondedPhones = new ArrayList<>();
				for (BluetoothDevice d : bonded) {
					if (isCandidatePhoneOrComputer(d)) {
						String addr = d.getAddress();
						if (!bondedPhones.contains(addr)) bondedPhones.add(addr);
					}
				}
				shuffle(bondedPhones);
				addresses.addAll(bondedPhones);
			}
		} catch (SecurityException e) {
			logException(LOG, WARNING, e);
		}
		BlockingQueue<Intent> intents = new LinkedBlockingQueue<>();
		DiscoveryReceiver receiver = new DiscoveryReceiver(intents);
		IntentFilter filter = new IntentFilter();
		filter.addAction(ACTION_DISCOVERY_STARTED);
		filter.addAction(ACTION_DISCOVERY_FINISHED);
		filter.addAction(ACTION_FOUND);
		registerReceiver(app, receiver, filter, true);
		List<String> discovered = new ArrayList<>();
		try {
			if (adapter.startDiscovery()) {
				long now = clock.currentTimeMillis();
				long end = now + MAX_DISCOVERY_MS;
				while (now < end && !stopDiscoverAndConnect) {
					Intent i = intents.poll(end - now, MILLISECONDS);
					if (i == null) break;
					String action = i.getAction();
					if (ACTION_DISCOVERY_STARTED.equals(action)) {
						LOG.info("Discovery started");
					} else if (ACTION_DISCOVERY_FINISHED.equals(action)) {
						LOG.info("Discovery finished");
						break;
					} else if (ACTION_FOUND.equals(action)) {
						BluetoothDevice d = i.getParcelableExtra(EXTRA_DEVICE);
						if (d != null && isCandidatePhoneOrComputer(d)) {
							String address = d.getAddress();
							if (LOG.isLoggable(INFO))
								LOG.info("Discovered " +
										scrubMacAddress(address));
							if (!discovered.contains(address) &&
									!addresses.contains(address)) {
								discovered.add(address);
							}
						}
					}
					now = clock.currentTimeMillis();
				}
			} else {
				LOG.info("Could not start discovery");
			}
		} catch (SecurityException e) {
			logException(LOG, WARNING, e);
		} catch (InterruptedException e) {
			LOG.info("Interrupted while discovering devices");
			Thread.currentThread().interrupt();
		} finally {
			LOG.info("Cancelling discovery");
			try {
				adapter.cancelDiscovery();
			} catch (SecurityException ignored) {
			}
			app.unregisterReceiver(receiver);
		}
		// Shuffle newly discovered addresses and prepend before bonded fallback if any,
		// or append after bonded; shuffling discovered avoids always retrying one first.
		shuffle(discovered);
		discovered.addAll(addresses);
		return discovered;
	}

	private class BluetoothStateReceiver extends BroadcastReceiver {

		@Override
		public void onReceive(Context ctx, Intent intent) {
			int state = intent.getIntExtra(EXTRA_STATE, 0);
			if (state == STATE_ON) onAdapterEnabled();
			else if (state == STATE_OFF) onAdapterDisabled();
			int scanMode = intent.getIntExtra(EXTRA_SCAN_MODE, 0);
			if (scanMode == SCAN_MODE_NONE) {
				LOG.info("Scan mode: None");
			} else if (scanMode == SCAN_MODE_CONNECTABLE) {
				LOG.info("Scan mode: Connectable");
			} else if (scanMode == SCAN_MODE_CONNECTABLE_DISCOVERABLE) {
				LOG.info("Scan mode: Discoverable");
			}
		}
	}

	private static class DiscoveryReceiver extends BroadcastReceiver {

		private final BlockingQueue<Intent> intents;

		private DiscoveryReceiver(BlockingQueue<Intent> intents) {
			this.intents = intents;
		}

		@Override
		public void onReceive(Context ctx, Intent intent) {
			intents.add(intent);
		}
	}
}
