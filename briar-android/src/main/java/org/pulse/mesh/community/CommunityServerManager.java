package org.pulse.mesh.community;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.BatteryManager;
import android.os.Build;
import android.preference.PreferenceManager;
import android.util.Log;

import org.pulse.mesh.net.AdGuardDnsResolver;
import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.net.PulseTunnelProtocol;
import org.pulse.mesh.net.TokenBucketRateLimiter;

import java.io.File;
import java.util.Calendar;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.pulse.mesh.settings.PulsePreferences;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Manages the voluntary "Community Server (Base Station)" mode:
 * - Advertises NODE_TYPE_COMMUNITY_GATEWAY (75-85% RAID priority).
 * - Enforces max shared speed (Mbps), daily data cap (GB), and min battery auto-off.
 * - Maintains CommunityCacheStore (1-10 GB), AdGuard DNS gateway resolution,
 *   and strict PrivateNetworkFirewall LAN isolation.
 */
@Singleton
public class CommunityServerManager {

	private static final String TAG = "PulseCommunity";

	public interface Listener {
		void onCommunityServerStateChanged(CommunityStats stats);
	}

	public interface UplinkListener {
		void onUplinkChanged(boolean hasInternetUplink);
	}

	public static final class CommunityStats {
		public final boolean baseStationEnabled;
		public final boolean shareInternetEnabled;
		public final int maxSpeedMbps;
		public final int dailyLimitGb;
		public final int minBatteryPct;
		public final int cacheMaxGb;
		public final long cacheUsedBytes;
		public final long cacheMaxBytes;
		public final long cacheHits;
		public final long cacheServedBytes;
		public final long dailyBytesShared;
		public final long blockedLanAttempts;
		public final int currentBatteryPct;
		public final int activeClients;

		public CommunityStats(boolean baseStationEnabled, boolean shareInternetEnabled,
				int maxSpeedMbps, int dailyLimitGb, int minBatteryPct,
				int cacheMaxGb, long cacheUsedBytes, long cacheMaxBytes,
				long cacheHits, long cacheServedBytes, long dailyBytesShared,
				long blockedLanAttempts, int currentBatteryPct, int activeClients) {
			this.baseStationEnabled = baseStationEnabled;
			this.shareInternetEnabled = shareInternetEnabled;
			this.maxSpeedMbps = maxSpeedMbps;
			this.dailyLimitGb = dailyLimitGb;
			this.minBatteryPct = minBatteryPct;
			this.cacheMaxGb = cacheMaxGb;
			this.cacheUsedBytes = cacheUsedBytes;
			this.cacheMaxBytes = cacheMaxBytes;
			this.cacheHits = cacheHits;
			this.cacheServedBytes = cacheServedBytes;
			this.dailyBytesShared = dailyBytesShared;
			this.blockedLanAttempts = blockedLanAttempts;
			this.currentBatteryPct = currentBatteryPct;
			this.activeClients = activeClients;
		}
	}

	private static final String PREF_BASE_STATION = "pulse_base_station_enabled";
	private static final String PREF_SHARE_INTERNET = "pulse_share_internet_enabled";
	private static final String PREF_MAX_SPEED_MBPS = "pulse_base_max_speed_mbps";
	private static final String PREF_DAILY_LIMIT_GB = "pulse_base_daily_limit_gb";
	private static final String PREF_MIN_BATTERY_PCT = "pulse_base_min_battery_pct";
	private static final String PREF_CACHE_GB = "pulse_base_cache_gb";
	private static final String PREF_DAILY_BYTES = "pulse_base_daily_bytes";
	private static final String PREF_DAILY_DAY = "pulse_base_daily_day";

	private final Application app;
	private final SharedPreferences prefs;
	private final PrivateNetworkFirewall firewall = new PrivateNetworkFirewall();
	private final CommunityCacheStore cacheStore;
	private final TokenBucketRateLimiter rateLimiter;
	private final PulseMultipathRouter router;

