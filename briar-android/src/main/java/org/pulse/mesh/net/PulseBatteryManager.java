package org.pulse.mesh.net;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

import org.briarproject.bramble.util.AndroidUtils;
import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.settings.PulsePreferences;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Adaptive battery & BLE scan-mode controller for Pulse.
 * Monitors screen state, AC/USB charging state, Android Power Save mode,
 * Base Station status, and active Mesh/Voice UI state to choose between:
 * - {@link PowerTier#LOW_POWER_BACKGROUND}: duty-cycled SCAN_MODE_LOW_POWER (5s on / 45s off)
 * - {@link PowerTier#BALANCED}: SCAN_MODE_BALANCED during active foreground browsing/voice
 * - {@link PowerTier#ACTIVE_HIGH}: plugged-in Base Station or explicit high-performance profile
 */
@Singleton
public class PulseBatteryManager implements PulsePreferences.Listener {

	private static final String TAG = "PulseBattery";

	public enum PowerTier {
		LOW_POWER_BACKGROUND,
		BALANCED,
		ACTIVE_HIGH
	}

	public interface TierListener {
		void onPowerTierChanged(PowerTier tier);
	}

	private final Application app;
	private final PulsePreferences prefs;
	private final CommunityServerManager communityServerManager;
	private final CopyOnWriteArrayList<TierListener> listeners = new CopyOnWriteArrayList<>();

	private final AtomicBoolean started = new AtomicBoolean(false);
	private volatile boolean screenOn = true;
	private volatile boolean meshUiActive = false;
	private volatile boolean voiceActive = false;
	private volatile PowerTier currentTier = PowerTier.LOW_POWER_BACKGROUND;
	@Nullable
	private volatile BroadcastReceiver receiver;

	@Inject
	public PulseBatteryManager(
			Application app,
			PulsePreferences prefs,
			CommunityServerManager communityServerManager) {
		this.app = app;
		this.prefs = prefs;
		this.communityServerManager = communityServerManager;
		this.prefs.addListener(this);
		PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
		if (pm != null) {
			this.screenOn = pm.isInteractive();
		}
		recomputeTier(false);
	}

	public void start() {
		if (!started.compareAndSet(false, true)) return;
		try {
			receiver = new BroadcastReceiver() {
				@Override
				public void onReceive(Context context, Intent intent) {
					String action = intent.getAction();
					if (Intent.ACTION_SCREEN_ON.equals(action)) {
						screenOn = true;
					} else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
						screenOn = false;
					}
					recomputeTier(true);
				}
			};
			IntentFilter f = new IntentFilter();
			f.addAction(Intent.ACTION_SCREEN_ON);
			f.addAction(Intent.ACTION_SCREEN_OFF);
			f.addAction(Intent.ACTION_POWER_CONNECTED);
			f.addAction(Intent.ACTION_POWER_DISCONNECTED);
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
				f.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
			}
			AndroidUtils.registerReceiver(app, receiver, f, false);
		} catch (Exception ignored) {
		}
		recomputeTier(true);
	}

	public void stop() {
		if (!started.compareAndSet(true, false)) return;
		if (receiver != null) {
			try {
				app.unregisterReceiver(receiver);
			} catch (Exception ignored) {
			}
			receiver = null;
		}
	}

	public void addListener(TierListener listener) {
		listeners.addIfAbsent(listener);
		listener.onPowerTierChanged(currentTier);
	}

	public void removeListener(TierListener listener) {
		listeners.remove(listener);
	}

	public PowerTier getCurrentTier() {
		return currentTier;
	}

	public void setMeshUiActive(boolean active) {
		if (this.meshUiActive != active) {
			this.meshUiActive = active;
			recomputeTier(true);
		}
	}

	public void setVoiceActive(boolean active) {
		if (this.voiceActive != active) {
			this.voiceActive = active;
			recomputeTier(true);
		}
	}

	public void refresh() {
		recomputeTier(true);
	}

	@Override
	public void onPulsePreferencesChanged() {
		recomputeTier(true);
	}

	private void recomputeTier(boolean notify) {
		boolean charging = isDeviceCharging();
		boolean osPowerSave = isOsPowerSaveMode();
		boolean baseStation = communityServerManager.isBaseStationEnabled();
		boolean shareInternet = communityServerManager.isShareInternetEnabled();

		PowerTier next = computePowerTier(
				prefs.getBatteryProfile(),
				prefs.isAutoPowerSaveOnBattery(),
				charging,
				osPowerSave,
				screenOn,
				meshUiActive,
				voiceActive,
				baseStation,
				shareInternet
		);
		if (next != currentTier) {
			currentTier = next;
			Log.i(TAG, "Adaptive PowerTier=" + next
					+ " (charging=" + charging + ", screenOn=" + screenOn
					+ ", meshUi=" + meshUiActive + ", baseStation=" + baseStation + ")");
			if (notify) {
				for (TierListener l : listeners) {
					l.onPowerTierChanged(next);
				}
			}
		}
	}

	public static PowerTier computePowerTier(
			String profile,
			boolean autoPowerSaveOnBattery,
			boolean charging,
			boolean osPowerSave,
			boolean screenOn,
			boolean meshUiActive,
			boolean voiceActive,
			boolean baseStationEnabled,
			boolean shareInternetEnabled) {
		if (baseStationEnabled && charging) {
			return PowerTier.ACTIVE_HIGH;
		}
		if (osPowerSave || PulsePreferences.PROFILE_ECO.equals(profile)) {
			return (voiceActive || meshUiActive)
					? PowerTier.BALANCED
					: PowerTier.LOW_POWER_BACKGROUND;
		}
		if (PulsePreferences.PROFILE_PERFORMANCE.equals(profile)) {
			if (!charging && autoPowerSaveOnBattery && !screenOn && !voiceActive && !baseStationEnabled) {
				return PowerTier.LOW_POWER_BACKGROUND;
			}
			return PowerTier.ACTIVE_HIGH;
		}
		// PROFILE_AUTO
		if (voiceActive || (screenOn && (meshUiActive || shareInternetEnabled))) {
			return PowerTier.BALANCED;
		}
		if (charging && baseStationEnabled) {
			return PowerTier.ACTIVE_HIGH;
		}
		if (!charging && autoPowerSaveOnBattery) {
			return PowerTier.LOW_POWER_BACKGROUND;
		}
		return screenOn && baseStationEnabled ? PowerTier.BALANCED : PowerTier.LOW_POWER_BACKGROUND;
	}

	private boolean isDeviceCharging() {
		try {
			IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
			Intent i = app.registerReceiver(null, f);
			if (i == null) return false;
			int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
			return status == BatteryManager.BATTERY_STATUS_CHARGING
					|| status == BatteryManager.BATTERY_STATUS_FULL;
		} catch (Exception e) {
			return false;
		}
	}

	private boolean isOsPowerSaveMode() {
		try {
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
				PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
				return pm != null && pm.isPowerSaveMode();
			}
		} catch (Exception ignored) {
		}
		return false;
	}
}
