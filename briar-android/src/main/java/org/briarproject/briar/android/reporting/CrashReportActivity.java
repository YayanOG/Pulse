package org.briarproject.briar.android.reporting;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.widget.Toast;

import org.briarproject.briar.R;
import org.briarproject.briar.android.activity.ActivityComponent;
import org.briarproject.briar.android.activity.BaseActivity;
import org.briarproject.briar.android.fragment.BaseFragment;
import org.briarproject.briar.android.fragment.BaseFragment.BaseFragmentListener;
import org.briarproject.briar.android.logout.HideUiActivity;
import org.briarproject.briar.api.android.MemoryStats;
import org.briarproject.nullsafety.MethodsNotNullByDefault;
import org.briarproject.nullsafety.ParametersNotNullByDefault;
import org.pulse.mesh.diagnostics.PulseDiagnosticsStore;

import java.io.File;

import javax.inject.Inject;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.Toolbar;
import androidx.lifecycle.ViewModelProvider;

import static android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK;
import static android.content.Intent.FLAG_ACTIVITY_NEW_TASK;
import static android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION;
import static android.widget.Toast.LENGTH_LONG;
import static java.util.Objects.requireNonNull;

@MethodsNotNullByDefault
@ParametersNotNullByDefault
public class CrashReportActivity extends BaseActivity
		implements BaseFragmentListener {

	public static final String EXTRA_INITIAL_COMMENT = "initialComment";
	public static final String EXTRA_THROWABLE = "throwable";
	public static final String EXTRA_APP_START_TIME = "appStartTime";
	public static final String EXTRA_APP_LOGCAT = "logcat";
	public static final String EXTRA_MEMORY_STATS = "memoryStats";

	@Inject
	ViewModelProvider.Factory viewModelFactory;

	private ReportViewModel viewModel;
	private String sanitizedCrashReport = "";

	private final OnBackPressedCallback onBackPressedCallback =
			new OnBackPressedCallback(true) {
				@Override
				public void handleOnBackPressed() {
					exit();
				}
			};

	@Override
	public void injectActivity(ActivityComponent component) {
		component.inject(this);
		viewModel = new ViewModelProvider(this, viewModelFactory)
				.get(ReportViewModel.class);
	}

	@Override
	public void onCreate(@Nullable Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		setContentView(R.layout.activity_dev_report);

		Intent intent = getIntent();
		String initialComment = intent.getStringExtra(EXTRA_INITIAL_COMMENT);
		Throwable t = null;
		try {
			t = (Throwable) intent.getSerializableExtra(EXTRA_THROWABLE);
		} catch (Exception ignored) {
		}
		long appStartTime = intent.getLongExtra(EXTRA_APP_START_TIME, -1);
		byte[] logKey = intent.getByteArrayExtra(EXTRA_APP_LOGCAT);
		MemoryStats memoryStats = null;
		try {
			memoryStats = (MemoryStats) intent.getSerializableExtra(EXTRA_MEMORY_STATS);
		} catch (Exception ignored) {
		}

		String saved = PulseDiagnosticsStore.readLastCrashReport(this);
		if (!saved.isEmpty()) {
			sanitizedCrashReport = saved;
		} else if (t != null) {
			sanitizedCrashReport = PulseDiagnosticsStore.buildCrashReportText(
					this, null, t, new File(getFilesDir(), "pulse_recent_events.log"));
			PulseDiagnosticsStore.saveCrashReportTextToFile(
					new File(getFilesDir(), "pulse_last_crash.txt"), sanitizedCrashReport);
		}

		if (memoryStats == null) {
			memoryStats = new MemoryStats(0, 0, 0, false, 0, 0, 0, 0, 0, 0);
		}
		viewModel.init(t, appStartTime, logKey, initialComment, memoryStats);
		viewModel.getShowReport().observeEvent(this, show -> {
			if (show) displayFragment(true);
		});
		viewModel.getCloseReport().observeEvent(this, res -> {
			if (res != 0) {
				Toast.makeText(this, res, LENGTH_LONG).show();
			}
			exit();
		});

		Toolbar toolbar = findViewById(R.id.toolbar);
		setSupportActionBar(toolbar);

		getOnBackPressedDispatcher().addCallback(this, onBackPressedCallback);
		onBackPressedCallback.setEnabled(t != null || !viewModel.isFeedback());

		if (savedInstanceState == null) {
			displayFragment(false);
		}
	}

	public String getSanitizedCrashReport() {
		return sanitizedCrashReport;
	}

	@Override
	public void runOnDbThread(Runnable runnable) {
		throw new AssertionError("deprecated!!!");
	}

	private void displayFragment(boolean showReportForm) {
		BaseFragment f;
		if (showReportForm) {
			f = new ReportFormFragment();
			requireNonNull(getSupportActionBar()).show();
		} else {
			f = new CrashFragment();
			requireNonNull(getSupportActionBar()).hide();
		}
		getSupportFragmentManager().beginTransaction()
				.replace(R.id.fragmentContainer, f, f.getUniqueTag())
				.commit();
	}

	private void exit() {
		if (!viewModel.isFeedback()) {
			try {
				Intent i = new Intent(this, HideUiActivity.class);
				i.addFlags(FLAG_ACTIVITY_NEW_TASK
						| FLAG_ACTIVITY_NO_ANIMATION
						| FLAG_ACTIVITY_CLEAR_TASK);
				startActivity(i);
			} catch (Exception ignored) {
			}
			new Handler(Looper.getMainLooper()).postDelayed(() -> {
				Process.killProcess(Process.myPid());
			}, 1500);
		}
		finish();
	}
}
