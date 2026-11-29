package org.pulse.mesh.net;

import android.annotation.SuppressLint;
import android.app.Application;
import android.content.Context;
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

import androidx.core.content.ContextCompat;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import javax.annotation.Nullable;

import static java.util.logging.Level.INFO;

/**
 * Automatic Wi-Fi Direct ("Modo Turbo Automático") transport.
 * When both phones have Wi-Fi hardware enabled (no router required),
 * uses Bluetooth discovery + WifiP2pManager DNS-SD to form a direct P2P
 * TCP tunnel and upgrade the active {@link PulsePeerNode} link to high speed.
 */
@SuppressLint("MissingPermission")
public class PulseWifiDirectTransport {

	private static final Logger LOG = Logger.getLogger(PulseWifiDirectTransport.class.getName());
	private static final String SERVICE_INSTANCE = "PulseMeshTurbo";
	private static final String SERVICE_TYPE = "_pulsemesh._tcp";

	public interface TunnelAcceptedListener {
		void onWifiDirectSocketAccepted(Socket socket, String authToken);
	}

	private final Application app;
	private final TunnelAcceptedListener listener;
	private final AtomicBoolean running = new AtomicBoolean(false);
	private final ExecutorService executor = Executors.newCachedThreadPool();
	private final String localAuthToken;

	@Nullable
	private volatile WifiP2pManager p2pManager;
	@Nullable
	private volatile WifiP2pManager.Channel channel;
	@Nullable
	private volatile ServerSocket serverSocket;
	private volatile int listeningPort = 0;
	@Nullable
	private volatile String groupOwnerAddress;

	public PulseWifiDirectTransport(Application app, TunnelAcceptedListener listener) {
		this.app = app;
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

	private boolean hasP2pPermission() {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
			return ContextCompat.checkSelfPermission(app, "android.permission.NEARBY_WIFI_DEVICES")
					== PackageManager.PERMISSION_GRANTED;
		}
		return ContextCompat.checkSelfPermission(app, "android.permission.ACCESS_FINE_LOCATION")
				== PackageManager.PERMISSION_GRANTED;
	}

	public void start() {
		if (!running.compareAndSet(false, true)) return;
		startServerSocket();
		initWifiP2p();
	}

	public void stop() {
		if (!running.compareAndSet(true, false)) return;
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
		executor.shutdownNow();
	}

	private void startServerSocket() {
		executor.execute(() -> {
			try {
				serverSocket = new ServerSocket(0);
				listeningPort = serverSocket.getLocalPort();
				LOG.log(INFO, "Pulse Wi-Fi Direct TCP listener on port " + listeningPort);
				while (running.get() && !serverSocket.isClosed()) {
					Socket s = serverSocket.accept();
					executor.execute(() -> handleIncomingSocket(s));
				}
			} catch (IOException ignored) {
			}
		});
	}

	private void handleIncomingSocket(Socket s) {
		try {
			s.setSoTimeout(30_000);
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
			DataOutputStream dos = new DataOutputStream(s.getOutputStream());
			dos.writeUTF(remoteToken);
			dos.flush();
			DataInputStream dis = new DataInputStream(s.getInputStream());
			if (dis.readBoolean()) {
				return s;
			}
			s.close();
		} catch (IOException ignored) {
		}
		return null;
	}

	private void initWifiP2p() {
		if (!isWifiHardwareEnabled() || !hasP2pPermission()) return;
		try {
			p2pManager = (WifiP2pManager) app.getSystemService(Context.WIFI_P2P_SERVICE);
			if (p2pManager == null) return;
			channel = p2pManager.initialize(app, Looper.getMainLooper(), null);
			if (channel == null) return;

			Map<String, String> record = new HashMap<>();
			record.put("port", String.valueOf(listeningPort));
			WifiP2pDnsSdServiceInfo serviceInfo = WifiP2pDnsSdServiceInfo.newInstance(
					SERVICE_INSTANCE, SERVICE_TYPE, record);
			p2pManager.addLocalService(channel, serviceInfo, null);

			p2pManager.setDnsSdResponseListeners(channel,
					(instanceName, registrationType, srcDevice) -> {
						if (SERVICE_INSTANCE.equals(instanceName)) {
							connectP2pDevice(srcDevice);
						}
					},
					(fullDomainName, recordMap, srcDevice) -> {
					});
			p2pManager.addServiceRequest(channel,
					WifiP2pDnsSdServiceRequest.newInstance(), null);
			p2pManager.discoverServices(channel, null);
		} catch (Exception ignored) {
		}
	}

	private void connectP2pDevice(WifiP2pDevice device) {
		if (p2pManager == null || channel == null || !hasP2pPermission()) return;
		try {
			WifiP2pConfig config = new WifiP2pConfig();
			config.deviceAddress = device.deviceAddress;
			p2pManager.connect(channel, config, new WifiP2pManager.ActionListener() {
				@Override
				public void onSuccess() {
					requestConnectionInfo();
				}

				@Override
				public void onFailure(int reason) {
				}
			});
		} catch (Exception ignored) {
		}
	}

	private void requestConnectionInfo() {
		if (p2pManager == null || channel == null) return;
		try {
			p2pManager.requestConnectionInfo(channel, (WifiP2pInfo info) -> {
				if (info != null && info.groupFormed && info.groupOwnerAddress != null) {
					groupOwnerAddress = info.groupOwnerAddress.getHostAddress();
				}
			});
		} catch (Exception ignored) {
		}
	}
}