	private final AtomicBoolean baseStationEnabled = new AtomicBoolean(false);
	private final AtomicBoolean shareInternetEnabled = new AtomicBoolean(false);
	private final AtomicBoolean pausedLowBattery = new AtomicBoolean(false);
	private final AtomicInteger maxSpeedMbps = new AtomicInteger(25);
	private final AtomicInteger dailyLimitGb = new AtomicInteger(10);
	private final AtomicInteger minBatteryPct = new AtomicInteger(20);
	private final AtomicInteger maxClients = new AtomicInteger(10);
	private final AtomicInteger maxStreamsPerPeer = new AtomicInteger(10);
	private final AtomicLong dailyBytesShared = new AtomicLong(0L);
	private final Map<String, AtomicLong> perPeerDailyBytes = new ConcurrentHashMap<>();
	private final Map<String, TokenBucketRateLimiter> perPeerRateLimiters = new ConcurrentHashMap<>();
	private final Set<String> activeRelayPeers = Collections.newSetFromMap(new ConcurrentHashMap<>());
	private volatile int trackedDayOfYear;
	private volatile long lastStatsNotifyMs = 0L;
	private volatile boolean lastUplinkState = false;
	private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
	private final CopyOnWriteArrayList<UplinkListener> uplinkListeners = new CopyOnWriteArrayList<>();

	@Inject
	public CommunityServerManager(Application app, PulseMultipathRouter router,
			AdGuardDnsResolver adGuardDnsResolver) {
		this.app = app;
		this.router = router;
		this.prefs = PreferenceManager.getDefaultSharedPreferences(app);

		this.firewall.setDnsResolver(adGuardDnsResolver);
		this.firewall.setRelayPortWhitelistEnabled(true);
		this.firewall.setBlockCallback(target -> notifyListeners());

		this.baseStationEnabled.set(prefs.getBoolean(PREF_BASE_STATION, false));
		this.shareInternetEnabled.set(prefs.getBoolean(PREF_SHARE_INTERNET, false)
				|| this.baseStationEnabled.get());
		this.maxSpeedMbps.set(prefs.getInt(PREF_MAX_SPEED_MBPS, 25));
		this.dailyLimitGb.set(prefs.getInt(PREF_DAILY_LIMIT_GB, 10));
		this.minBatteryPct.set(prefs.getInt(PREF_MIN_BATTERY_PCT, 20));
		this.maxClients.set(readIntPref(PulsePreferences.KEY_BASE_STATION_MAX_CLIENTS, 10, 1, 50));
		this.maxStreamsPerPeer.set(
				readIntPref(PulsePreferences.KEY_BASE_STATION_MAX_STREAMS_PER_PEER, 10, 2, 32));

		int cacheGb = prefs.getInt(PREF_CACHE_GB, 2);
		File cacheDir = new File(app.getNoBackupFilesDir(), "pulse_community_cache");
		this.cacheStore = new CommunityCacheStore(cacheDir, cacheGb);
		this.rateLimiter = new TokenBucketRateLimiter(this.maxSpeedMbps.get());

		int today = Calendar.getInstance().get(Calendar.DAY_OF_YEAR);
		int savedDay = prefs.getInt(PREF_DAILY_DAY, today);
		this.trackedDayOfYear = today;
		if (savedDay == today) {
			this.dailyBytesShared.set(prefs.getLong(PREF_DAILY_BYTES, 0L));
		} else {
			this.dailyBytesShared.set(0L);
			prefs.edit().putInt(PREF_DAILY_DAY, today).putLong(PREF_DAILY_BYTES, 0L).apply();
		}

		this.router.setLocalCache(this.cacheStore);
		this.router.setShareInternetEnabled(this.shareInternetEnabled.get());
		this.router.addStatusListener(snap -> notifyListenersThrottled());
		this.lastUplinkState = hasSystemInternetUplink();
		registerUplinkNetworkCallback();
	}

