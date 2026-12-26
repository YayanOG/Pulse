package org.pulse.mesh.voice;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.button.MaterialButton;

import org.briarproject.briar.R;
import org.briarproject.briar.android.BriarService;
import org.briarproject.briar.android.activity.ActivityComponent;
import org.briarproject.briar.android.activity.BriarActivity;
import org.briarproject.nullsafety.MethodsNotNullByDefault;
import org.briarproject.nullsafety.ParametersNotNullByDefault;
import org.pulse.mesh.net.PulseMeshCoordinator;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.annotation.Nullable;
import javax.inject.Inject;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.core.content.ContextCompat;

/**
 * Full-screen UI for 1:1 & Group Full-Duplex Opus Live Calls.
 * Zero artificial network blocking: runs over Wi-Fi LAN, Wi-Fi Direct, Bluetooth Mesh, or Tor.
 */
@MethodsNotNullByDefault
@ParametersNotNullByDefault
public class PulseCallActivity extends BriarActivity {

	public static final String ACTION_ANSWER_CALL = "org.pulse.mesh.ACTION_ANSWER_CALL";
	public static final String ACTION_DECLINE_CALL = "org.pulse.mesh.ACTION_DECLINE_CALL";

	@Inject
	PulseVoiceSessionManager voiceSessionManager;
	@Inject
	PulseMeshCoordinator meshCoordinator;

	private TextView tvCallModeBadge;
	private TextView tvCallTitle;
	private TextView tvCallStatus;
	private TextView tvCallTimer;
	private TextView tvCallTransport;
	private LinearLayout containerParticipants;
	private View rowIncoming;
	private View rowActive;
	private MaterialButton btnAccept;
	private MaterialButton btnReject;
	private MaterialButton btnMute;
	private MaterialButton btnSpeaker;
	private MaterialButton btnHangup;

