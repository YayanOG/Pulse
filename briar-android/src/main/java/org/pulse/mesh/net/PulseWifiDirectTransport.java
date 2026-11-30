package org.pulse.mesh.net;

import android.annotation.SuppressLint;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo;
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest;
import android.os.Build;
import android.os.Looper;
import android.util.Log;

import org.briarproject.bramble.util.AndroidUtils;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.annotation.Nullable;

import androidx.core.content.ContextCompat;

/**
 * Automatic Wi-Fi Direct ("Modo Turbo Automático") transport.
 * Synchronously binds the local TCP server socket before registering the DNS-SD
 * service (_pulsemesh._tcp) so the advertised port is always valid (>0), tracks
 * WIFI_P2P_CONNECTION_CHANGED_ACTION broadcasts, and establishes direct P2P TCP links.
 */
@SuppressLint("MissingPermission")
public class PulseWifiDirectTransport {

	private static final String TAG = "PulseWifiP2P";
	private static final String SERVICE_INSTANCE = "PulseMeshTurbo";
	private static final String SERVICE_TYPE = "_pulsemesh._tcp";

	public interface TunnelAcceptedListener {
		void onWifiDirectSocketAccepted(Socket socket, String authToken);
	}

	private static final class DiscoveredP2pPeer {
		final String deviceAddress;
		final int port;
		final String token;
		final String nodeId;

		DiscoveredP2pPeer(String deviceAddress, int port, String token, String nodeId) {
			this.deviceAddress = deviceAddress;
			this.port = port;
			this.token = token;
			this.nodeId = nodeId;
		}
	}

	private final Application app;
	private final String localNodeId;
	private final TunnelAcceptedListener listener;
	private final AtomicBoolean running = new AtomicBoolean(false);
	private final AtomicBoolean pausedForBriar = new AtomicBoolean(false);
	private final AtomicBoolean p2pInitialized = new AtomicBoolean(false);
	private volatile PulseBatteryManager.PowerTier powerTier =
			PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND;
	private final ExecutorService executor = new ThreadPoolExecutor(
			1, 16, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(),
			r -> {
				Thread t = new Thread(r, "PulseWifiP2P");
				t.setDaemon(true);
				return t;
			},
			new ThreadPoolExecutor.CallerRunsPolicy());
	private final String localAuthToken;
	private final Map<String, DiscoveredP2pPeer> discoveredPeers = new ConcurrentHashMap<>();
	private final Set<String> activeP2pTargets =
			Collections.newSetFromMap(new ConcurrentHashMap<>());
	private final Map<String, Long> p2pConnectCooldown = new ConcurrentHashMap<>();

	@Nullable
	private volatile WifiP2pManager p2pManager;
	@Nullable
	private volatile WifiP2pManager.Channel channel;
	@Nullable
	private volatile ServerSocket serverSocket;
	@Nullable
	private volatile BroadcastReceiver p2pReceiver;
	private volatile int listeningPort = 0;
	private volatile int advertisedFlags = 0;
	@Nullable
	private volatile String groupOwnerAddress;

	public PulseWifiDirectTransport(Application app, String localNodeId,
			TunnelAcceptedListener listener) {
		this.app = app;
		this.localNodeId = localNodeId;
		this.listener = listener;
		byte[] rnd = new byte[16];
		new SecureRandom().nextBytes(rnd);
		StringBuilder sb = new StringBuilder(32);
		for (byte b : rnd) sb.append(String.format("%02x", b));
		this.localAuthToken = sb.toString();
	}

	public boolean isWifiHardwareEnabled() {
		try {
			WifiManager wm = (WifiManager) app.getApplicationContext()
					.getSystemService(Context.WIFI_SERVICE);
			return wm != null && wm.isWifiEnabled();
		} catch (Exception e) {
			return false;
		}
	}

	public int getListeningPort() {
		return listeningPort;
	}

	public String getLocalAuthToken() {
		return localAuthToken;
	}

	@Nullable
	public String getGroupOwnerAddress() {
		return groupOwnerAddress;
	}

