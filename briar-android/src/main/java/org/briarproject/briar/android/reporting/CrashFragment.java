package org.briarproject.briar.android.reporting;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.button.MaterialButton;

import org.briarproject.briar.R;
import org.briarproject.briar.android.activity.ActivityComponent;
import org.briarproject.briar.android.fragment.BaseFragment;
import org.briarproject.briar.android.util.UiUtils;
import org.briarproject.nullsafety.MethodsNotNullByDefault;
import org.briarproject.nullsafety.ParametersNotNullByDefault;
import org.pulse.mesh.diagnostics.PulseDiagnosticsStore;

import javax.inject.Inject;

import androidx.annotation.Nullable;
import androidx.lifecycle.ViewModelProvider;

import static org.briarproject.briar.android.util.UiUtils.hideViewOnSmallScreen;

@MethodsNotNullByDefault
@ParametersNotNullByDefault
public class CrashFragment extends BaseFragment {

	public final static String TAG = CrashFragment.class.getName();

	@Inject
	ViewModelProvider.Factory viewModelFactory;

	private ReportViewModel viewModel;
	private boolean detailVisible = false;

	@Override
	public void injectFragment(ActivityComponent component) {
		component.inject(this);
		viewModel = new ViewModelProvider(requireActivity(), viewModelFactory)
				.get(ReportViewModel.class);
	}

	@Nullable
	@Override
	public View onCreateView(LayoutInflater inflater,
			@Nullable ViewGroup container,
			@Nullable Bundle savedInstanceState) {
		View v = inflater.inflate(R.layout.fragment_crash, container, false);

		TextView tvDetail = v.findViewById(R.id.tvCrashDetail);
		MaterialButton btnToggle = v.findViewById(R.id.btnCrashToggleDetail);
		MaterialButton btnCopy = v.findViewById(R.id.btnCrashCopy);
		MaterialButton btnGithub = v.findViewById(R.id.acceptButton);
		MaterialButton btnClose = v.findViewById(R.id.declineButton);

		String reportText = resolveCrashText();
		tvDetail.setText(reportText.isEmpty() ? getString(R.string.pulse_crash_empty) : reportText);

		btnToggle.setOnClickListener(view -> {
			detailVisible = !detailVisible;
			tvDetail.setVisibility(detailVisible ? View.VISIBLE : View.GONE);
			btnToggle.setText(detailVisible
					? R.string.pulse_crash_hide_detail
					: R.string.pulse_crash_view_detail);
		});

		btnCopy.setOnClickListener(view -> copyCrashReport(reportText));

		btnGithub.setOnClickListener(view -> {
			copyCrashReport(reportText);
			Intent i = new Intent(Intent.ACTION_VIEW,
					Uri.parse(PulseDiagnosticsStore.GITHUB_ISSUES_URL + "/new"));
			UiUtils.tryToStartActivity(requireContext(), i);
		});

		btnClose.setOnClickListener(view -> viewModel.closeReport());

		return v;
	}

	private String resolveCrashText() {
		if (getActivity() instanceof CrashReportActivity) {
			String text = ((CrashReportActivity) getActivity()).getSanitizedCrashReport();
			if (text != null && !text.isEmpty()) {
				return text;
			}
		}
		Context ctx = getContext();
		return ctx != null ? PulseDiagnosticsStore.readLastCrashReport(ctx) : "";
	}

	private void copyCrashReport(String text) {
		Context ctx = getContext();
		if (ctx == null) return;
		ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
		if (cm != null) {
			String toCopy = (text == null || text.isEmpty())
					? getString(R.string.pulse_crash_empty) : text;
			cm.setPrimaryClip(ClipData.newPlainText("Pulse Crash Report", toCopy));
			Toast.makeText(ctx, R.string.pulse_crash_copied, Toast.LENGTH_SHORT).show();
		}
	}

	@Override
	public String getUniqueTag() {
		return TAG;
	}

	@Override
	public void onStart() {
		super.onStart();
		View root = getView();
		if (root != null) {
			View icon = root.findViewById(R.id.errorIcon);
			if (icon != null) hideViewOnSmallScreen(icon);
		}
	}
}
