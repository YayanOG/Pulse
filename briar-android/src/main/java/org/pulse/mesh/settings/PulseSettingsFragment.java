package org.pulse.mesh.settings;

import android.content.Context;
import android.os.Bundle;
import android.text.format.Formatter;
import android.webkit.WebView;
import android.widget.Toast;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.briarproject.briar.R;
import org.pulse.mesh.browser.PulseBookmarkManager;
import org.pulse.mesh.browser.PulseProxyDiskCache;
import org.pulse.mesh.net.AdGuardDnsResolver;
import org.pulse.mesh.net.PulseBatteryManager;
import org.pulse.mesh.net.PulseMeshCoordinator;

import javax.inject.Inject;

import androidx.annotation.NonNull;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SwitchPreferenceCompat;

import static java.util.Objects.requireNonNull;
import static org.briarproject.briar.android.AppModule.getAndroidComponent;

/**
 * Dedicated Pulse settings screen ("Pulse (Malla, Rendimiento y Audio)") for:
 * - Adaptive battery & BLE scan tier
 * - Bluetooth Classic EDR priority, Deflate compression & concurrency limits
 * - Browser disk cache, offline bookmarks & AdGuard DNS
 * - Opus voice bitrate (8 / 12 / 16 kbps), DTX + FEC & speakerphone default
 * - Chat video compression profile & auto-download
 */
public class PulseSettingsFragment extends PreferenceFragmentCompat {

	@Inject
	PulsePreferences pulsePreferences;
	@Inject
	PulseBatteryManager batteryManager;
	@Inject
	PulseMeshCoordinator meshCoordinator;
	@Inject
	AdGuardDnsResolver adGuardDnsResolver;
	@Inject
	PulseProxyDiskCache proxyDiskCache;
	@Inject
	PulseBookmarkManager bookmarkManager;

	private Preference prefClearCache;
	private Preference prefClearOffline;

	@Override
	public void onAttach(@NonNull Context context) {
		super.onAttach(context);
		getAndroidComponent(context).inject(this);
	}

	@Override
	public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
		addPreferencesFromResource(R.xml.settings_pulse);

		SwitchPreferenceCompat adguardPref =
				requireNonNull(findPreference("pref_key_pulse_adguard_dns"));
		adguardPref.setChecked(adGuardDnsResolver.isEnabled());
		adguardPref.setOnPreferenceChangeListener((pref, newVal) -> {
			adGuardDnsResolver.setEnabled(Boolean.TRUE.equals(newVal));
			return true;
		});

		Preference.OnPreferenceChangeListener notifyPrefs = (pref, newVal) -> {
			requireView().post(() -> {
				pulsePreferences.notifyChanged();
				batteryManager.refresh();
				meshCoordinator.refreshTransports();
			});
			return true;
		};
		String[] notifyKeys = {
				PulsePreferences.KEY_BATTERY_PROFILE,
				PulsePreferences.KEY_AUTO_POWER_SAVE,
				PulsePreferences.KEY_PREFER_BT_CLASSIC_EDR,
				PulsePreferences.KEY_TUNNEL_COMPRESSION,
				PulsePreferences.KEY_BT_MAX_CONCURRENCY,
				PulsePreferences.KEY_BROWSER_CACHE_MB
		};
		for (String key : notifyKeys) {
			Preference p = requireNonNull(findPreference(key));
			p.setOnPreferenceChangeListener(notifyPrefs);
		}

		prefClearCache = requireNonNull(findPreference("pulse_pref_clear_browser_cache"));
		prefClearCache.setOnPreferenceClickListener(p -> {
			proxyDiskCache.clear();
			try {
				new WebView(requireContext()).clearCache(true);
			} catch (Exception ignored) {
			}
			refreshDynamicSummaries();
			Toast.makeText(requireContext(), R.string.pulse_pref_cache_cleared,
					Toast.LENGTH_SHORT).show();
			return true;
		});

		prefClearOffline = requireNonNull(findPreference("pulse_pref_clear_offline_bookmarks"));
		prefClearOffline.setOnPreferenceClickListener(p -> {
			new MaterialAlertDialogBuilder(requireContext())
					.setTitle(R.string.pulse_pref_clear_offline_title)
					.setMessage(R.string.pulse_pref_clear_offline_confirm)
					.setPositiveButton(R.string.ok, (d, w) -> {
						bookmarkManager.clearAllOfflineArchives();
						refreshDynamicSummaries();
						Toast.makeText(requireContext(), R.string.pulse_pref_offline_cleared,
								Toast.LENGTH_SHORT).show();
					})
					.setNegativeButton(R.string.cancel, null)
					.show();
			return true;
		});

		refreshDynamicSummaries();
	}

	@Override
	public void onStart() {
		super.onStart();
		requireActivity().setTitle(R.string.pulse_settings_title);
		refreshDynamicSummaries();
	}

	private void refreshDynamicSummaries() {
		if (!isAdded()) return;
		if (prefClearCache != null) {
			String used = Formatter.formatShortFileSize(requireContext(),
					proxyDiskCache.getUsedBytes());
			prefClearCache.setSummary(getString(R.string.pulse_pref_clear_cache_summary,
					used, proxyDiskCache.getEntryCount()));
		}
		if (prefClearOffline != null) {
			String offlineSize = Formatter.formatShortFileSize(requireContext(),
					bookmarkManager.getTotalOfflineBytes());
			prefClearOffline.setSummary(getString(R.string.pulse_pref_clear_offline_summary,
					bookmarkManager.getBookmarkCount(), offlineSize));
		}
	}
}