	public boolean hasP2pPermission() {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
			return ContextCompat.checkSelfPermission(app, "android.permission.NEARBY_WIFI_DEVICES")
					== PackageManager.PERMISSION_GRANTED;
		}
		return ContextCompat.checkSelfPermission(app, "android.permission.ACCESS_FINE_LOCATION")
				== PackageManager.PERMISSION_GRANTED;
	}

	public void start(int initialFlags) {
		this.advertisedFlags = initialFlags;
		if (!running.compareAndSet(false, true)) {
			ensureActive(initialFlags);
			return;
		}
		// Bind TCP listener synchronously FIRST so listeningPort > 0 before DNS-SD registration!
		bindServerSocketSync();
		registerP2pReceiver();
		if (!pausedForBriar.get() && shouldRunP2pDiscovery()) {
			initOrRefreshWifiP2p(true);
		}
	}

	public void ensureActive(int updatedFlags) {
		boolean flagsChanged = this.advertisedFlags != updatedFlags;
		this.advertisedFlags = updatedFlags;
		if (!running.get() || pausedForBriar.get()) return;
		if (serverSocket == null || serverSocket.isClosed()) {
			bindServerSocketSync();
		}
		if (shouldRunP2pDiscovery() && (!p2pInitialized.get() || flagsChanged)) {
			initOrRefreshWifiP2p(flagsChanged);
		}
	}

	public void setPowerTier(PulseBatteryManager.PowerTier tier) {
		if (tier == null || this.powerTier == tier) return;
		this.powerTier = tier;
		if (!running.get() || pausedForBriar.get()) return;
		if (shouldRunP2pDiscovery() && !p2pInitialized.get()) {
			initOrRefreshWifiP2p(false);
		}
	}

	public void setPausedForBriarHandshake(boolean paused) {
		boolean changed = pausedForBriar.getAndSet(paused) != paused;
		if (!changed) return;
		if (paused) {
			try {
				if (p2pManager != null && channel != null && hasP2pPermission()) {
					p2pManager.clearServiceRequests(channel, null);
					p2pManager.stopPeerDiscovery(channel, null);
				}
			} catch (Exception ignored) {
			}
			p2pInitialized.set(false);
		} else if (running.get() && shouldRunP2pDiscovery()) {
			initOrRefreshWifiP2p(false);
		}
	}

	private boolean shouldRunP2pDiscovery() {
		boolean isBase = (advertisedFlags & (PulseTunnelProtocol.NODE_TYPE_COMMUNITY_GATEWAY
				| PulseTunnelProtocol.FLAG_INTERNET_UPLINK)) != 0;
		return isBase || powerTier != PulseBatteryManager.PowerTier.LOW_POWER_BACKGROUND;
	}

	public void stop() {
		if (!running.compareAndSet(true, false)) return;
		unregisterP2pReceiver();
		try {
			if (serverSocket != null) serverSocket.close();
		} catch (IOException ignored) {
		}
		try {
			if (p2pManager != null && channel != null && hasP2pPermission()) {
				p2pManager.clearLocalServices(channel, null);
				p2pManager.clearServiceRequests(channel, null);
			}
		} catch (Exception ignored) {
		}
		p2pInitialized.set(false);
		executor.shutdownNow();
	}

	private synchronized void bindServerSocketSync() {
		if (serverSocket != null && !serverSocket.isClosed() && listeningPort > 0) return;
		try {
			serverSocket = new ServerSocket(0);
			listeningPort = serverSocket.getLocalPort();
			Log.i(TAG, "Pulse Wi-Fi Direct TCP Turbo server listening on port " + listeningPort);
			executor.execute(() -> {
				while (running.get() && serverSocket != null && !serverSocket.isClosed()) {
					try {
						Socket s = serverSocket.accept();
						executor.execute(() -> handleIncomingSocket(s));
					} catch (IOException e) {
						if (!running.get()) break;
						try {
							Thread.sleep(500);
						} catch (InterruptedException ie) {
							Thread.currentThread().interrupt();
							break;
						}
					}
				}
			});
		} catch (IOException e) {
			Log.w(TAG, "Failed to bind Wi-Fi Direct TCP server: " + e.getMessage());
		}
	}

	private void registerP2pReceiver() {
		try {
			p2pReceiver = new BroadcastReceiver() {
				@Override
				public void onReceive(Context context, Intent intent) {
					if (!running.get()) return;
					String action = intent.getAction();
					if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(action)) {
						requestConnectionInfoAndConnectIfClient();
					} else if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(action)) {
						int state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1);
						if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
							initOrRefreshWifiP2p(false);
						}
					}
				}
			};
			IntentFilter f = new IntentFilter();
			f.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
			f.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
			AndroidUtils.registerReceiver(app, p2pReceiver, f, true);
		} catch (Exception ignored) {
		}
	}

	private void unregisterP2pReceiver() {
		if (p2pReceiver != null) {
			try {
				app.unregisterReceiver(p2pReceiver);
			} catch (Exception ignored) {
			}
			p2pReceiver = null;
		}
	}

	private void handleIncomingSocket(Socket s) {
		try {
			s.setSoTimeout(30_000);
			s.setTcpNoDelay(true);
			DataInputStream dis = new DataInputStream(s.getInputStream());
			String token = dis.readUTF();
			DataOutputStream dos = new DataOutputStream(s.getOutputStream());
			if (!localAuthToken.equals(token)) {
				dos.writeBoolean(false);
				dos.flush();
				s.close();
				return;
			}
			dos.writeBoolean(true);
			dos.flush();
			Log.i(TAG, "Accepted authenticated Wi-Fi Direct Turbo socket from "
					+ s.getRemoteSocketAddress());
			listener.onWifiDirectSocketAccepted(s, token);
		} catch (IOException e) {
			try {
				s.close();
			} catch (IOException ignored) {
			}
		}
	}

	@Nullable
	public Socket connectToPeerDirect(String host, int port, String remoteToken) {
		if (!isWifiHardwareEnabled() || host == null || host.isEmpty() || port <= 0) {
			return null;
		}
		try {
			Socket s = new Socket();
			s.connect(new InetSocketAddress(host, port), 5_000);
			s.setSoTimeout(30_000);
			s.setTcpNoDelay(true);
			DataOutputStream dos = new DataOutputStream(s.getOutputStream());
			dos.writeUTF(remoteToken);
			dos.flush();
			DataInputStream dis = new DataInputStream(s.getInputStream());
			if (dis.readBoolean()) {
				Log.i(TAG, "Connected outgoing Wi-Fi Direct Turbo socket to " + host + ":" + port);
				return s;
			}
			s.close();
		} catch (IOException ignored) {
		}
		return null;
	}

	private synchronized void initOrRefreshWifiP2p(boolean forceRefreshService) {
		if (!isWifiHardwareEnabled() || !hasP2pPermission() || listeningPort <= 0) return;
		try {
			if (p2pManager == null) {
				p2pManager = (WifiP2pManager) app.getSystemService(Context.WIFI_P2P_SERVICE);
			}
			if (p2pManager == null) return;
			if (channel == null) {
				channel = p2pManager.initialize(app, Looper.getMainLooper(), null);
			}
			if (channel == null) return;

			Map<String, String> record = new HashMap<>();
			record.put("port", String.valueOf(listeningPort));
			record.put("tok", localAuthToken);
			record.put("node", localNodeId);
			record.put("flags", String.valueOf(advertisedFlags));
			WifiP2pDnsSdServiceInfo serviceInfo = WifiP2pDnsSdServiceInfo.newInstance(
					SERVICE_INSTANCE, SERVICE_TYPE, record);

			if (forceRefreshService && p2pInitialized.get()) {
				p2pManager.clearLocalServices(channel, new WifiP2pManager.ActionListener() {
					@Override
					public void onSuccess() {
						registerLocalServiceAndDiscover(serviceInfo);
					}

					@Override
					public void onFailure(int reason) {
						registerLocalServiceAndDiscover(serviceInfo);
					}
				});
			} else if (!p2pInitialized.get()) {
				registerLocalServiceAndDiscover(serviceInfo);
			}
		} catch (Exception e) {
			Log.w(TAG, "Wi-Fi Direct DNS-SD init warning: " + e.getMessage());
		}
	}

	private void registerLocalServiceAndDiscover(WifiP2pDnsSdServiceInfo serviceInfo) {
		if (p2pManager == null || channel == null || !hasP2pPermission()) return;
		try {
			p2pManager.addLocalService(channel, serviceInfo, new WifiP2pManager.ActionListener() {
				@Override
				public void onSuccess() {
					Log.i(TAG, "Wi-Fi Direct DNS-SD local service registered (" + SERVICE_INSTANCE
							+ " port=" + listeningPort + " flags=" + advertisedFlags + ")");
				}

				@Override
				public void onFailure(int reason) {
					Log.w(TAG, "Wi-Fi Direct addLocalService failed reason=" + reason);
				}
			});

			p2pManager.setDnsSdResponseListeners(channel,
					(instanceName, registrationType, srcDevice) -> {
						if (SERVICE_INSTANCE.equalsIgnoreCase(instanceName) && srcDevice != null) {
							Log.i(TAG, "Discovered Wi-Fi Direct Pulse peer: "
									+ srcDevice.deviceName + " (" + srcDevice.deviceAddress + ")");
						}
					},
					(fullDomainName, recordMap, srcDevice) -> {
						if (srcDevice == null || recordMap == null) return;
						if (fullDomainName != null && fullDomainName.toLowerCase().contains("pulsemesh")) {
							int p = parseIntSafe(recordMap.get("port"), 0);
							String tok = recordMap.get("tok");
							String nid = recordMap.get("node");
							Log.i(TAG, "Wi-Fi Direct TXT record from " + srcDevice.deviceAddress
									+ ": port=" + p + " node=" + nid + " flags=" + recordMap.get("flags"));
							if (p > 0 && tok != null && nid != null && !localNodeId.equals(nid)) {
								discoveredPeers.put(srcDevice.deviceAddress,
										new DiscoveredP2pPeer(srcDevice.deviceAddress, p, tok, nid));
								// Deterministic initiator avoids simultaneous P2P connect collision
								if (localNodeId.compareTo(nid) < 0) {
									connectP2pDevice(srcDevice);
								}
							}
						}
					});

			p2pManager.clearServiceRequests(channel, new WifiP2pManager.ActionListener() {
				@Override
				public void onSuccess() {
					startDnsSdDiscovery();
				}

				@Override
				public void onFailure(int reason) {
					startDnsSdDiscovery();
				}
			});
			p2pInitialized.set(true);
			requestConnectionInfoAndConnectIfClient();
		} catch (Exception ignored) {
		}
	}

	private void startDnsSdDiscovery() {
		if (p2pManager == null || channel == null || !hasP2pPermission()) return;
		p2pManager.addServiceRequest(channel, WifiP2pDnsSdServiceRequest.newInstance(),
				new WifiP2pManager.ActionListener() {
					@Override
					public void onSuccess() {
						p2pManager.discoverServices(channel, new WifiP2pManager.ActionListener() {
							@Override
							public void onSuccess() {
								Log.i(TAG, "Wi-Fi Direct DNS-SD service discovery started");
							}

							@Override
							public void onFailure(int reason) {
								Log.w(TAG, "Wi-Fi Direct discoverServices failed reason=" + reason);
							}
						});
					}

					@Override
					public void onFailure(int reason) {
					}
				});
	}

	private void connectP2pDevice(WifiP2pDevice device) {
		if (p2pManager == null || channel == null || !hasP2pPermission()) return;
		try {
			WifiP2pConfig config = new WifiP2pConfig();
			config.deviceAddress = device.deviceAddress;
			p2pManager.connect(channel, config, new WifiP2pManager.ActionListener() {
				@Override
				public void onSuccess() {
					Log.i(TAG, "Wi-Fi Direct P2P group negotiation initiated with " + device.deviceAddress);
				}

				@Override
				public void onFailure(int reason) {
					Log.w(TAG, "Wi-Fi Direct P2P connect failed reason=" + reason);
				}
			});
		} catch (Exception ignored) {
		}
	}

	private void requestConnectionInfoAndConnectIfClient() {
		if (p2pManager == null || channel == null) return;
		try {
			p2pManager.requestConnectionInfo(channel, (WifiP2pInfo info) -> {
				if (info != null && info.groupFormed && info.groupOwnerAddress != null) {
					String goHost = info.groupOwnerAddress.getHostAddress();
					groupOwnerAddress = goHost;
					Log.i(TAG, "Wi-Fi Direct P2P group formed! isGroupOwner=" + info.isGroupOwner
							+ " groupOwnerAddress=" + goHost);
					if (!info.isGroupOwner && goHost != null) {
						long now = System.currentTimeMillis();
						for (DiscoveredP2pPeer peer : discoveredPeers.values()) {
							String targetKey = goHost + ":" + peer.port;
							Long nextAllowed = p2pConnectCooldown.get(targetKey);
							if (nextAllowed != null && now < nextAllowed) continue;
							if (!activeP2pTargets.add(targetKey)) continue;
							p2pConnectCooldown.put(targetKey, now + 10_000L);
							executor.execute(() -> {
								try {
									Socket s = connectToPeerDirect(goHost, peer.port, peer.token);
									if (s != null) {
										listener.onWifiDirectSocketAccepted(s, peer.token);
									}
								} finally {
									activeP2pTargets.remove(targetKey);
								}
							});
						}
					}
				} else {
					groupOwnerAddress = null;
					activeP2pTargets.clear();
				}
			});
		} catch (Exception ignored) {
		}
	}

	private static int parseIntSafe(@Nullable String v, int def) {
		if (v == null) return def;
		try {
			return Integer.parseInt(v.trim());
		} catch (NumberFormatException e) {
			return def;
		}
	}
}
