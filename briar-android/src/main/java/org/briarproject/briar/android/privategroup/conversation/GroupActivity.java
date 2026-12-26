package org.briarproject.briar.android.privategroup.conversation;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.View;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.event.Event;
import org.briarproject.bramble.api.event.EventBus;
import org.briarproject.bramble.api.event.EventListener;
import org.briarproject.bramble.api.lifecycle.IoExecutor;
import org.briarproject.briar.R;
import org.briarproject.briar.android.activity.ActivityComponent;
import org.briarproject.briar.android.privategroup.creation.GroupInviteActivity;
import org.briarproject.briar.android.privategroup.memberlist.GroupMemberListActivity;
import org.briarproject.briar.android.privategroup.reveal.RevealContactsActivity;
import org.briarproject.briar.android.threaded.ThreadListActivity;
import org.briarproject.briar.android.threaded.ThreadListViewModel;
import org.briarproject.briar.android.widget.LinkDialogFragment;
import org.briarproject.briar.api.attachment.AttachmentHeader;
import org.briarproject.briar.api.privategroup.GroupMember;
import org.briarproject.briar.api.privategroup.PrivateGroup;
import org.briarproject.briar.api.pulse.PulseMediaEvent;
import org.briarproject.briar.api.pulse.PulseMediaItem;
import org.briarproject.briar.api.pulse.PulseMediaManager;
import org.briarproject.nullsafety.MethodsNotNullByDefault;
import org.briarproject.nullsafety.ParametersNotNullByDefault;
import org.pulse.mesh.media.PulseMediaStripAdapter;
import org.pulse.mesh.media.PulseVideoCompressor;
import org.pulse.mesh.media.PulseVideoPlayerActivity;
import org.pulse.mesh.settings.PulsePreferences;
import org.pulse.mesh.voice.PulseGroupFloorController;
import org.pulse.mesh.voice.PulseVoiceSessionManager;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.annotation.Nullable;
import javax.inject.Inject;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.widget.Toolbar;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LiveData;
import androidx.lifecycle.ViewModelProvider;
import org.briarproject.briar.android.view.TextSendController.SendState;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import static android.view.View.GONE;
import static android.view.View.VISIBLE;
import static org.briarproject.briar.android.activity.RequestCodes.REQUEST_GROUP_INVITE;
import static org.briarproject.briar.android.util.UiUtils.launchActivityToOpenFile;
import static org.briarproject.briar.android.util.UiUtils.observeOnce;
import static org.briarproject.briar.api.privategroup.PrivateGroupConstants.MAX_GROUP_POST_TEXT_LENGTH;
import static org.briarproject.nullsafety.NullSafety.requireNonNull;

