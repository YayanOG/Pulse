package org.pulse.mesh.community;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.SeekBar;
import android.widget.TextView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.switchmaterial.SwitchMaterial;

import org.briarproject.briar.R;
import org.briarproject.briar.android.activity.ActivityComponent;
import org.briarproject.briar.android.fragment.BaseFragment;
import org.briarproject.nullsafety.MethodsNotNullByDefault;
import org.briarproject.nullsafety.ParametersNotNullByDefault;
import org.pulse.mesh.net.PulseMeshCoordinator;
import org.pulse.mesh.settings.PulsePreferences;

import java.util.ArrayList;
import java.util.List;

import javax.annotation.Nullable;
import javax.inject.Inject;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

@MethodsNotNullByDefault
@ParametersNotNullByDefault
public class CommunityServerFragment extends BaseFragment
		implements CommunityServerManager.Listener {

	public static final String TAG = CommunityServerFragment.class.getName();
	private static final int REQ_SERVER_MESH_PERMS = 4402;
	private static final long STATS_REFRESH_MS = 2_000L;

	@Inject
	CommunityServerManager communityServerManager;
	@Inject
	PulseMeshCoordinator meshCoordinator;
	@Inject
	PulsePreferences pulsePreferences;

	private SwitchMaterial switchBaseStation;
	private SwitchMaterial switchContactsOnlyAccess;
	private TextView tvAccessPolicyHint;
	private TextView tvStatus;
	private TextView tvStats;
	private TextView tvMaxSpeed;
	private TextView tvDailyLimit;
	private TextView tvMinBattery;
	private TextView tvCacheSize;
	private TextView tvCacheUsage;
	private TextView tvFirewall;
	private SeekBar seekMaxSpeed;
	private SeekBar seekDailyLimit;
	private SeekBar seekMinBattery;
	private SeekBar seekCacheSize;

	private final Handler uiHandler = new Handler(Looper.getMainLooper());
	private final Runnable periodicRefreshTask = new Runnable() {
		@Override
		public void run() {
			if (isAdded()) {
				renderStats(communityServerManager.getStats());
				uiHandler.postDelayed(this, STATS_REFRESH_MS);
			}
		}
	};

	public static CommunityServerFragment newInstance() {
		return new CommunityServerFragment();
	}

	@Override
	public String getUniqueTag() {
		return TAG;
	}

	@Override
	public void injectFragment(ActivityComponent component) {
		component.inject(this);
	}

	@Nullable
	@Override
	public View onCreateView(LayoutInflater inflater,
			@Nullable ViewGroup container,
			@Nullable Bundle savedInstanceState) {
		return inflater.inflate(R.layout.fragment_community_server, container, false);
	}

	@Override
	public void onViewCreated(View view, @Nullable Bundle savedInstanceState) {
		super.onViewCreated(view, savedInstanceState);
		switchBaseStation = view.findViewById(R.id.switchBaseStation);
		switchContactsOnlyAccess = view.findViewById(R.id.switchContactsOnlyAccess);
		tvAccessPolicyHint = view.findViewById(R.id.tvAccessPolicyHint);
		tvStatus = view.findViewById(R.id.tvBaseStationStatus);
		tvStats = view.findViewById(R.id.tvBaseStationStats);
		tvMaxSpeed = view.findViewById(R.id.tvMaxSpeedLabel);
		tvDailyLimit = view.findViewById(R.id.tvDailyLimitLabel);
		tvMinBattery = view.findViewById(R.id.tvMinBatteryLabel);
		tvCacheSize = view.findViewById(R.id.tvCacheSizeLabel);
		tvCacheUsage = view.findViewById(R.id.tvCacheUsage);
		tvFirewall = view.findViewById(R.id.tvFirewallStatus);
		seekMaxSpeed = view.findViewById(R.id.seekMaxSpeed);
		seekDailyLimit = view.findViewById(R.id.seekDailyLimit);
		seekMinBattery = view.findViewById(R.id.seekMinBattery);
		seekCacheSize = view.findViewById(R.id.seekCacheSize);
		MaterialButton btnClearCache = view.findViewById(R.id.btnClearCache);

		switchBaseStation.setOnCheckedChangeListener((btn, isChecked) -> {
			if (btn.isPressed()) {
				communityServerManager.setBaseStationEnabled(isChecked);
				if (isChecked) {
					requestServerPermissionsIfNeeded();
				}
				meshCoordinator.refreshTransports();
			}
		});

		boolean contactsOnly = pulsePreferences.isBaseStationContactsOnly();
		switchContactsOnlyAccess.setChecked(contactsOnly);
		updateAccessPolicyHint(contactsOnly);
		switchContactsOnlyAccess.setOnCheckedChangeListener((btn, isChecked) -> {
			if (btn.isPressed()) {
				pulsePreferences.setBaseStationAccessPolicy(isChecked
						? PulsePreferences.ACCESS_POLICY_CONTACTS_ONLY
						: PulsePreferences.ACCESS_POLICY_OPEN_COMMUNITY);
				updateAccessPolicyHint(isChecked);
			}
		});

		seekMaxSpeed.setOnSeekBarChangeListener(new SimpleSeekListener(progress ->
				communityServerManager.setMaxSpeedMbps(progress + 1)));
		seekDailyLimit.setOnSeekBarChangeListener(new SimpleSeekListener(progress ->
				communityServerManager.setDailyLimitGb(progress + 1)));
		seekMinBattery.setOnSeekBarChangeListener(new SimpleSeekListener(progress ->
				communityServerManager.setMinBatteryPct(progress + 10)));
		seekCacheSize.setOnSeekBarChangeListener(new SimpleSeekListener(progress ->
				communityServerManager.setCacheSizeGb(progress + 1)));

		btnClearCache.setOnClickListener(v -> communityServerManager.clearCache());

		if (communityServerManager.isBaseStationEnabled()) {
			requestServerPermissionsIfNeeded();
			meshCoordinator.refreshTransports();
		}
	}

	@Override
	public void onStart() {
		super.onStart();
		requireActivity().setTitle(R.string.community_server_title);
		communityServerManager.addListener(this);
		renderStats(communityServerManager.getStats());
		uiHandler.removeCallbacks(periodicRefreshTask);
		uiHandler.postDelayed(periodicRefreshTask, STATS_REFRESH_MS);
	}

	@Override
	public void onStop() {
		super.onStop();
		uiHandler.removeCallbacks(periodicRefreshTask);
		communityServerManager.removeListener(this);
	}

	@Override
	public void onCommunityServerStateChanged(CommunityServerManager.CommunityStats stats) {
		runOnUiThreadUnlessDestroyed(() -> renderStats(stats));
	}

	private void renderStats(CommunityServerManager.CommunityStats s) {
		if (!isAdded() || getView() == null || getContext() == null) return;
		if (switchBaseStation.isChecked() != s.baseStationEnabled) {
			switchBaseStation.setChecked(s.baseStationEnabled);
		}
		tvStatus.setText(s.baseStationEnabled
				? R.string.community_server_status_active
				: R.string.community_server_status_inactive);

		String sharedStr = Formatter.formatShortFileSize(requireContext(), s.dailyBytesShared);
		String servedStr = Formatter.formatShortFileSize(requireContext(), s.cacheServedBytes);
		tvStats.setText(getString(R.string.community_server_stats,
				s.activeClients, sharedStr, s.cacheHits, servedStr));

		tvMaxSpeed.setText(getString(R.string.community_server_speed_label, s.maxSpeedMbps));
		tvDailyLimit.setText(getString(R.string.community_server_daily_limit_label, s.dailyLimitGb));
		tvMinBattery.setText(getString(R.string.community_server_battery_label, s.minBatteryPct));
		tvCacheSize.setText(getString(R.string.community_server_cache_label, s.cacheMaxGb));

		seekMaxSpeed.setProgress(Math.max(0, s.maxSpeedMbps - 1));
		seekDailyLimit.setProgress(Math.max(0, s.dailyLimitGb - 1));
		seekMinBattery.setProgress(Math.max(0, s.minBatteryPct - 10));
		seekCacheSize.setProgress(Math.max(0, s.cacheMaxGb - 1));

		String usedStr = Formatter.formatShortFileSize(requireContext(), s.cacheUsedBytes);
		String maxStr = Formatter.formatShortFileSize(requireContext(), s.cacheMaxBytes);
		tvCacheUsage.setText(getString(R.string.community_server_cache_usage, usedStr, maxStr));
		tvFirewall.setText(getString(R.string.community_server_firewall_status, s.blockedLanAttempts));
		boolean contactsOnly = pulsePreferences.isBaseStationContactsOnly();
		if (switchContactsOnlyAccess.isChecked() != contactsOnly) {
			switchContactsOnlyAccess.setChecked(contactsOnly);
		}
		updateAccessPolicyHint(contactsOnly);
	}

	private void updateAccessPolicyHint(boolean contactsOnly) {
		if (tvAccessPolicyHint != null) {
			tvAccessPolicyHint.setText(contactsOnly
					? R.string.community_server_access_contacts_hint
					: R.string.community_server_access_open_hint);
		}
	}

	private void requestServerPermissionsIfNeeded() {
		if (!isAdded()) return;
		List<String> needed = new ArrayList<>();
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
			addIfMissing(needed, Manifest.permission.BLUETOOTH_SCAN);
			addIfMissing(needed, Manifest.permission.BLUETOOTH_CONNECT);
			addIfMissing(needed, Manifest.permission.BLUETOOTH_ADVERTISE);
		}
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
			addIfMissing(needed, Manifest.permission.NEARBY_WIFI_DEVICES);
			addIfMissing(needed, Manifest.permission.POST_NOTIFICATIONS);
		} else {
			addIfMissing(needed, Manifest.permission.ACCESS_FINE_LOCATION);
		}
		if (Build.VERSION.SDK_INT >= 37) {
			addIfMissing(needed, "android.permission.ACCESS_LOCAL_NETWORK");
		}
		if (!needed.isEmpty()) {
			requestPermissions(needed.toArray(new String[0]), REQ_SERVER_MESH_PERMS);
		}
	}

	@Override
	public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
			@NonNull int[] grantResults) {
		super.onRequestPermissionsResult(requestCode, permissions, grantResults);
		if (requestCode == REQ_SERVER_MESH_PERMS) {
			meshCoordinator.refreshTransports();
		}
	}

	private void addIfMissing(List<String> needed, String permission) {
		if (ContextCompat.checkSelfPermission(requireContext(), permission)
				!= PackageManager.PERMISSION_GRANTED) {
			needed.add(permission);
		}
	}

	private static class SimpleSeekListener implements SeekBar.OnSeekBarChangeListener {
		interface OnChanged {
			void onProgress(int progress);
		}

		private final OnChanged onChanged;

		SimpleSeekListener(OnChanged onChanged) {
			this.onChanged = onChanged;
		}

		@Override
		public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
			if (fromUser) onChanged.onProgress(progress);
		}

		@Override
		public void onStartTrackingTouch(SeekBar seekBar) {
		}

		@Override
		public void onStopTrackingTouch(SeekBar seekBar) {
		}
	}
}
