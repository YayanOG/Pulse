package org.pulse.mesh.settings;

import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.format.Formatter;
import android.view.View;
import android.webkit.WebView;
import android.widget.Toast;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.briarproject.bramble.api.plugin.BluetoothConstants;
import org.briarproject.bramble.api.plugin.Plugin;
import org.briarproject.bramble.api.plugin.PluginManager;
import org.briarproject.bramble.api.plugin.TorConstants;
import org.briarproject.briar.R;
import org.pulse.mesh.browser.PulseBookmarkManager;
import org.pulse.mesh.browser.PulseProxyDiskCache;
import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.diagnostics.PulseDiagnosticsStore;
import org.pulse.mesh.net.AdGuardDnsResolver;
import org.pulse.mesh.net.PulseBatteryManager;
import org.pulse.mesh.net.PulseMeshCoordinator;
import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.voice.PulseVoiceSessionManager;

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
 * - Opus voice bitrate (8 / 12 / 16 / 24 kbps), adaptive bitrate, DTX + FEC & speakerphone
 * - Chat video compression profile & auto-download
 * - Local sanitized Diagnostics, error log export, last crash viewer & Mesh technical guide
 */
public class PulseSettingsFragment extends PreferenceFragmentCompat {

	private static final String PULSE_DOCS_URL = "https://github.com/YayanOG/Pulse";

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
	@Inject
	PluginManager pluginManager;
	@Inject
	PulseMultipathRouter router;
	@Inject
	CommunityServerManager communityServerManager;
	@Inject
	PulseVoiceSessionManager voiceSessionManager;
	@Inject
	PulseDiagnosticsStore diagnosticsStore;

