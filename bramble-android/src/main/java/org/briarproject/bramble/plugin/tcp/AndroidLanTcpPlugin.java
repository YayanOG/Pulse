package org.briarproject.bramble.plugin.tcp;

import android.app.Application;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

import org.briarproject.bramble.PoliteExecutor;
import org.briarproject.bramble.api.Pair;
import org.briarproject.bramble.api.event.Event;
import org.briarproject.bramble.api.network.event.NetworkStatusEvent;
import org.briarproject.bramble.api.plugin.Backoff;
import org.briarproject.bramble.api.plugin.PluginCallback;
import org.briarproject.bramble.api.settings.Settings;
import org.briarproject.nullsafety.NotNullByDefault;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import javax.annotation.Nullable;
import javax.net.SocketFactory;

import static android.content.Context.CONNECTIVITY_SERVICE;
import static android.content.Context.WIFI_SERVICE;
import static android.net.NetworkCapabilities.TRANSPORT_WIFI;
import static java.util.Collections.emptyList;
import static java.util.Collections.list;
import static java.util.Collections.singletonList;
import static java.util.logging.Level.WARNING;
import static java.util.logging.Logger.getLogger;
import static org.briarproject.bramble.api.plugin.LanTcpConstants.DEFAULT_PREF_PLUGIN_ENABLE;
import static org.briarproject.bramble.api.plugin.Plugin.State.ACTIVE;
import static org.briarproject.bramble.api.plugin.Plugin.State.INACTIVE;
import static org.briarproject.bramble.util.AndroidUtils.hasLocalNetworkPermission;
import static org.briarproject.bramble.util.IoUtils.tryToClose;
import static org.briarproject.bramble.util.LogUtils.logException;
import static org.briarproject.bramble.util.NetworkUtils.getNetworkInterfaces;
import static org.briarproject.nullsafety.NullSafety.requireNonNull;

@NotNullByDefault
class AndroidLanTcpPlugin extends LanTcpPlugin {

	private static final Logger LOG =
			getLogger(AndroidLanTcpPlugin.class.getName());

	/**
	 * The interface name is used as a heuristic for deciding whether the
	 * device is providing a wifi access point.
	 */
	private static final Pattern AP_INTERFACE_NAME =
			Pattern.compile("^(wlan|ap|p2p)[-0-9]");

	private final Executor connectionStatusExecutor;
	private final ConnectivityManager connectivityManager;
	@Nullable
	private final WifiManager wifiManager;
	private final Application app;

	private volatile SocketFactory socketFactory;

	AndroidLanTcpPlugin(Executor ioExecutor,
			Executor wakefulIoExecutor,
			Application app,
			Backoff backoff,
			PluginCallback callback,
			long maxLatency,
			int maxIdleTime,
			int connectionTimeout) {
		super(ioExecutor, wakefulIoExecutor, backoff, callback, maxLatency,
				maxIdleTime, connectionTimeout);
		// Don't execute more than one connection status check at a time
		connectionStatusExecutor =
				new PoliteExecutor("AndroidLanTcpPlugin", ioExecutor, 1);
		connectivityManager = (ConnectivityManager)
				requireNonNull(app.getSystemService(CONNECTIVITY_SERVICE));
		wifiManager = (WifiManager) app.getSystemService(WIFI_SERVICE);
		this.app = app;
		socketFactory = SocketFactory.getDefault();
	}

	@Override
	protected boolean isNetworkAccessible() {
		return hasLocalNetworkPermission(app);
	}

	@Override
	public void start() {
		if (used.getAndSet(true)) throw new IllegalStateException();
		initialisePortProperty();
		Settings settings = callback.getSettings();
		boolean enabled = settings.getBoolean(PREF_PLUGIN_ENABLE,
				DEFAULT_PREF_PLUGIN_ENABLE);
		// Keep runtime state disabled until local network permission is granted,
		// without overwriting PREF_PLUGIN_ENABLE in persistent settings.
		state.setStarted(enabled && isNetworkAccessible());
		updateConnectionStatus();
	}

	@Override
	protected Socket createSocket() throws IOException {
		return socketFactory.createSocket();
	}

	@Override
	protected List<InetAddress> getUsableLocalInetAddresses(boolean ipv4) {
		List<InetAddress> addrs = new ArrayList<>();
		InetAddress primary = getWifiAddress(ipv4);
		if (primary != null) addrs.add(primary);
		if (ipv4) {
			for (NetworkInterface iface : getNetworkInterfaces()) {
				if (AP_INTERFACE_NAME.matcher(iface.getName()).find()) {
					for (InterfaceAddress ifAddr : iface.getInterfaceAddresses()) {
						InetAddress addr = ifAddr.getAddress();
						if (addr instanceof Inet4Address
								&& (addr.isSiteLocalAddress() || addr.isLinkLocalAddress())
								&& !addrs.contains(addr)) {
							addrs.add(addr);
						}
					}
				}
			}
		}
		return addrs;
	}

