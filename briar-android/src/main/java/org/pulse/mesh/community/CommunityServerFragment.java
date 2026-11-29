package org.pulse.mesh.community;

import android.os.Bundle;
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

import javax.annotation.Nullable;
import javax.inject.Inject;

@MethodsNotNullByDefault
@ParametersNotNullByDefault
public class CommunityServerFragment extends BaseFragment
		implements CommunityServerManager.Listener {

	public static final String TAG = CommunityServerFragment.class.getName();

	@Inject
	CommunityServerManager communityServerManager;

	private SwitchMaterial switchBaseStation;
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
	}

	@Override
	public void onStart() {
		super.onStart();
		requireActivity().setTitle(R.string.community_server_title);
		communityServerManager.addListener(this);
	}

	@Override
	public void onStop() {
		super.onStop();
		communityServerManager.removeListener(this);
	}

	@Override
	public void onCommunityServerStateChanged(CommunityServerManager.CommunityStats stats) {
		runOnUiThreadUnlessDestroyed(() -> renderStats(stats));
	}

	private void renderStats(CommunityServerManager.CommunityStats s) {
		if (!isAdded()) return;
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
