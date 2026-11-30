package org.pulse.mesh.media;

import android.net.Uri;
import android.os.Bundle;
import android.widget.ImageButton;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import org.briarproject.briar.R;

import java.io.File;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

/**
 * Integrated local MP4 player for Pulse chat and group videos.
 * Preserves playback across screen rotation via manifest configChanges.
 */
public class PulseVideoPlayerActivity extends AppCompatActivity {

	public static final String EXTRA_VIDEO_PATH = "pulse_video_path";
	public static final String EXTRA_VIDEO_TITLE = "pulse_video_title";

	private VideoView videoView;
	private int savedPositionMs = 0;

	@Override
	protected void onCreate(@Nullable Bundle savedInstanceState) {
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
		if (path == null || !new File(path).exists()) {
			Toast.makeText(this, R.string.pulse_video_missing, Toast.LENGTH_SHORT).show();
			finish();
			return;
		}

		MediaController controller = new MediaController(this);
		controller.setAnchorView(videoView);
		videoView.setMediaController(controller);
		videoView.setVideoURI(Uri.fromFile(new File(path)));
		videoView.setOnPreparedListener(mp -> {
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
	protected void onPause() {
		super.onPause();
		if (videoView != null && videoView.isPlaying()) {
			savedPositionMs = videoView.getCurrentPosition();
			videoView.pause();
		}
	}
}
