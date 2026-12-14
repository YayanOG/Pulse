package org.pulse.mesh.settings;

import android.app.Application;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

import java.util.concurrent.CopyOnWriteArrayList;

import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Typed preferences store for Pulse v1.1.0 mesh, battery, browser, Opus voice, and video settings.
 */
@Singleton
public class PulsePreferences {

	public interface Listener {
		void onPulsePreferencesChanged();
	}

	public static final String KEY_BATTERY_PROFILE = "pulse_pref_battery_profile";
	public static final String KEY_AUTO_POWER_SAVE = "pulse_pref_auto_power_save";
	public static final String KEY_PREFER_BT_CLASSIC_EDR = "pulse_pref_prefer_bt_classic";
	public static final String KEY_TUNNEL_COMPRESSION = "pulse_pref_tunnel_compression";
	public static final String KEY_BT_MAX_CONCURRENCY = "pulse_pref_bt_max_concurrency";
	public static final String KEY_BROWSER_CACHE_MB = "pulse_pref_browser_cache_mb";
	public static final String KEY_OPUS_BITRATE_KBPS = "pulse_pref_opus_bitrate_kbps";
	public static final String KEY_OPUS_ADAPTIVE_BITRATE = "pulse_pref_opus_adaptive_bitrate";
	public static final String KEY_OPUS_DTX_FEC = "pulse_pref_opus_dtx_fec";
	public static final String KEY_WALKIE_SPEAKER_DEFAULT = "pulse_pref_walkie_speaker";
	public static final String KEY_VIDEO_PROFILE = "pulse_pref_video_profile";
	public static final String KEY_VIDEO_AUTO_DOWNLOAD = "pulse_pref_video_auto_download";
	public static final String KEY_BASE_STATION_ACCESS_POLICY = "pulse_pref_base_station_access_policy";
	public static final String KEY_BASE_STATION_MAX_CLIENTS = "pulse_pref_base_station_max_clients";
	public static final String KEY_BASE_STATION_MAX_STREAMS_PER_PEER = "pulse_pref_base_station_max_streams_per_peer";
	public static final String KEY_ADGUARD_FAIL_CLOSED = "pref_key_adguard_fail_closed";

	public static final String ACCESS_POLICY_CONTACTS_ONLY = "contacts_only";
	public static final String ACCESS_POLICY_OPEN_COMMUNITY = "open_community";

	public static final String PROFILE_AUTO = "auto";
	public static final String PROFILE_ECO = "eco";
	public static final String PROFILE_PERFORMANCE = "performance";

	public static final String VIDEO_360P_MESH = "360p_mesh";
	public static final String VIDEO_480P_BALANCED = "480p_balanced";

	private final SharedPreferences prefs;
	private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

	@Inject
	public PulsePreferences(Application app) {
		this.prefs = PreferenceManager.getDefaultSharedPreferences(app);
	}

	public void addListener(Listener listener) {
		listeners.addIfAbsent(listener);
	}

	public void removeListener(Listener listener) {
		listeners.remove(listener);
	}

	public void notifyChanged() {
		for (Listener l : listeners) {
			l.onPulsePreferencesChanged();
		}
	}

	public String getBatteryProfile() {
		String v = prefs.getString(KEY_BATTERY_PROFILE, PROFILE_AUTO);
		return v != null ? v : PROFILE_AUTO;
	}

	public void setBatteryProfile(String profile) {
		prefs.edit().putString(KEY_BATTERY_PROFILE, profile).apply();
		notifyChanged();
	}

	public boolean isAutoPowerSaveOnBattery() {
		return prefs.getBoolean(KEY_AUTO_POWER_SAVE, true);
	}

	public void setAutoPowerSaveOnBattery(boolean enabled) {
		prefs.edit().putBoolean(KEY_AUTO_POWER_SAVE, enabled).apply();
		notifyChanged();
	}

	public boolean isPreferBluetoothClassicEdr() {
		return prefs.getBoolean(KEY_PREFER_BT_CLASSIC_EDR, true);
	}

	public void setPreferBluetoothClassicEdr(boolean enabled) {
		prefs.edit().putBoolean(KEY_PREFER_BT_CLASSIC_EDR, enabled).apply();
		notifyChanged();
	}

	public boolean isTunnelCompressionEnabled() {
		return prefs.getBoolean(KEY_TUNNEL_COMPRESSION, true);
	}

	public void setTunnelCompressionEnabled(boolean enabled) {
		prefs.edit().putBoolean(KEY_TUNNEL_COMPRESSION, enabled).apply();
		notifyChanged();
	}

	public int getBtMaxConcurrentStreams() {
		return parseIntPref(KEY_BT_MAX_CONCURRENCY, 5, 2, 8);
	}

	public void setBtMaxConcurrentStreams(int max) {
		int clamped = Math.max(2, Math.min(8, max));
		prefs.edit().putString(KEY_BT_MAX_CONCURRENCY, String.valueOf(clamped)).apply();
		notifyChanged();
	}

	public int getBrowserCacheMaxMb() {
		return parseIntPref(KEY_BROWSER_CACHE_MB, 150, 50, 500);
	}

