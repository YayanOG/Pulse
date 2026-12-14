package org.pulse.mesh.media;

import android.net.Uri;
import android.os.Bundle;
import android.widget.ImageButton;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import org.briarproject.briar.R;
import org.briarproject.briar.android.activity.ActivityComponent;
import org.briarproject.briar.android.activity.BriarActivity;

import java.io.File;
import java.io.IOException;

import javax.annotation.Nullable;

/**
 * Integrated local MP4 player for Pulse chat and group videos.
 * Extends {@link BriarActivity} to enforce app lock/PIN protection and validates that
 * the requested video path resolves canonically within {@code files/pulse_videos/}.
 */
public class PulseVideoPlayerActivity extends BriarActivity {

	public static final String EXTRA_VIDEO_PATH = "pulse_video_path";
	public static final String EXTRA_VIDEO_TITLE = "pulse_video_title";
	private static final String PULSE_VIDEOS_DIR = "pulse_videos";

	@Nullable
	private VideoView videoView;
	private int savedPositionMs = 0;
	private boolean videoPrepared = false;

	@Override
	public void injectActivity(ActivityComponent component) {
		component.inject(this);
	}

	@Override
	public void onCreate(@Nullable Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		setContentView(R.layout.activity_pulse_video_player);

		String path = getIntent().getStringExtra(EXTRA_VIDEO_PATH);
		String title = getIntent().getStringExtra(EXTRA_VIDEO_TITLE);

		TextView tvTitle = findViewById(R.id.tvVideoPlayerTitle);
		tvTitle.setText(title != null && !title.isEmpty()
				? title : getString(R.string.pulse_video_player_title));

		ImageButton btnClose = findViewById(R.id.btnCloseVideoPlayer);
		btnClose.setOnClickListener(v -> finish());

		videoView = findViewById(R.id.pulseVideoView);
		File safeFile = resolveSafeVideoFile(getFilesDir(), path);
		if (safeFile == null) {
			Toast.makeText(this, R.string.pulse_video_missing, Toast.LENGTH_SHORT).show();
			finish();
			return;
		}

		MediaController controller = new MediaController(this);
		controller.setAnchorView(videoView);
		videoView.setMediaController(controller);
		videoView.setVideoURI(Uri.fromFile(safeFile));
		videoView.setOnPreparedListener(mp -> {
			videoPrepared = true;
			if (savedPositionMs > 0) {
				videoView.seekTo(savedPositionMs);
			}
			videoView.start();
		});
		videoView.setOnErrorListener((mp, what, extra) -> {
			Toast.makeText(this, R.string.pulse_video_play_error, Toast.LENGTH_SHORT).show();
			return true;
		});
	}

	@Override
	public void onResume() {
		super.onResume();
		if (videoView != null && videoPrepared && !videoView.isPlaying()) {
			if (savedPositionMs > 0) {
				videoView.seekTo(savedPositionMs);
			}
			videoView.start();
		}
	}

	@Override
	protected void onPause() {
		super.onPause();
		if (videoView != null && videoView.isPlaying()) {
			savedPositionMs = videoView.getCurrentPosition();
			videoView.pause();
		}
	}

	@Override
	protected void onDestroy() {
		if (videoView != null) {
			try {
				videoView.stopPlayback();
			} catch (Throwable ignored) {
			}
		}
		super.onDestroy();
	}

	/**
	 * Resolves {@code requestedPath} canonically and ensures it resides inside
	 * {@code <filesDir>/pulse_videos/} and is an existing regular file.
	 */
	@Nullable
	public static File resolveSafeVideoFile(@Nullable File filesDir,
			@Nullable String requestedPath) {
		if (filesDir == null || requestedPath == null || requestedPath.trim().isEmpty()) {
			return null;
		}
		try {
			File allowedDir = new File(filesDir, PULSE_VIDEOS_DIR).getCanonicalFile();
			File candidate = new File(requestedPath).getCanonicalFile();
			String allowedPrefix = allowedDir.getPath();
			if (!allowedPrefix.endsWith(File.separator)) {
				allowedPrefix = allowedPrefix + File.separator;
			}
			if (!candidate.getPath().startsWith(allowedPrefix)) {
				return null;
			}
			return candidate.isFile() ? candidate : null;
		} catch (IOException e) {
			return null;
		}
	}
}