@MethodsNotNullByDefault
@ParametersNotNullByDefault
public class GroupActivity extends
		ThreadListActivity<GroupMessageItem, GroupMessageAdapter>
		implements EventListener {

	@Inject
	ViewModelProvider.Factory viewModelFactory;
	@Inject
	EventBus eventBus;
	@Inject
	@IoExecutor
	Executor ioExecutor;
	@Inject
	PulseMediaManager pulseMediaManager;
	@Inject
	PulseVoiceSessionManager pulseVoiceSessionManager;
	@Inject
	org.pulse.mesh.net.PulseMeshCoordinator pulseMeshCoordinator;
	@Inject
	PulsePreferences pulsePreferences;

	private GroupViewModel viewModel;
	private View groupVoicePanel;
	private TextView tvGroupVoiceSpeaker;
	private TextView tvGroupVoiceQueue;
	private ChipGroup chipGroupVoiceParticipants;
	private MaterialButton btnGroupRequestFloor;
	private MaterialButton btnGroupVoiceMute;
	private MaterialButton btnGroupVoiceSpeaker;
	private View rowGroupVoiceAdmin;
	private View videoProgressBox;
	private ProgressBar pbVideoCompress;
	private TextView tvVideoCompressLabel;
	private RecyclerView rvPulseVideos;
	private PulseMediaStripAdapter pulseVideoAdapter;
	private final AtomicBoolean videoCompressCancelled = new AtomicBoolean(false);
	private boolean pendingGroupLiveCallAfterMic = false;
	private boolean isGroupCreator = false;
	private String creatorAuthorHex = "";
	private final List<ContactId> pulseMemberContacts = new ArrayList<>();
	private final Map<String, String> memberNames = new LinkedHashMap<>();

	private final PulseVoiceSessionManager.VoiceUiListener voiceUiListener =
			() -> runOnUiThreadUnlessDestroyed(this::refreshGroupVoiceUi);

	private final ActivityResultLauncher<String[]> mediaDocLauncher =
			registerForActivityResult(new ActivityResultContracts.OpenDocument(),
					this::onSingleVideoChosen);
	private final ActivityResultLauncher<String> mediaContentLauncher =
			registerForActivityResult(new ActivityResultContracts.GetContent(),
					this::onSingleVideoChosen);
	private boolean btMeshPermsRequested = false;
	private final ActivityResultLauncher<String[]> btMeshPermLauncher =
			registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(),
					map -> {
						pulseMeshCoordinator.refreshTransports();
						pulseMeshCoordinator.wakeMeshAndBridgeForMessaging();
					});
	private final ActivityResultLauncher<String> micPermissionLauncher =
			registerForActivityResult(new ActivityResultContracts.RequestPermission(),
					granted -> {
						boolean forLiveCall = pendingGroupLiveCallAfterMic;
						pendingGroupLiveCallAfterMic = false;
						if (granted) {
							if (forLiveCall) launchGroupLiveCall();
							else openGroupVoicePanel();
						} else Toast.makeText(this, R.string.pulse_mic_permission_needed,
								Toast.LENGTH_LONG).show();
					});

	@Override
	public void injectActivity(ActivityComponent component) {
		component.inject(this);
		viewModel = new ViewModelProvider(this, viewModelFactory)
				.get(GroupViewModel.class);
	}

	@Override
	protected ThreadListViewModel<GroupMessageItem> getViewModel() {
		return viewModel;
	}

	@Override
	protected GroupMessageAdapter createAdapter() {
		return new GroupMessageAdapter(this);
	}

	@Override
	public void onCreate(@Nullable Bundle state) {
		super.onCreate(state);

		Toolbar toolbar = setUpCustomToolbar(false);
		// Open member list on Toolbar click
		toolbar.setOnClickListener(v -> {
			Intent i = new Intent(GroupActivity.this,
					GroupMemberListActivity.class);
			i.putExtra(GROUP_ID, groupId.getBytes());
			startActivity(i);
		});

		String groupName = getIntent().getStringExtra(GROUP_NAME);
		if (groupName != null) setTitle(groupName);
		observeOnce(viewModel.getPrivateGroup(), this, privateGroup -> {
			setTitle(privateGroup.getName());
			creatorAuthorHex = toHex(privateGroup.getCreator().getId().getBytes());
		});
		observeOnce(viewModel.isCreator(), this, creator -> {
			isGroupCreator = creator;
			adapter.setIsCreator(creator);
			if (rowGroupVoiceAdmin != null) {
				rowGroupVoiceAdmin.setVisibility(creator ? VISIBLE : GONE);
			}
		});
		viewModel.getGroupMembers().observe(this, members -> {
			pulseMemberContacts.clear();
			memberNames.clear();
			for (GroupMember m : members) {
				memberNames.put(toHex(m.getAuthor().getId().getBytes()),
						m.getAuthor().getName());
				if (m.getContactId() != null) {
					pulseMemberContacts.add(m.getContactId());
				}
			}
		});

		// start with group disabled and enable when not dissolved
		setGroupEnabled(false);
		viewModel.isDissolved().observe(this, dissolved -> {
			setGroupEnabled(!dissolved);
			// only show dialog when no prior state
			if (dissolved && state == null) onGroupDissolved();
		});

		initPulseGroupMediaAndVoice();
		sendController.enableGalleryButton(v ->
				launchActivityToOpenFile(this, mediaDocLauncher, mediaContentLauncher, "video/*"));
	}

	@Override
	public void onStart() {
		super.onStart();
		eventBus.addListener(this);
		pulseVoiceSessionManager.addUiListener(voiceUiListener);
		restoreGroupVoicePanelIfActive();
		refreshPulseVideos();
	}

	@Override
	public void onStop() {
		super.onStop();
		eventBus.removeListener(this);
		pulseVoiceSessionManager.removeUiListener(voiceUiListener);
	}

	@Override
	protected void onDestroy() {
		super.onDestroy();
		if (!isChangingConfigurations()
				&& groupVoicePanel != null && groupVoicePanel.getVisibility() == VISIBLE) {
			pulseVoiceSessionManager.endSession();
		}
	}

	private void restoreGroupVoicePanelIfActive() {
		if (groupId != null
				&& pulseVoiceSessionManager.getCallMode() == PulseVoiceSessionManager.CallMode.WALKIE_TALKIE
				&& groupId.equals(pulseVoiceSessionManager.getActiveCallGroupId())) {
			if (groupVoicePanel != null) {
				groupVoicePanel.setVisibility(VISIBLE);
				rowGroupVoiceAdmin.setVisibility(isGroupCreator ? VISIBLE : GONE);
				refreshGroupVoiceUi();
			}
		}
	}

	@Override
	public void eventOccurred(Event e) {
		if (e instanceof PulseMediaEvent) {
			PulseMediaEvent pme = (PulseMediaEvent) e;
			if (groupId.equals(pme.getItem().getTargetGroupId())) {
				refreshPulseVideos();
			}
		}
	}

	@Override
	public boolean onCreateOptionsMenu(Menu menu) {
		// Inflate the menu items for use in the action bar
		MenuInflater inflater = getMenuInflater();
		inflater.inflate(R.menu.group_actions, menu);

		// show items based on role (which will not change, so observe once)
		observeOnce(viewModel.isCreator(), this, isCreator -> {
			menu.findItem(R.id.action_group_reveal).setVisible(!isCreator);
			menu.findItem(R.id.action_group_invite).setVisible(isCreator);
			menu.findItem(R.id.action_group_leave).setVisible(!isCreator);
			menu.findItem(R.id.action_group_dissolve).setVisible(isCreator);
		});
		super.onCreateOptionsMenu(menu);
		return true;
	}

	@Override
	public boolean onOptionsItemSelected(MenuItem item) {
		int itemId = item.getItemId();
		if (itemId == R.id.action_group_live_call) {
			requestGroupLiveCall();
			return true;
		} else if (itemId == R.id.action_group_voice) {
			toggleGroupVoicePanel();
			return true;
		} else if (itemId == R.id.action_group_member_list) {
			Intent i = new Intent(this, GroupMemberListActivity.class);
			i.putExtra(GROUP_ID, groupId.getBytes());
			startActivity(i);
			return true;
		} else if (itemId == R.id.action_group_reveal) {
			if (requireNonNull(viewModel.isCreator().getValue()))
				throw new IllegalStateException();
			Intent i = new Intent(this, RevealContactsActivity.class);
			i.putExtra(GROUP_ID, groupId.getBytes());
			startActivity(i);
			return true;
		} else if (itemId == R.id.action_group_invite) {
			if (!requireNonNull(viewModel.isCreator().getValue()))
				throw new IllegalStateException();
			Intent i = new Intent(this, GroupInviteActivity.class);
			i.putExtra(GROUP_ID, groupId.getBytes());
			startActivityForResult(i, REQUEST_GROUP_INVITE);
			return true;
		} else if (itemId == R.id.action_group_leave) {
			if (requireNonNull(viewModel.isCreator().getValue()))
				throw new IllegalStateException();
			showLeaveGroupDialog();
			return true;
		} else if (itemId == R.id.action_group_dissolve) {
			if (!requireNonNull(viewModel.isCreator().getValue()))
				throw new IllegalStateException();
			showDissolveGroupDialog();
			return true;
		}
		return super.onOptionsItemSelected(item);
	}

	@Override
	protected void onActivityResult(int request, int result,
			@Nullable Intent data) {
		if (request == REQUEST_GROUP_INVITE && result == RESULT_OK) {
			displaySnackbar(R.string.groups_invitation_sent);
		} else super.onActivityResult(request, result, data);
	}

	@Override
	protected int getMaxTextLength() {
		return MAX_GROUP_POST_TEXT_LENGTH;
	}

	@Override
	public void onReplyClick(GroupMessageItem item) {
		Boolean isDissolved = viewModel.isDissolved().getValue();
		if (isDissolved != null && !isDissolved) super.onReplyClick(item);
	}

	@Override
	public void onLinkClick(String url){
		LinkDialogFragment f = LinkDialogFragment.newInstance(url);
		f.show(getSupportFragmentManager(), f.getUniqueTag());
	}

	private void setGroupEnabled(boolean enabled) {
		sendController.setReady(enabled);
		list.getRecyclerView().setAlpha(enabled ? 1f : 0.5f);

		if (!enabled) {
			textInput.setVisibility(GONE);
			if (textInput.isKeyboardOpen()) textInput.hideSoftKeyboard();
		} else {
			textInput.setVisibility(VISIBLE);
		}
	}

	private void showLeaveGroupDialog() {
		MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(
				this, R.style.BriarDialogTheme);
		builder.setTitle(getString(R.string.groups_leave_dialog_title));
		builder.setMessage(getString(R.string.groups_leave_dialog_message));
		builder.setNegativeButton(R.string.dialog_button_leave,
				(d, w) -> deleteGroup());
		builder.setPositiveButton(R.string.cancel, null);
		builder.show();
	}

	private void showDissolveGroupDialog() {
		MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(
				this, R.style.BriarDialogTheme);
		builder.setTitle(getString(R.string.groups_dissolve_dialog_title));
		builder.setMessage(getString(R.string.groups_dissolve_dialog_message));
		builder.setNegativeButton(R.string.groups_dissolve_button,
				(d, w) -> deleteGroup());
		builder.setPositiveButton(R.string.cancel, null);
		builder.show();
	}

	private void deleteGroup() {
		// The activity is going to be destroyed by the
		// GroupRemovedEvent being fired
		viewModel.deletePrivateGroup();
	}

	private void onGroupDissolved() {
		MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(
				this, R.style.BriarDialogTheme);
		builder.setTitle(getString(R.string.groups_dissolved_dialog_title));
		builder.setMessage(getString(R.string.groups_dissolved_dialog_message));
		builder.setNeutralButton(R.string.ok, null);
		builder.show();
	}

	private void initPulseGroupMediaAndVoice() {
		groupVoicePanel = findViewById(R.id.pulseGroupVoicePanel);
		tvGroupVoiceSpeaker = findViewById(R.id.tvGroupVoiceSpeaker);
		tvGroupVoiceQueue = findViewById(R.id.tvGroupVoiceQueue);
		chipGroupVoiceParticipants = findViewById(R.id.chipGroupVoiceParticipants);
		btnGroupRequestFloor = findViewById(R.id.btnGroupRequestFloor);
		btnGroupVoiceMute = findViewById(R.id.btnGroupVoiceMute);
		btnGroupVoiceSpeaker = findViewById(R.id.btnGroupVoiceSpeaker);
		rowGroupVoiceAdmin = findViewById(R.id.rowGroupVoiceAdmin);
		MaterialButton btnLeave = findViewById(R.id.btnGroupVoiceLeave);
		MaterialButton btnRevoke = findViewById(R.id.btnGroupAdminRevoke);
		MaterialButton btnMuteAll = findViewById(R.id.btnGroupAdminMuteAll);

		videoProgressBox = findViewById(R.id.pulseVideoProgressBarBox);
		pbVideoCompress = findViewById(R.id.pbVideoCompress);
		tvVideoCompressLabel = findViewById(R.id.tvVideoCompressLabel);
		MaterialButton btnCancelCompress = findViewById(R.id.btnCancelVideoCompress);

		rvPulseVideos = findViewById(R.id.rvPulseVideos);
		rvPulseVideos.setLayoutManager(new LinearLayoutManager(
				this, LinearLayoutManager.HORIZONTAL, false));
		pulseVideoAdapter = new PulseMediaStripAdapter(item -> {
			if (!item.isComplete() || item.getLocalFilePath() == null) {
				Toast.makeText(this, getString(R.string.pulse_video_syncing,
						item.getProgressPercent()), Toast.LENGTH_SHORT).show();
				return;
			}
			Intent i = new Intent(this, PulseVideoPlayerActivity.class);
			i.putExtra(PulseVideoPlayerActivity.EXTRA_VIDEO_PATH, item.getLocalFilePath());
			i.putExtra(PulseVideoPlayerActivity.EXTRA_VIDEO_TITLE,
					getTitle() != null ? getTitle().toString() : "");
			startActivity(i);
		});
		rvPulseVideos.setAdapter(pulseVideoAdapter);
		btnCancelCompress.setOnClickListener(v -> videoCompressCancelled.set(true));

		btnLeave.setOnClickListener(v -> closeGroupVoicePanel());
		btnGroupRequestFloor.setOnClickListener(v -> {
			if (pulseVoiceSessionManager.getAudioEngine().isTransmitting()) {
				pulseVoiceSessionManager.stopTalking();
			} else {
				pulseVoiceSessionManager.beginTalking();
			}
			refreshGroupVoiceUi();
		});
		btnGroupVoiceMute.setOnClickListener(v -> {
			boolean next = !pulseVoiceSessionManager.getAudioEngine().isMuted();
			pulseVoiceSessionManager.getAudioEngine().setMuted(next);
			refreshGroupVoiceUi();
		});
		btnGroupVoiceSpeaker.setOnClickListener(v -> {
			boolean next = !pulseVoiceSessionManager.getAudioEngine().isSpeakerphone();
			pulseVoiceSessionManager.getAudioEngine().setSpeakerphone(next);
			refreshGroupVoiceUi();
		});
		btnRevoke.setOnClickListener(v -> pulseVoiceSessionManager.adminRevokeGroupFloor(groupId));
		btnMuteAll.setOnClickListener(v -> pulseVoiceSessionManager.adminMuteAllGroup(groupId));
	}

	private void refreshPulseVideos() {
		List<PulseMediaItem> media = pulseMediaManager.getMediaForTarget(groupId);
		runOnUiThreadUnlessDestroyed(() -> {
			if (rvPulseVideos == null || pulseVideoAdapter == null) return;
			pulseVideoAdapter.submitList(media);
			rvPulseVideos.setVisibility(media.isEmpty() ? GONE : VISIBLE);
		});
	}

	private void ensureBluetoothMeshPermissionsRequested() {
		if (android.os.Build.VERSION.SDK_INT >= 31
				&& !btMeshPermsRequested
				&& !org.briarproject.briar.android.util.PermissionUtils
						.areBluetoothPermissionsGranted(this)) {
			btMeshPermsRequested = true;
			btMeshPermLauncher.launch(new String[] {
					Manifest.permission.BLUETOOTH_ADVERTISE,
					Manifest.permission.BLUETOOTH_CONNECT,
					Manifest.permission.BLUETOOTH_SCAN
			});
		}
	}

	private void requestGroupLiveCall() {
		ensureBluetoothMeshPermissionsRequested();
		if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
				!= PackageManager.PERMISSION_GRANTED) {
			pendingGroupLiveCallAfterMic = true;
			micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO);
			return;
		}
		launchGroupLiveCall();
	}

	private void launchGroupLiveCall() {
		if (groupVoicePanel != null && groupVoicePanel.getVisibility() == VISIBLE) {
			closeGroupVoicePanel();
		}
		String groupTitle = getTitle() != null ? getTitle().toString() : "Pulse";
		pulseVoiceSessionManager.startGroupLiveCall(
				groupId, pulseMemberContacts, groupTitle, memberNames);
	}

	private void toggleGroupVoicePanel() {
		if (groupVoicePanel.getVisibility() == VISIBLE) {
			closeGroupVoicePanel();
			return;
		}
		ensureBluetoothMeshPermissionsRequested();
		if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
				!= PackageManager.PERMISSION_GRANTED) {
			micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO);
			return;
		}
		openGroupVoicePanel();
	}

	private void openGroupVoicePanel() {
		groupVoicePanel.setVisibility(VISIBLE);
		rowGroupVoiceAdmin.setVisibility(isGroupCreator ? VISIBLE : GONE);
		String creator = creatorAuthorHex.isEmpty()
				? pulseVoiceSessionManager.getLocalAuthorHex() : creatorAuthorHex;
		pulseVoiceSessionManager.startGroupVoiceSession(
				groupId, pulseMemberContacts, creator, memberNames);
		refreshGroupVoiceUi();
	}

	private void closeGroupVoicePanel() {
		pulseVoiceSessionManager.endSession();
		if (groupVoicePanel != null) groupVoicePanel.setVisibility(GONE);
	}

	private void refreshGroupVoiceUi() {
		if (groupVoicePanel == null || groupVoicePanel.getVisibility() != VISIBLE) return;
		String creator = creatorAuthorHex.isEmpty()
				? pulseVoiceSessionManager.getLocalAuthorHex() : creatorAuthorHex;
		PulseGroupFloorController ctrl = pulseVoiceSessionManager.getOrCreateGroupController(
				groupId, creator, memberNames);
		String speaker = ctrl.getCurrentSpeakerName();
		if (speaker != null && !speaker.isEmpty()) {
			tvGroupVoiceSpeaker.setText(getString(R.string.pulse_group_voice_speaking, speaker));
		} else {
			tvGroupVoiceSpeaker.setText(R.string.pulse_group_voice_idle);
		}
		tvGroupVoiceQueue.setText(getString(R.string.pulse_group_voice_queue, ctrl.getQueueSize()));

		boolean tx = pulseVoiceSessionManager.getAudioEngine().isTransmitting();
		btnGroupRequestFloor.setText(tx
				? R.string.pulse_group_voice_release_floor
				: R.string.pulse_group_voice_take_floor);
		boolean muted = pulseVoiceSessionManager.getAudioEngine().isMuted();
		boolean spk = pulseVoiceSessionManager.getAudioEngine().isSpeakerphone();
		btnGroupVoiceMute.setText(muted ? R.string.pulse_voice_unmute : R.string.pulse_voice_mute);
		btnGroupVoiceSpeaker.setText(spk ? R.string.pulse_voice_speaker_on : R.string.pulse_voice_speaker_off);

		chipGroupVoiceParticipants.removeAllViews();
		String currentSpeakerId = ctrl.getCurrentSpeakerId();
		for (PulseGroupFloorController.Participant p : ctrl.getParticipants()) {
			Chip chip = new Chip(this);
			String prefix = p.authorId.equals(currentSpeakerId) ? "🎙 "
					: (p.muted || p.adminMuted ? "🔇 " : "👤 ");
			chip.setText(prefix + p.displayName);
			chip.setTextSize(11f);
			if (isGroupCreator && !p.authorId.equals(pulseVoiceSessionManager.getLocalAuthorHex())) {
				chip.setOnClickListener(v -> pulseVoiceSessionManager.adminToggleMuteParticipant(
						groupId, p.authorId, !p.adminMuted));
			}
			chipGroupVoiceParticipants.addView(chip);
		}
	}

	private boolean isVideoUri(Uri uri) {
		String mime = getContentResolver().getType(uri);
		if (mime != null) return mime.startsWith("video/");
		String s = uri.toString().toLowerCase(java.util.Locale.US);
		return s.endsWith(".mp4") || s.endsWith(".mkv") || s.endsWith(".webm")
				|| s.endsWith(".3gp") || s.endsWith(".mov");
	}

	private void onSingleVideoChosen(@Nullable Uri uri) {
		if (uri == null) return;
		if (isVideoUri(uri)) {
			onVideoChosen(uri);
		} else {
			Toast.makeText(this, R.string.pulse_group_image_not_supported,
					Toast.LENGTH_LONG).show();
		}
	}

	private void onVideoChosen(@Nullable Uri uri) {
		if (uri == null) return;
		videoCompressCancelled.set(false);
		videoProgressBox.setVisibility(VISIBLE);
		pbVideoCompress.setProgress(0);
		tvVideoCompressLabel.setText(getString(R.string.pulse_video_compressing, 0));

		ioExecutor.execute(() -> {
			File tmpOut = new File(getCacheDir(),
					"pulse_grp_" + System.currentTimeMillis() + ".mp4");
			try {
				PulseVideoCompressor.CompressionResult res = PulseVideoCompressor.compress(
						this, uri, tmpOut,
						pulsePreferences.getVideoCompressionProfile(),
						pct -> runOnUiThreadUnlessDestroyed(() -> {
							pbVideoCompress.setProgress(pct);
							tvVideoCompressLabel.setText(
									getString(R.string.pulse_video_compressing, pct));
						}),
						videoCompressCancelled);

				pulseMediaManager.sendVideoToGroup(
						groupId, pulseMemberContacts, res.outputFile, res.thumbnailJpeg,
						res.durationMs, res.width, res.height, "");
				runOnUiThreadUnlessDestroyed(() -> {
					videoProgressBox.setVisibility(GONE);
					refreshPulseVideos();
					Toast.makeText(this, R.string.pulse_video_sent, Toast.LENGTH_SHORT).show();
				});
			} catch (Exception e) {
				runOnUiThreadUnlessDestroyed(() -> {
					videoProgressBox.setVisibility(GONE);
					Toast.makeText(this, getString(R.string.pulse_video_error, e.getMessage()),
							Toast.LENGTH_LONG).show();
				});
			} finally {
				if (tmpOut.exists()) {
					//noinspection ResultOfMethodCallIgnored
					tmpOut.delete();
				}
			}
		});
	}

	@Override
	public LiveData<SendState> onSendClick(@Nullable String text,
			List<AttachmentHeader> headers, long expectedAutoDeleteTimer) {
		ensureBluetoothMeshPermissionsRequested();
		pulseMeshCoordinator.wakeMeshAndBridgeForMessaging();
		return super.onSendClick(text, headers, expectedAutoDeleteTimer);
	}

	private static String toHex(byte[] bytes) {
		StringBuilder sb = new StringBuilder(bytes.length * 2);
		for (byte b : bytes) sb.append(String.format("%02x", b & 0xFF));
		return sb.toString();
	}

}