	private void registerUplinkNetworkCallback() {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
		try {
			ConnectivityManager cm = (ConnectivityManager)
					app.getSystemService(Context.CONNECTIVITY_SERVICE);
			if (cm == null) return;
			cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
				@Override
				public void onAvailable(Network network) {
					checkAndNotifyUplinkChanged();
				}

				@Override
				public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
					checkAndNotifyUplinkChanged();
				}

				@Override
				public void onLost(Network network) {
					checkAndNotifyUplinkChanged();
				}
			});
		} catch (Exception ignored) {
		}
	}

	private void checkAndNotifyUplinkChanged() {
		boolean now = hasSystemInternetUplink();
		if (now != lastUplinkState) {
			lastUplinkState = now;
			Log.i(TAG, "System internet uplink changed -> " + now);
			for (UplinkListener l : uplinkListeners) {
				l.onUplinkChanged(now);
			}
			notifyListeners();
		}
	}

	public void addUplinkListener(UplinkListener listener) {
		uplinkListeners.addIfAbsent(listener);
	}

	public boolean isPausedLowBattery() {
		return pausedLowBattery.get();
	}

	public PrivateNetworkFirewall getFirewall() {
		return firewall;
	}

	public CommunityCacheStore getCacheStore() {
		return cacheStore;
	}

	public TokenBucketRateLimiter getRateLimiter() {
		return rateLimiter;
	}

	public void addListener(Listener listener) {
		listeners.addIfAbsent(listener);
		listener.onCommunityServerStateChanged(getStats());
	}

	public void removeListener(Listener listener) {
		listeners.remove(listener);
	}

	public boolean isBaseStationEnabled() {
		return baseStationEnabled.get();
	}

	public void setBaseStationEnabled(boolean enabled) {
		baseStationEnabled.set(enabled);
		if (enabled) {
			shareInternetEnabled.set(true);
			router.setShareInternetEnabled(true);
			prefs.edit().putBoolean(PREF_SHARE_INTERNET, true).apply();
		}
		prefs.edit().putBoolean(PREF_BASE_STATION, enabled).apply();
		Log.i(TAG, "Community Server (Base Station) enabled=" + enabled
				+ " shareInternet=" + shareInternetEnabled.get());
		notifyListeners();
	}

	public boolean isShareInternetEnabled() {
		return shareInternetEnabled.get();
	}

	public void setShareInternetEnabled(boolean enabled) {
		shareInternetEnabled.set(enabled);
		if (!enabled && baseStationEnabled.get()) {
			baseStationEnabled.set(false);
			prefs.edit().putBoolean(PREF_BASE_STATION, false).apply();
		}
		router.setShareInternetEnabled(enabled);
		prefs.edit().putBoolean(PREF_SHARE_INTERNET, enabled).apply();
		Log.i(TAG, "Share Internet enabled=" + enabled);
		notifyListeners();
	}

	public void setMaxSpeedMbps(int mbps) {
		int clamped = Math.max(1, Math.min(200, mbps));
		maxSpeedMbps.set(clamped);
		rateLimiter.setMaxMbps(clamped);
		rebalancePeerLimiters();
		prefs.edit().putInt(PREF_MAX_SPEED_MBPS, clamped).apply();
		notifyListeners();
	}

	public void setMaxClients(int clients) {
		int clamped = Math.max(1, Math.min(50, clients));
		maxClients.set(clamped);
		prefs.edit().putString(PulsePreferences.KEY_BASE_STATION_MAX_CLIENTS,
				String.valueOf(clamped)).apply();
		notifyListeners();
	}

	public int getMaxClients() {
		return maxClients.get();
	}

	public void setMaxStreamsPerPeer(int maxStreams) {
		int clamped = Math.max(2, Math.min(32, maxStreams));
		maxStreamsPerPeer.set(clamped);
		prefs.edit().putString(PulsePreferences.KEY_BASE_STATION_MAX_STREAMS_PER_PEER,
				String.valueOf(clamped)).apply();
	}

	public int getMaxStreamsPerPeer() {
		return maxStreamsPerPeer.get();
	}

	public boolean canRelayForPeer(@Nullable String peerId) {
		if (!canRelayNow()) return false;
		if (peerId == null || peerId.isEmpty()) return false;
		if (!activeRelayPeers.contains(peerId) && activeRelayPeers.size() >= maxClients.get()) {
			return false;
		}
		long totalLimitBytes = (long) dailyLimitGb.get() * 1024L * 1024L * 1024L;
		int cap = maxClients.get();
		long peerLimitBytes = cap <= 1
				? totalLimitBytes
				: Math.max(256L * 1024L * 1024L, totalLimitBytes / Math.min(4, cap));
		AtomicLong used = perPeerDailyBytes.get(peerId);
		return used == null || used.get() < peerLimitBytes;
	}

	public TokenBucketRateLimiter getPeerRateLimiter(String peerId) {
		int perPeerMbps = Math.max(1, maxSpeedMbps.get() / Math.max(1, activeRelayPeers.size()));
		return perPeerRateLimiters.computeIfAbsent(peerId, k -> new TokenBucketRateLimiter(perPeerMbps));
	}

	public void onPeerRelaySessionOpened(@Nullable String peerId) {
		if (peerId != null && !peerId.isEmpty() && activeRelayPeers.add(peerId)) {
			rebalancePeerLimiters();
		}
	}

	public void onPeerRelaySessionClosed(@Nullable String peerId, int remainingStreams) {
		if (peerId != null && remainingStreams <= 0 && activeRelayPeers.remove(peerId)) {
			rebalancePeerLimiters();
		}
	}

	public void recordPeerRelayedBytes(@Nullable String peerId, long bytes) {
		if (bytes <= 0) return;
		recordRelayedBytes(bytes);
		if (peerId != null && !peerId.isEmpty()) {
			perPeerDailyBytes.computeIfAbsent(peerId, k -> new AtomicLong(0L)).addAndGet(bytes);
		}
	}

	private void rebalancePeerLimiters() {
		int perPeerMbps = Math.max(1, maxSpeedMbps.get() / Math.max(1, activeRelayPeers.size()));
		for (TokenBucketRateLimiter limiter : perPeerRateLimiters.values()) {
			limiter.setMaxMbps(perPeerMbps);
		}
	}

	private int readIntPref(String key, int def, int min, int max) {
		try {
			String raw = prefs.getString(key, null);
			if (raw != null) {
				int parsed = Integer.parseInt(raw.trim());
				return Math.max(min, Math.min(max, parsed));
			}
		} catch (Exception ignored) {
		}
		try {
			int val = prefs.getInt(key, def);
			return Math.max(min, Math.min(max, val));
		} catch (Exception ignored) {
		}
		return def;
	}

	public void setDailyLimitGb(int gb) {
		int clamped = Math.max(1, Math.min(100, gb));
		dailyLimitGb.set(clamped);
		prefs.edit().putInt(PREF_DAILY_LIMIT_GB, clamped).apply();
		notifyListeners();
	}

	public void setMinBatteryPct(int pct) {
		int clamped = Math.max(5, Math.min(80, pct));
		minBatteryPct.set(clamped);
		prefs.edit().putInt(PREF_MIN_BATTERY_PCT, clamped).apply();
		notifyListeners();
	}

	public void setCacheSizeGb(int gb) {
		cacheStore.setMaxCacheGb(gb);
		prefs.edit().putInt(PREF_CACHE_GB, cacheStore.getMaxCacheGb()).apply();
		notifyListeners();
	}

	public void clearCache() {
		cacheStore.clear();
		notifyListeners();
	}

	public boolean canRelayNow() {
		if (!shareInternetEnabled.get() && !baseStationEnabled.get()) {
			return false;
		}
		resetDayIfNeeded();
		long limitBytes = (long) dailyLimitGb.get() * 1024L * 1024L * 1024L;
		if (dailyBytesShared.get() >= limitBytes) {
			return false;
		}
		int battery = getBatteryPercentage();
		boolean charging = isDeviceCharging();
		if (!charging && battery > 0 && battery <= minBatteryPct.get()) {
			pausedLowBattery.set(true);
			return false;
		}
		pausedLowBattery.set(false);
		return hasSystemInternetUplink();
	}

	public void recordRelayedBytes(long bytes) {
		if (bytes <= 0) return;
		resetDayIfNeeded();
		long total = dailyBytesShared.addAndGet(bytes);
		if ((total & 0xFFFFL) < bytes) {
			prefs.edit().putLong(PREF_DAILY_BYTES, total).apply();
		}
		notifyListenersThrottled();
	}

	private void notifyListenersThrottled() {
		long now = System.currentTimeMillis();
		if (now - lastStatsNotifyMs >= 1_000L) {
			lastStatsNotifyMs = now;
			notifyListeners();
		}
	}

	private void resetDayIfNeeded() {
		int today = Calendar.getInstance().get(Calendar.DAY_OF_YEAR);
		if (today != trackedDayOfYear) {
			trackedDayOfYear = today;
			dailyBytesShared.set(0L);
			perPeerDailyBytes.clear();
			prefs.edit().putInt(PREF_DAILY_DAY, today).putLong(PREF_DAILY_BYTES, 0L).apply();
		}
	}

	public boolean hasSystemInternetUplink() {
		try {
			ConnectivityManager cm = (ConnectivityManager)
					app.getSystemService(Context.CONNECTIVITY_SERVICE);
			if (cm == null) return false;
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
				Network active = cm.getActiveNetwork();
				if (active == null) return false;
				NetworkCapabilities caps = cm.getNetworkCapabilities(active);
				return hasValidatedInternetCapabilities(caps);
			} else {
				android.net.NetworkInfo info = cm.getActiveNetworkInfo();
				return info != null && info.isConnected();
			}
		} catch (Exception e) {
			return false;
		}
	}

	public static boolean hasValidatedInternetCapabilities(@Nullable NetworkCapabilities caps) {
		if (caps == null
				|| !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
				|| !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
			return false;
		}
		return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
				|| caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
				|| caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
	}

	public int getBatteryPercentage() {
		try {
			BatteryManager bm = (BatteryManager) app.getSystemService(Context.BATTERY_SERVICE);
			if (bm == null) return 100;
			int pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
			return pct >= 0 ? pct : 100;
		} catch (Exception e) {
			return 100;
		}
	}

	public boolean isDeviceCharging() {
		try {
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
				BatteryManager bm = (BatteryManager) app.getSystemService(Context.BATTERY_SERVICE);
				return bm != null && bm.isCharging();
			}
		} catch (Exception ignored) {
		}
		return false;
	}

	public int buildNodeFlags(boolean wifiDirectReady) {
		int flags = PulseTunnelProtocol.FLAG_PULSE_NODE | PulseTunnelProtocol.FLAG_DTN_MULE;
		if ((shareInternetEnabled.get() || baseStationEnabled.get()) && hasSystemInternetUplink()) {
			flags |= PulseTunnelProtocol.FLAG_INTERNET_UPLINK;
		}
		if (baseStationEnabled.get()) {
			flags |= PulseTunnelProtocol.NODE_TYPE_COMMUNITY_GATEWAY
					| PulseTunnelProtocol.FLAG_COMMUNITY_CACHE;
		}
		if (wifiDirectReady) {
			flags |= PulseTunnelProtocol.FLAG_WIFI_DIRECT_READY;
		}
		return flags;
	}

	public CommunityStats getStats() {
		return new CommunityStats(
				baseStationEnabled.get(),
				shareInternetEnabled.get(),
				maxSpeedMbps.get(),
				dailyLimitGb.get(),
				minBatteryPct.get(),
				cacheStore.getMaxCacheGb(),
				cacheStore.getUsedBytes(),
				cacheStore.getMaxBytes(),
				cacheStore.getHitCount(),
				cacheStore.getBytesServedLocally(),
				dailyBytesShared.get(),
				firewall.getBlockedAttempts(),
				getBatteryPercentage(),
				router.getConnectedPeers().size()
		);
	}

	public void notifyListeners() {
		CommunityStats stats = getStats();
		for (Listener l : listeners) {
			l.onCommunityServerStateChanged(stats);
		}
	}
}
