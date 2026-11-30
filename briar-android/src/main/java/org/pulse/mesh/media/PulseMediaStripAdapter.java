package org.pulse.mesh.media;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.text.format.Formatter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.briarproject.briar.R;
import org.briarproject.briar.api.pulse.PulseMediaItem;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

/**
 * Horizontal strip adapter showing Pulse compressed videos in 1:1 chats & private groups.
 */
public class PulseMediaStripAdapter extends RecyclerView.Adapter<PulseMediaStripAdapter.Holder> {

	public interface OnVideoClickListener {
		void onVideoClicked(PulseMediaItem item);
	}

	private final List<PulseMediaItem> items = new ArrayList<>();
	private final OnVideoClickListener listener;

	public PulseMediaStripAdapter(OnVideoClickListener listener) {
		this.listener = listener;
	}

	public void submitList(List<PulseMediaItem> next) {
		items.clear();
		if (next != null) items.addAll(next);
		notifyDataSetChanged();
	}

	@NonNull
	@Override
	public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
		View v = LayoutInflater.from(parent.getContext())
				.inflate(R.layout.item_pulse_video_card, parent, false);
		return new Holder(v);
	}

	@Override
	public void onBindViewHolder(@NonNull Holder h, int position) {
		PulseMediaItem item = items.get(position);
		byte[] thumb = item.getThumbnailJpeg();
		if (thumb != null && thumb.length > 0) {
			Bitmap bmp = BitmapFactory.decodeByteArray(thumb, 0, thumb.length);
			h.ivThumb.setImageBitmap(bmp);
		} else {
			h.ivThumb.setImageDrawable(null);
		}

		String dur = formatDuration(item.getDurationMs());
		String size = Formatter.formatShortFileSize(h.itemView.getContext(), item.getTotalBytes());
		if (item.isComplete()) {
			h.tvPlay.setText("▶");
			h.pbTransfer.setVisibility(View.GONE);
			h.tvMeta.setText((item.isIncoming() ? "↓ " : "↑ ") + dur + " • " + size);
		} else {
			int pct = item.getProgressPercent();
			h.tvPlay.setText(pct + "%");
			h.pbTransfer.setVisibility(View.VISIBLE);
			h.pbTransfer.setProgress(pct);
			h.tvMeta.setText("Sincronizando " + pct + "% • " + size);
		}
		h.itemView.setOnClickListener(v -> listener.onVideoClicked(item));
	}

	@Override
	public int getItemCount() {
		return items.size();
	}

	private static String formatDuration(long ms) {
		long sec = Math.max(0L, ms / 1000L);
		long m = sec / 60L;
		long s = sec % 60L;
		return String.format(Locale.US, "%d:%02d", m, s);
	}

	static class Holder extends RecyclerView.ViewHolder {
		final ImageView ivThumb;
		final TextView tvPlay;
		final TextView tvMeta;
		final ProgressBar pbTransfer;

		Holder(@NonNull View itemView) {
			super(itemView);
			ivThumb = itemView.findViewById(R.id.ivVideoThumb);
			tvPlay = itemView.findViewById(R.id.tvVideoPlayIcon);
			tvMeta = itemView.findViewById(R.id.tvVideoMeta);
			pbTransfer = itemView.findViewById(R.id.pbVideoTransfer);
		}
	}
}