	private boolean pendingAcceptAfterPerm = false;
	private final ActivityResultLauncher<String[]> callPermLauncher =
			registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(),
					results -> {
						boolean btGranted = isGranted(results, Manifest.permission.BLUETOOTH_CONNECT)
								|| isGranted(results, Manifest.permission.BLUETOOTH_SCAN)
								|| isGranted(results, Manifest.permission.BLUETOOTH_ADVERTISE);
						if (btGranted) {
							meshCoordinator.refreshTransports();
						}
						boolean micGranted = ContextCompat.checkSelfPermission(
								this, Manifest.permission.RECORD_AUDIO)
								== PackageManager.PERMISSION_GRANTED;
						if (pendingAcceptAfterPerm) {
							pendingAcceptAfterPerm = false;
							if (micGranted) {
								BriarService.updateMicrophoneForegroundType(true);
								voiceSessionManager.acceptIncomingCall();
							} else {
								Toast.makeText(this, R.string.pulse_mic_permission_needed,
										Toast.LENGTH_LONG).show();
							}
						} else if (!micGranted && results.containsKey(Manifest.permission.RECORD_AUDIO)) {
							Toast.makeText(this, R.string.pulse_mic_permission_needed,
									Toast.LENGTH_LONG).show();
						}
						refreshUi();
					});

	private final PulseVoiceSessionManager.VoiceUiListener uiListener =
			() -> runOnUiThreadUnlessDestroyed(this::refreshUi);

	@Override
	public void injectActivity(ActivityComponent component) {
		component.inject(this);
	}

	@Override
	public void onCreate(@Nullable Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
			setShowWhenLocked(true);
			setTurnScreenOn(true);
		} else {
			getWindow().addFlags(
					WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
							| WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
		}
		getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
		setContentView(R.layout.activity_pulse_call);

		tvCallModeBadge = findViewById(R.id.tvCallModeBadge);
		tvCallTitle = findViewById(R.id.tvCallTitle);
		tvCallStatus = findViewById(R.id.tvCallStatus);
		tvCallTimer = findViewById(R.id.tvCallTimer);
		tvCallTransport = findViewById(R.id.tvCallTransport);
		containerParticipants = findViewById(R.id.containerCallParticipants);
		rowIncoming = findViewById(R.id.rowIncomingCallControls);
		rowActive = findViewById(R.id.rowActiveCallControls);
		btnAccept = findViewById(R.id.btnCallAccept);
		btnReject = findViewById(R.id.btnCallReject);
		btnMute = findViewById(R.id.btnCallMute);
		btnSpeaker = findViewById(R.id.btnCallSpeaker);
		btnHangup = findViewById(R.id.btnCallHangup);

		btnAccept.setOnClickListener(v -> {
			List<String> missing = collectMissingCallPermissions();
			if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
					!= PackageManager.PERMISSION_GRANTED) {
				pendingAcceptAfterPerm = true;
				callPermLauncher.launch(missing.toArray(new String[0]));
				return;
			}
			if (!missing.isEmpty()) {
				callPermLauncher.launch(missing.toArray(new String[0]));
			}
			BriarService.updateMicrophoneForegroundType(true);
			voiceSessionManager.acceptIncomingCall();
			refreshUi();
		});
		btnReject.setOnClickListener(v -> {
			voiceSessionManager.rejectIncomingCall();
			finish();
		});
		btnMute.setOnClickListener(v -> {
			voiceSessionManager.toggleMute();
			refreshUi();
		});
		btnSpeaker.setOnClickListener(v -> {
			voiceSessionManager.toggleSpeakerphone();
			refreshUi();
		});
		btnHangup.setOnClickListener(v -> {
			voiceSessionManager.endLiveCall();
			finish();
		});

		if (voiceSessionManager.getCallState() != PulseVoiceSessionManager.CallState.RINGING_INCOMING) {
			List<String> missing = collectMissingCallPermissions();
			if (!missing.isEmpty()) {
				callPermLauncher.launch(missing.toArray(new String[0]));
			}
		}
		handleActionIntent(getIntent());
		refreshUi();
	}

	private List<String> collectMissingCallPermissions() {
		List<String> missing = new ArrayList<>();
		if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
				!= PackageManager.PERMISSION_GRANTED) {
			missing.add(Manifest.permission.RECORD_AUDIO);
		}
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
			addIfMissing(missing, Manifest.permission.BLUETOOTH_CONNECT);
			addIfMissing(missing, Manifest.permission.BLUETOOTH_SCAN);
			addIfMissing(missing, Manifest.permission.BLUETOOTH_ADVERTISE);
		}
		return missing;
	}

	private void addIfMissing(List<String> list, String perm) {
		if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
			list.add(perm);
		}
	}

	private static boolean isGranted(Map<String, Boolean> results, String perm) {
		Boolean v = results.get(perm);
		return v != null && v;
	}

	@Override
	protected void onNewIntent(Intent intent) {
		super.onNewIntent(intent);
		setIntent(intent);
		handleActionIntent(intent);
		refreshUi();
	}

	private void handleActionIntent(@Nullable Intent intent) {
		if (intent == null) return;
		String action = intent.getAction();
		if (ACTION_ANSWER_CALL.equals(action)) {
			List<String> missing = collectMissingCallPermissions();
			if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
					!= PackageManager.PERMISSION_GRANTED) {
				pendingAcceptAfterPerm = true;
				callPermLauncher.launch(missing.toArray(new String[0]));
			} else {
				if (!missing.isEmpty()) {
					callPermLauncher.launch(missing.toArray(new String[0]));
				}
				BriarService.updateMicrophoneForegroundType(true);
				voiceSessionManager.acceptIncomingCall();
			}
		} else if (ACTION_DECLINE_CALL.equals(action)) {
			voiceSessionManager.rejectIncomingCall();
			finish();
		}
	}

	@Override
	public void onStart() {
		super.onStart();
		voiceSessionManager.addUiListener(uiListener);
		refreshUi();
	}

	@Override
	public void onStop() {
		voiceSessionManager.removeUiListener(uiListener);
		super.onStop();
	}

	private void refreshUi() {
		PulseVoiceSessionManager.CallMode mode = voiceSessionManager.getCallMode();
		PulseVoiceSessionManager.CallState state = voiceSessionManager.getCallState();
		if (state == PulseVoiceSessionManager.CallState.IDLE
				|| (mode != PulseVoiceSessionManager.CallMode.LIVE_1TO1
				&& mode != PulseVoiceSessionManager.CallMode.LIVE_GROUP)) {
			if (!isFinishing()) finish();
			return;
		}

		tvCallModeBadge.setText(mode == PulseVoiceSessionManager.CallMode.LIVE_GROUP
				? R.string.pulse_group_live_call_badge
				: R.string.pulse_1to1_live_call_badge);
		String title = voiceSessionManager.getCallTitle();
		tvCallTitle.setText(title.isEmpty() ? getString(R.string.pulse_live_call_title) : title);
		tvCallStatus.setText(voiceSessionManager.getStatusMessage());
		tvCallTransport.setText(voiceSessionManager.getActiveTransportLabel());

		if (state == PulseVoiceSessionManager.CallState.ACTIVE) {
			int sec = voiceSessionManager.getCallElapsedSec();
			tvCallTimer.setText(String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60));
			tvCallTimer.setVisibility(View.VISIBLE);
		} else {
			tvCallTimer.setVisibility(View.GONE);
		}

		boolean incoming = state == PulseVoiceSessionManager.CallState.RINGING_INCOMING;
		rowIncoming.setVisibility(incoming ? View.VISIBLE : View.GONE);
		rowActive.setVisibility(incoming ? View.GONE : View.VISIBLE);

		if (mode == PulseVoiceSessionManager.CallMode.LIVE_GROUP) {
			btnAccept.setText(R.string.pulse_call_join);
			btnHangup.setText(R.string.pulse_call_leave_group);
		} else {
			btnAccept.setText(R.string.pulse_call_accept);
			btnHangup.setText(R.string.pulse_call_hangup);
		}

		boolean muted = voiceSessionManager.getAudioEngine().isMuted();
		btnMute.setText(muted ? R.string.pulse_voice_unmute : R.string.pulse_voice_mute);
		btnMute.setBackgroundColor(muted ? 0xFFB91C1C : 0x00000000);

		boolean speaker = voiceSessionManager.getAudioEngine().isSpeakerphone();
		btnSpeaker.setText(speaker ? R.string.pulse_voice_speaker_on : R.string.pulse_voice_earpiece);

		renderParticipants(voiceSessionManager.getLiveParticipants());
	}

	private void renderParticipants(List<PulseVoiceSessionManager.LiveParticipant> participants) {
		containerParticipants.removeAllViews();
		for (PulseVoiceSessionManager.LiveParticipant p : participants) {
			LinearLayout row = new LinearLayout(this);
			row.setOrientation(LinearLayout.HORIZONTAL);
			row.setGravity(Gravity.CENTER_VERTICAL);
			row.setBackgroundColor(p.speaking ? 0xFF1E3A2F : 0xFF1E293B);
			int padH = dp(14);
			int padV = dp(10);
			row.setPadding(padH, padV, padH, padV);
			LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
					LinearLayout.LayoutParams.MATCH_PARENT,
					LinearLayout.LayoutParams.WRAP_CONTENT);
			lp.bottomMargin = dp(8);
			row.setLayoutParams(lp);

			TextView tvName = new TextView(this);
			LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
					0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
			tvName.setLayoutParams(nameLp);
			tvName.setTextColor(0xFFFFFFFF);
			tvName.setTextSize(15f);
			tvName.setText((p.speaking ? "\uD83D\uDD0A " : "\u2022 ") + p.displayName);

			TextView tvState = new TextView(this);
			tvState.setTextSize(12f);
			if (p.muted) {
				tvState.setTextColor(0xFFFCA5A5);
				tvState.setText(R.string.pulse_call_participant_muted);
			} else if (p.speaking) {
				tvState.setTextColor(0xFF84CC16);
				tvState.setText(R.string.pulse_call_participant_speaking);
			} else {
				tvState.setTextColor(0xFF94A3B8);
				tvState.setText(R.string.pulse_call_participant_listening);
			}

			row.addView(tvName);
			row.addView(tvState);
			containerParticipants.addView(row);
		}
	}

	private int dp(int value) {
		float density = getResources().getDisplayMetrics().density;
		return Math.round(value * density);
	}
}
