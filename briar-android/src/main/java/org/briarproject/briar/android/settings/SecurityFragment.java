package org.briarproject.briar.android.settings;

import android.content.Context;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.briarproject.bramble.api.account.AccountManager;
import org.briarproject.bramble.api.crypto.DecryptionException;
import org.briarproject.bramble.api.lifecycle.IoExecutor;
import org.briarproject.briar.R;
import org.briarproject.nullsafety.MethodsNotNullByDefault;
import org.briarproject.nullsafety.ParametersNotNullByDefault;
import org.pulse.mesh.net.AdGuardDnsResolver;
import org.pulse.mesh.security.PulseAutoUnlockManager;
import org.pulse.mesh.security.ScreenshotSecurityManager;

import java.util.concurrent.Executor;

import javax.inject.Inject;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.ViewModelProvider;
import androidx.preference.ListPreference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SwitchPreferenceCompat;

import static java.util.Objects.requireNonNull;
import static org.briarproject.briar.android.AppModule.getAndroidComponent;
import static org.briarproject.briar.android.settings.SettingsActivity.enableAndPersist;
import static org.briarproject.briar.android.util.UiUtils.hasScreenLock;

@MethodsNotNullByDefault
@ParametersNotNullByDefault
public class SecurityFragment extends PreferenceFragmentCompat {

	public static final String PREF_SCREEN_LOCK = "pref_key_lock";
	public static final String PREF_SCREEN_LOCK_TIMEOUT =
			"pref_key_lock_timeout";

	@Inject
	ViewModelProvider.Factory viewModelFactory;
	@Inject
	ScreenshotSecurityManager screenshotSecurityManager;
	@Inject
	AdGuardDnsResolver adGuardDnsResolver;
	@Inject
	PulseAutoUnlockManager autoUnlockManager;
	@Inject
	AccountManager accountManager;
	@Inject
	@IoExecutor
	Executor ioExecutor;

	private SettingsViewModel viewModel;
	private ListPreference startupUnlockPref;
	private SwitchPreferenceCompat blockScreenshots;
	private SwitchPreferenceCompat adGuardDnsPref;
	private SwitchPreferenceCompat screenLock;
	private ListPreference screenLockTimeout;

	@Override
	public void onAttach(@NonNull Context context) {
		super.onAttach(context);
		getAndroidComponent(context).inject(this);
		viewModel = new ViewModelProvider(requireActivity(), viewModelFactory)
				.get(SettingsViewModel.class);
	}

	@Override
	public void onCreatePreferences(Bundle bundle, String s) {
		addPreferencesFromResource(R.xml.settings_security);
		getPreferenceManager().setPreferenceDataStore(viewModel.settingsStore);

		startupUnlockPref = requireNonNull(
				findPreference(PulseAutoUnlockManager.PREF_KEY_UNLOCK_MODE));
		syncStartupUnlockUi();
		startupUnlockPref.setOnPreferenceChangeListener((preference, newValue) -> {
			String chosen = String.valueOf(newValue);
			if (PulseAutoUnlockManager.MODE_AUTO_UNLOCK.equals(chosen)) {
				if (autoUnlockManager.enableAutoUnlockFromSession()) {
					startupUnlockPref.setValue(PulseAutoUnlockManager.MODE_AUTO_UNLOCK);
					updateStartupUnlockSummary(PulseAutoUnlockManager.MODE_AUTO_UNLOCK);
					Toast.makeText(requireContext(),
							R.string.pref_startup_unlock_toast_auto,
							Toast.LENGTH_SHORT).show();
					return false;
				} else {
					promptPasswordForAutoUnlock();
					return false;
				}
			} else {
				autoUnlockManager.setForcedPasswordMode();
				startupUnlockPref.setValue(PulseAutoUnlockManager.MODE_PASSWORD_REQUIRED);
				updateStartupUnlockSummary(PulseAutoUnlockManager.MODE_PASSWORD_REQUIRED);
				Toast.makeText(requireContext(),
						R.string.pref_startup_unlock_toast_password,
						Toast.LENGTH_SHORT).show();
				return false;
			}
		});

		blockScreenshots = requireNonNull(
				findPreference(ScreenshotSecurityManager.PREF_BLOCK_SCREENSHOTS));
		blockScreenshots.setChecked(
				screenshotSecurityManager.isBlockScreenshotsEnabled());
		blockScreenshots.setOnPreferenceChangeListener((preference, newValue) -> {
			if (newValue instanceof Boolean) {
				screenshotSecurityManager.setBlockScreenshots((Boolean) newValue);
			}
			return true;
		});

		adGuardDnsPref = requireNonNull(
				findPreference(AdGuardDnsResolver.PREF_ADGUARD_DNS_ENABLED));
		adGuardDnsPref.setChecked(adGuardDnsResolver.isEnabled());
		adGuardDnsPref.setOnPreferenceChangeListener((preference, newValue) -> {
			if (newValue instanceof Boolean) {
				adGuardDnsResolver.setEnabled((Boolean) newValue);
			}
			return true;
		});

		screenLock = findPreference(PREF_SCREEN_LOCK);
		screenLockTimeout =
				requireNonNull(findPreference(PREF_SCREEN_LOCK_TIMEOUT));

		screenLockTimeout.setSummaryProvider(preference -> {
			CharSequence timeout = screenLockTimeout.getValue();
			String never = getString(R.string.pref_lock_timeout_value_never);
			if (timeout.equals(never)) {
				return getString(R.string.pref_lock_timeout_never_summary);
			} else {
				return getString(R.string.pref_lock_timeout_summary,
						screenLockTimeout.getEntry());
			}
		});
	}