	private Preference prefClearCache;
	private Preference prefClearOffline;
	private Preference prefFullScreenIntent;
	private Preference prefDiagStatus;
	private Preference prefLastCrash;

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
			View view = getView();
			if (view != null) {
				view.post(() -> {
					pulsePreferences.notifyChanged();
					batteryManager.refresh();
					meshCoordinator.refreshTransports();
					refreshDynamicSummaries();
				});
			}
			return true;
		};
		String[] notifyKeys = {
				PulsePreferences.KEY_BATTERY_PROFILE,
				PulsePreferences.KEY_AUTO_POWER_SAVE,
				PulsePreferences.KEY_PREFER_BT_CLASSIC_EDR,
				PulsePreferences.KEY_TUNNEL_COMPRESSION,
				PulsePreferences.KEY_BT_MAX_CONCURRENCY,
				PulsePreferences.KEY_BROWSER_CACHE_MB,
				PulsePreferences.KEY_OPUS_BITRATE_KBPS,
				PulsePreferences.KEY_OPUS_ADAPTIVE_BITRATE,
				PulsePreferences.KEY_OPUS_DTX_FEC,
				PulsePreferences.KEY_WALKIE_SPEAKER_DEFAULT
		};
		for (String key : notifyKeys) {
			Preference p = findPreference(key);
			if (p != null) p.setOnPreferenceChangeListener(notifyPrefs);
		}

		prefClearCache = requireNonNull(findPreference("pulse_pref_clear_browser_cache"));
		prefClearCache.setOnPreferenceClickListener(p -> {
			proxyDiskCache.clear();
			WebView tempWebView = null;
			try {
				tempWebView = new WebView(requireContext());
				tempWebView.clearCache(true);
			} catch (Throwable ignored) {
			} finally {
				if (tempWebView != null) {
					try {
						tempWebView.destroy();
					} catch (Throwable ignored) {
					}
				}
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

		prefFullScreenIntent = findPreference("pulse_pref_full_screen_intent");
		if (prefFullScreenIntent != null) {
			if (Build.VERSION.SDK_INT >= 34) {
				prefFullScreenIntent.setOnPreferenceClickListener(p -> {
					openFullScreenIntentSettings();
					return true;
				});
			} else {
				prefFullScreenIntent.setVisible(false);
			}
		}

		prefDiagStatus = requireNonNull(findPreference("pulse_pref_diagnostics_status"));
		prefDiagStatus.setOnPreferenceClickListener(p -> {
			String report = buildFullDiagnosticsText();
			new MaterialAlertDialogBuilder(requireContext())
					.setTitle(R.string.pulse_pref_diag_status_title)
					.setMessage(report)
					.setPositiveButton(R.string.pulse_crash_copy, (d, w) ->
							copyToClipboard("Pulse Diagnostics", report,
									R.string.pulse_pref_diag_copied))
					.setNegativeButton(R.string.ok, null)
					.show();
			return true;
		});

		Preference prefCopyDiag = requireNonNull(findPreference("pulse_pref_copy_diagnostics"));
		prefCopyDiag.setOnPreferenceClickListener(p -> {
			copyToClipboard("Pulse Diagnostics", buildFullDiagnosticsText(),
					R.string.pulse_pref_diag_copied);
			return true;
		});

		prefLastCrash = requireNonNull(findPreference("pulse_pref_last_crash"));
		prefLastCrash.setOnPreferenceClickListener(p -> {
			String crash = PulseDiagnosticsStore.readLastCrashReport(requireContext());
			if (crash.isEmpty()) {
				Toast.makeText(requireContext(), R.string.pulse_pref_diag_crash_none,
						Toast.LENGTH_SHORT).show();
				return true;
			}
			new MaterialAlertDialogBuilder(requireContext())
					.setTitle(R.string.pulse_pref_diag_crash_title)
					.setMessage(crash)
					.setPositiveButton(R.string.pulse_crash_copy, (d, w) ->
							copyToClipboard("Pulse Crash Report", crash,
									R.string.pulse_crash_copied))
					.setNeutralButton(R.string.pulse_crash_github, (d, w) ->
							openUrl(PulseDiagnosticsStore.GITHUB_ISSUES_URL))
					.setNegativeButton(R.string.ok, null)
					.show();
			return true;
		});

		Preference prefGuide = requireNonNull(findPreference("pulse_pref_mesh_guide"));
		prefGuide.setOnPreferenceClickListener(p -> {
			new MaterialAlertDialogBuilder(requireContext())
					.setTitle(R.string.pulse_pref_mesh_guide_title)
					.setMessage(R.string.pulse_pref_mesh_guide_body)
					.setPositiveButton(R.string.pulse_pref_mesh_guide_open_docs, (d, w) ->
							openUrl(PULSE_DOCS_URL))
					.setNegativeButton(R.string.ok, null)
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

	private String buildFullDiagnosticsText() {
		return diagnosticsStore.buildLiveDiagnosticsSummary(
				pluginManager, meshCoordinator, router,
				communityServerManager, voiceSessionManager);
	}

	private void copyToClipboard(String label, String text, int toastRes) {
		try {
			ClipboardManager cm = (ClipboardManager) requireContext()
					.getSystemService(Context.CLIPBOARD_SERVICE);
			if (cm != null) {
				cm.setPrimaryClip(ClipData.newPlainText(label, text));
			}
			Toast.makeText(requireContext(), toastRes, Toast.LENGTH_SHORT).show();
		} catch (Throwable ignored) {
		}
	}

	private void openUrl(String url) {
		try {
			startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
		} catch (Throwable ignored) {
		}
	}

	private void openFullScreenIntentSettings() {
		Context ctx = requireContext();
		if (Build.VERSION.SDK_INT >= 34) {
			try {
				Intent i = new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
						Uri.parse("package:" + ctx.getPackageName()));
				startActivity(i);
				return;
			} catch (Throwable ignored) {
			}
		}
		try {
			Intent fallback = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
					.putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName());
			startActivity(fallback);
		} catch (Throwable ignored) {
		}
	}

	private void refreshDynamicSummaries() {
		if (!isAdded()) return;
		if (prefFullScreenIntent != null && Build.VERSION.SDK_INT >= 34) {
			NotificationManager nm = (NotificationManager) requireContext()
					.getSystemService(Context.NOTIFICATION_SERVICE);
			boolean granted = nm != null && nm.canUseFullScreenIntent();
			prefFullScreenIntent.setVisible(!granted);
			prefFullScreenIntent.setSummary(granted
					? R.string.pulse_pref_full_screen_intent_granted
					: R.string.pulse_pref_full_screen_intent_missing);
		}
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
		if (prefDiagStatus != null) {
			Plugin btPlugin = pluginManager.getPlugin(BluetoothConstants.ID);
			Plugin torPlugin = pluginManager.getPlugin(TorConstants.ID);
			String btState = btPlugin != null ? btPlugin.getState().name() : "N/A";
			String torState = torPlugin != null ? torPlugin.getState().name() : "N/A";
			PulseMultipathRouter.MeshStatusSnapshot snap = router.getStatusSnapshot();
			CommunityServerManager.CommunityStats cs = communityServerManager.getStats();
			String summary = "BT=" + btState + " · Tor=" + torState
					+ " · Peers=" + (snap.normalPhoneNodes + snap.communityGatewayNodes)
					+ " · Base=" + (cs.baseStationEnabled ? "ON" : "OFF")
					+ " · Opus=" + voiceSessionManager.getActiveBitrateKbps() + "kbps";
			prefDiagStatus.setSummary(summary);
		}
		if (prefLastCrash != null) {
			prefLastCrash.setSummary(PulseDiagnosticsStore.hasLastCrashReport(requireContext())
					? getString(R.string.pulse_pref_diag_crash_present)
					: getString(R.string.pulse_pref_diag_crash_none));
		}
	}
}