	public void setBrowserCacheMaxMb(int mb) {
		int clamped = Math.max(50, Math.min(500, mb));
		prefs.edit().putString(KEY_BROWSER_CACHE_MB, String.valueOf(clamped)).apply();
		notifyChanged();
	}

	public int getOpusBitrateKbps() {
		int v = parseIntPref(KEY_OPUS_BITRATE_KBPS, 12, 8, 24);
		if (v <= 8) return 8;
		if (v >= 24) return 24;
		if (v >= 16) return 16;
		return 12;
	}

	public void setOpusBitrateKbps(int kbps) {
		prefs.edit().putString(KEY_OPUS_BITRATE_KBPS, String.valueOf(kbps)).apply();
		notifyChanged();
	}

	public boolean isOpusAdaptiveBitrateEnabled() {
		return prefs.getBoolean(KEY_OPUS_ADAPTIVE_BITRATE, true);
	}

	public void setOpusAdaptiveBitrateEnabled(boolean enabled) {
		prefs.edit().putBoolean(KEY_OPUS_ADAPTIVE_BITRATE, enabled).apply();
		notifyChanged();
	}

	public boolean isOpusDtxFecEnabled() {
		return prefs.getBoolean(KEY_OPUS_DTX_FEC, true);
	}

	public void setOpusDtxFecEnabled(boolean enabled) {
		prefs.edit().putBoolean(KEY_OPUS_DTX_FEC, enabled).apply();
		notifyChanged();
	}

	public boolean isWalkieSpeakerDefault() {
		return prefs.getBoolean(KEY_WALKIE_SPEAKER_DEFAULT, true);
	}

	public void setWalkieSpeakerDefault(boolean enabled) {
		prefs.edit().putBoolean(KEY_WALKIE_SPEAKER_DEFAULT, enabled).apply();
		notifyChanged();
	}

	public String getVideoCompressionProfile() {
		String v = prefs.getString(KEY_VIDEO_PROFILE, VIDEO_360P_MESH);
		return VIDEO_480P_BALANCED.equals(v) ? VIDEO_480P_BALANCED : VIDEO_360P_MESH;
	}

	public void setVideoCompressionProfile(String profile) {
		prefs.edit().putString(KEY_VIDEO_PROFILE, profile).apply();
		notifyChanged();
	}

	public boolean isVideoAutoDownload() {
		return prefs.getBoolean(KEY_VIDEO_AUTO_DOWNLOAD, true);
	}

	public void setVideoAutoDownload(boolean enabled) {
		prefs.edit().putBoolean(KEY_VIDEO_AUTO_DOWNLOAD, enabled).apply();
		notifyChanged();
	}

	public String getBaseStationAccessPolicy() {
		String v = prefs.getString(KEY_BASE_STATION_ACCESS_POLICY, ACCESS_POLICY_CONTACTS_ONLY);
		return ACCESS_POLICY_OPEN_COMMUNITY.equals(v)
				? ACCESS_POLICY_OPEN_COMMUNITY : ACCESS_POLICY_CONTACTS_ONLY;
	}

	public boolean isBaseStationContactsOnly() {
		return ACCESS_POLICY_CONTACTS_ONLY.equals(getBaseStationAccessPolicy());
	}

	public void setBaseStationAccessPolicy(String policy) {
		String normalized = ACCESS_POLICY_OPEN_COMMUNITY.equals(policy)
				? ACCESS_POLICY_OPEN_COMMUNITY : ACCESS_POLICY_CONTACTS_ONLY;
		prefs.edit().putString(KEY_BASE_STATION_ACCESS_POLICY, normalized).apply();
		notifyChanged();
	}

	public int getBaseStationMaxClients() {
		return parseIntPref(KEY_BASE_STATION_MAX_CLIENTS, 10, 1, 50);
	}

	public void setBaseStationMaxClients(int maxClients) {
		int clamped = Math.max(1, Math.min(50, maxClients));
		prefs.edit().putString(KEY_BASE_STATION_MAX_CLIENTS, String.valueOf(clamped)).apply();
		notifyChanged();
	}

	public int getBaseStationMaxStreamsPerPeer() {
		return parseIntPref(KEY_BASE_STATION_MAX_STREAMS_PER_PEER, 10, 2, 32);
	}

	public void setBaseStationMaxStreamsPerPeer(int maxStreams) {
		int clamped = Math.max(2, Math.min(32, maxStreams));
		prefs.edit().putString(KEY_BASE_STATION_MAX_STREAMS_PER_PEER, String.valueOf(clamped)).apply();
		notifyChanged();
	}

	public boolean isAdGuardFailClosed() {
		return prefs.getBoolean(KEY_ADGUARD_FAIL_CLOSED, true);
	}

	public void setAdGuardFailClosed(boolean failClosed) {
		prefs.edit().putBoolean(KEY_ADGUARD_FAIL_CLOSED, failClosed).apply();
		notifyChanged();
	}

	private int parseIntPref(String key, int def, int min, int max) {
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
}