	private void syncStartupUnlockUi() {
		String mode = autoUnlockManager.getUnlockMode();
		startupUnlockPref.setValue(mode);
		updateStartupUnlockSummary(mode);
	}

	private void updateStartupUnlockSummary(String mode) {
		if (PulseAutoUnlockManager.MODE_AUTO_UNLOCK.equals(mode)) {
			startupUnlockPref.setSummary(R.string.pref_startup_unlock_summary_auto);
		} else {
			startupUnlockPref.setSummary(R.string.pref_startup_unlock_summary_password);
		}
	}

	private void promptPasswordForAutoUnlock() {
		Context ctx = requireContext();
		EditText input = new EditText(ctx);
		input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
		input.setHint(R.string.pulse_password_hint);
		int pad = (int) (20 * ctx.getResources().getDisplayMetrics().density);
		FrameLayout wrapper = new FrameLayout(ctx);
		wrapper.setPadding(pad, pad / 2, pad, 0);
		wrapper.addView(input);

		new MaterialAlertDialogBuilder(ctx, R.style.BriarDialogTheme)
				.setTitle(R.string.pref_startup_unlock_auto_entry)
				.setMessage(R.string.pref_startup_unlock_confirm_password)
				.setView(wrapper)
				.setNegativeButton(R.string.cancel, null)
				.setPositiveButton(android.R.string.ok, (d, w) -> {
					String entered = input.getText().toString();
					if (entered.isEmpty()) return;
					ioExecutor.execute(() -> {
						try {
							accountManager.changePassword(entered, entered);
							boolean ok = autoUnlockManager.enableAutoUnlockWithPassword(entered);
							if (isAdded()) {
								requireActivity().runOnUiThread(() -> {
									if (!isAdded()) return;
									if (ok) {
										syncStartupUnlockUi();
										Toast.makeText(requireContext(),
												R.string.pref_startup_unlock_toast_auto,
												Toast.LENGTH_SHORT).show();
									}
								});
							}
						} catch (DecryptionException e) {
							if (isAdded()) {
								requireActivity().runOnUiThread(() -> {
									if (isAdded()) {
										Toast.makeText(requireContext(),
												R.string.try_again,
												Toast.LENGTH_SHORT).show();
									}
								});
							}
						}
					});
				})
				.show();
	}

	@Override
	public void onViewCreated(View view, @Nullable Bundle savedInstanceState) {
		super.onViewCreated(view, savedInstanceState);
		// timeout depends on screenLock and gets disabled automatically
		LifecycleOwner lifecycleOwner = getViewLifecycleOwner();
		viewModel.getScreenLockTimeout().observe(lifecycleOwner, value -> {
			screenLockTimeout.setValue(value);
			enableAndPersist(screenLockTimeout);
		});
	}

	@Override
	public void onStart() {
		super.onStart();
		requireActivity().setTitle(R.string.security_settings_title);
		syncStartupUnlockUi();
		checkScreenLock();
	}

	private void checkScreenLock() {
		LifecycleOwner lifecycleOwner = getViewLifecycleOwner();
		viewModel.getScreenLockEnabled().removeObservers(lifecycleOwner);
		if (hasScreenLock(requireActivity())) {
			viewModel.getScreenLockEnabled().observe(lifecycleOwner, on -> {
				screenLock.setChecked(on);
				enableAndPersist(screenLock);
			});
			screenLock.setSummary(R.string.pref_lock_summary);
		} else {
			screenLock.setEnabled(false);
			screenLock.setPersistent(false);
			screenLock.setChecked(false);
			screenLock.setSummary(R.string.pref_lock_disabled_summary);
		}
	}

}