	@Nullable
	private InetAddress getWifiAddress(boolean ipv4) {
		Pair<InetAddress, Boolean> wifi = getWifiIpv4Address();
		if (ipv4) return wifi == null ? null : wifi.getFirst();
		// If there's no wifi IPv4 address, we might be a client on an
		// IPv6-only wifi network. We can only detect this on API 21+
		if (wifi == null) {
			return getWifiClientIpv6Address();
		}
		// Use the wifi IPv4 address to determine which interface's IPv6
		// address we should return (if the interface has a suitable address)
		return getIpv6AddressForInterface(wifi.getFirst());
	}

	/**
	 * Returns a {@link Pair} where the first element is the IPv4 address of
	 * the wifi interface and the second element is true if this device is
	 * providing an access point, or false if this device is a client. Returns
	 * null if this device isn't connected to wifi as an access point or client.
	 */
	@Nullable
	private Pair<InetAddress, Boolean> getWifiIpv4Address() {
		// 1. Modern ConnectivityManager LinkProperties works on Android 12-16+ without FINE_LOCATION
		try {
			for (Network net : connectivityManager.getAllNetworks()) {
				NetworkCapabilities caps =
						connectivityManager.getNetworkCapabilities(net);
				if (caps == null || !caps.hasTransport(TRANSPORT_WIFI)) {
					continue;
				}
				LinkProperties props =
						connectivityManager.getLinkProperties(net);
				if (props == null) continue;
				for (LinkAddress linkAddress : props.getLinkAddresses()) {
					InetAddress addr = linkAddress.getAddress();
					if (addr instanceof Inet4Address
							&& (addr.isSiteLocalAddress() || addr.isLinkLocalAddress())) {
						return new Pair<>(addr, false);
					}
				}
			}
		} catch (SecurityException e) {
			logException(LOG, WARNING, e);
		}
		// 2. Fallback to WifiManager for legacy devices
		if (wifiManager != null) {
			WifiInfo info = wifiManager.getConnectionInfo();
			if (info != null && info.getIpAddress() != 0) {
				return new Pair<>(intToInetAddress(info.getIpAddress()), false);
			}
		}
		// 3. Fallback to hotspot / Wi-Fi Direct AP interfaces (192.168/172.16-31/10.x)
		for (NetworkInterface iface : getNetworkInterfaces()) {
			if (AP_INTERFACE_NAME.matcher(iface.getName()).find()) {
				for (InterfaceAddress ifAddr : iface.getInterfaceAddresses()) {
					if (isPossibleWifiApInterface(ifAddr)) {
						return new Pair<>(ifAddr.getAddress(), true);
					}
				}
			}
		}
		// Not connected to wifi
		return null;
	}

	/**
	 * Returns true if the given address may belong to an interface providing
	 * a wifi access point (including wifi direct legacy mode access points).
	 */
	private boolean isPossibleWifiApInterface(InterfaceAddress ifAddr) {
		int prefix = ifAddr.getNetworkPrefixLength();
		if (prefix < 16 || prefix > 24) return false;
		InetAddress addr = ifAddr.getAddress();
		return addr instanceof Inet4Address && addr.isSiteLocalAddress();
	}

	/**
	 * Returns a link-local IPv6 address for the wifi client interface, or null
	 * if there's no such interface or it doesn't have a suitable address.
	 */
	@Nullable
	private InetAddress getWifiClientIpv6Address() {
		// https://issuetracker.google.com/issues/175055271
		try {
			for (Network net : connectivityManager.getAllNetworks()) {
				NetworkCapabilities caps =
						connectivityManager.getNetworkCapabilities(net);
				if (caps == null || !caps.hasTransport(TRANSPORT_WIFI)) {
					continue;
				}
				LinkProperties props =
						connectivityManager.getLinkProperties(net);
				if (props == null) continue;
				for (LinkAddress linkAddress : props.getLinkAddresses()) {
					InetAddress addr = linkAddress.getAddress();
					if (isIpv6LinkLocalAddress(addr)) return addr;
				}
			}
		} catch (SecurityException e) {
			logException(LOG, WARNING, e);
		}
		return null;
	}

	/**
	 * Returns a link-local IPv6 address for the interface with the given IPv4
	 * address, or null if the interface doesn't have a suitable address.
	 */
	@Nullable
	private InetAddress getIpv6AddressForInterface(InetAddress ipv4) {
		try {
			// We may get an NPE from getByInetAddress() on Android 11
			NetworkInterface iface = NetworkInterface.getByInetAddress(ipv4);
			if (iface == null) return null;
			for (InetAddress addr : list(iface.getInetAddresses())) {
				if (isIpv6LinkLocalAddress(addr)) return addr;
			}
			// No suitable address
			return null;
		} catch (SocketException | NullPointerException e) {
			logException(LOG, WARNING, e);
			return null;
		}
	}

	private InetAddress intToInetAddress(int ip) {
		byte[] ipBytes = new byte[4];
		ipBytes[0] = (byte) (ip & 0xFF);
		ipBytes[1] = (byte) ((ip >> 8) & 0xFF);
		ipBytes[2] = (byte) ((ip >> 16) & 0xFF);
		ipBytes[3] = (byte) ((ip >> 24) & 0xFF);
		try {
			return InetAddress.getByAddress(ipBytes);
		} catch (UnknownHostException e) {
			// Should only be thrown if address has illegal length
			throw new AssertionError(e);
		}
	}

	// On API 21 and later, a socket that is not created with the wifi
	// network's socket factory may try to connect via another network
	private SocketFactory getSocketFactory(@Nullable InetAddress preferredAddr) {
		// https://issuetracker.google.com/issues/175055271
		try {
			SocketFactory fallbackWifi = null;
			for (Network net : connectivityManager.getAllNetworks()) {
				NetworkCapabilities caps =
						connectivityManager.getNetworkCapabilities(net);
				if (caps != null && caps.hasTransport(TRANSPORT_WIFI)) {
					if (preferredAddr != null) {
						LinkProperties props = connectivityManager.getLinkProperties(net);
						if (props != null) {
							for (LinkAddress la : props.getLinkAddresses()) {
								if (preferredAddr.equals(la.getAddress())) {
									return net.getSocketFactory();
								}
							}
						}
					}
					if (fallbackWifi == null) fallbackWifi = net.getSocketFactory();
				}
			}
			if (fallbackWifi != null) return fallbackWifi;
		} catch (SecurityException e) {
			logException(LOG, WARNING, e);
		}
		LOG.warning("Could not find suitable socket factory");
		return SocketFactory.getDefault();
	}

	@Override
	public void eventOccurred(Event e) {
		super.eventOccurred(e);
		if (e instanceof NetworkStatusEvent) updateConnectionStatus();
	}

	private void updateConnectionStatus() {
		connectionStatusExecutor.execute(() -> {
			State s = getState();
			if (s != ACTIVE && s != INACTIVE) return;
			Pair<InetAddress, Boolean> wifi = getPreferredWifiAddress();
			if (wifi == null) {
				LOG.info("Not connected to wifi");
				socketFactory = SocketFactory.getDefault();
				// Server sockets may not have been closed automatically when
				// interface was taken down. If any sockets are open, closing
				// them here will cause the sockets to be cleared and the state
				// to be updated in acceptContactConnections()
				if (s == ACTIVE) {
					LOG.info("Closing server sockets");
					tryToClose(state.getServerSocket(true), LOG, WARNING);
					tryToClose(state.getServerSocket(false), LOG, WARNING);
				}
			} else if (wifi.getSecond()) {
				LOG.info("Providing wifi hotspot");
				// There's no corresponding Network object and thus no way
				// to get a suitable socket factory, so we won't be able to
				// make outgoing connections on API 21+ if another network
				// has internet access
				socketFactory = SocketFactory.getDefault();
				bind();
			} else {
				LOG.info("Connected to wifi");
				socketFactory = getSocketFactory(wifi.getFirst());
				bind();
			}
		});
	}

	/**
	 * Returns a {@link Pair} where the first element is an IP address (IPv4 if
	 * available, otherwise IPv6) of the wifi interface and the second element
	 * is true if this device is providing an access point, or false if this
	 * device is a client. Returns null if this device isn't connected to wifi
	 * as an access point or client.
	 */
	@Nullable
	private Pair<InetAddress, Boolean> getPreferredWifiAddress() {
		Pair<InetAddress, Boolean> wifi = getWifiIpv4Address();
		// If there's no wifi IPv4 address, we might be a client on an
		// IPv6-only wifi network. We can only detect this on API 21+
		if (wifi == null) {
			InetAddress ipv6 = getWifiClientIpv6Address();
			if (ipv6 != null) return new Pair<>(ipv6, false);
		}
		return wifi;
	}
}