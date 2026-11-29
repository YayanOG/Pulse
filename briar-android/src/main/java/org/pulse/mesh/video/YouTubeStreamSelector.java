package org.pulse.mesh.video;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.annotation.Nullable;

/**
 * Enforces Pulse's strict client-side YouTube codec & resolution policy (zero transcoders):
 * 1. AV1 (av01): up to 720p (capped at 480p when only 1 pure Bluetooth node is active).
 * 2. VP9 (vp09/vp9): up to 720p/480p based on RAID throughput.
 * 3. AVC / H.264 (avc1): blocks HD (>=720p) and caps at SD (360p/480p).
 * 4. Separate audio: always Opus (~48-64 kbps).
 */
public final class YouTubeStreamSelector {

	public static final long VP9_HD_MIN_RAID_BPS = 1_500_000L; // 1.5 Mbps

	public static final class MediaFormat {
		public final int itag;
		public final String url;
		public final String mimeType;
		public final String codec;
		public final int height;
		public final int bitrateBps;
		public final boolean isAudioOnly;

		public MediaFormat(int itag, String url, String mimeType, String codec,
				int height, int bitrateBps, boolean isAudioOnly) {
			this.itag = itag;
			this.url = url;
			this.mimeType = mimeType == null ? "" : mimeType;
			this.codec = codec == null ? "" : codec.toLowerCase(Locale.US);
			this.height = height;
			this.bitrateBps = bitrateBps;
			this.isAudioOnly = isAudioOnly;
		}

		public boolean isAv1() {
			return codec.contains("av01");
		}

		public boolean isVp9() {
			return codec.contains("vp09") || codec.contains("vp9");
		}

		public boolean isAvc() {
			return codec.contains("avc1");
		}

		public boolean isOpus() {
			return codec.contains("opus");
		}
	}

	public static final class SelectedStreams {
		@Nullable
		public final MediaFormat video;
		@Nullable
		public final MediaFormat audio;
		public final String codecLabel;
		public final int maxAllowedHeight;

		public SelectedStreams(@Nullable MediaFormat video,
				@Nullable MediaFormat audio,
				String codecLabel,
				int maxAllowedHeight) {
			this.video = video;
			this.audio = audio;
			this.codecLabel = codecLabel;
			this.maxAllowedHeight = maxAllowedHeight;
		}
	}

	private YouTubeStreamSelector() {
	}

	public static SelectedStreams selectBestPair(List<MediaFormat> formats,
			boolean singleBluetoothOnly, long raidSpeedBps) {
		List<MediaFormat> av1 = new ArrayList<>();
		List<MediaFormat> vp9 = new ArrayList<>();
		List<MediaFormat> avc = new ArrayList<>();
		List<MediaFormat> opusAudio = new ArrayList<>();
		List<MediaFormat> otherAudio = new ArrayList<>();

		for (MediaFormat f : formats) {
			if (f.url == null || f.url.isEmpty()) continue;
			if (f.isAudioOnly || f.mimeType.startsWith("audio/")) {
				if (f.isOpus()) opusAudio.add(f);
				else otherAudio.add(f);
			} else if (f.height > 0) {
				if (f.isAv1()) av1.add(f);
				else if (f.isVp9()) vp9.add(f);
				else if (f.isAvc()) avc.add(f);
			}
		}

		MediaFormat chosenVideo = null;
		String label = "SD";
		int maxCap = 480;

		if (!av1.isEmpty()) {
			maxCap = singleBluetoothOnly ? 480 : 720;
			chosenVideo = pickHighestUpTo(av1, maxCap);
			label = "AV1";
		}
		if (chosenVideo == null && !vp9.isEmpty()) {
			maxCap = (!singleBluetoothOnly && raidSpeedBps >= VP9_HD_MIN_RAID_BPS) ? 720 : 480;
			chosenVideo = pickHighestUpTo(vp9, maxCap);
			label = "VP9";
		}
		if (chosenVideo == null && !avc.isEmpty()) {
			// Strict AVC1 policy: block HD (>=720p) and cap to SD (360p/480p)
			maxCap = 480;
			chosenVideo = pickHighestUpTo(avc, maxCap);
			label = "AVC1-SD";
		}

		MediaFormat chosenAudio = selectEfficientOpus(opusAudio);
		if (chosenAudio == null && !otherAudio.isEmpty()) {
			chosenAudio = pickLowestBitrate(otherAudio);
		}
		return new SelectedStreams(chosenVideo, chosenAudio, label, maxCap);
	}

	@Nullable
	private static MediaFormat pickHighestUpTo(List<MediaFormat> candidates, int maxHeight) {
		MediaFormat best = null;
		for (MediaFormat f : candidates) {
			if (f.height <= maxHeight) {
				if (best == null || f.height > best.height
						|| (f.height == best.height && f.bitrateBps < best.bitrateBps)) {
					best = f;
				}
			}
		}
		if (best != null) return best;
		// If all available formats exceed maxHeight for AV1/VP9, pick lowest non-HD only for AVC1?
		// For AVC1 specifically, never return >=720p.
		MediaFormat smallest = null;
		for (MediaFormat f : candidates) {
			if (f.isAvc() && f.height >= 720) continue;
			if (smallest == null || f.height < smallest.height) {
				smallest = f;
			}
		}
		return smallest;
	}

	@Nullable
	private static MediaFormat selectEfficientOpus(List<MediaFormat> opusList) {
		if (opusList.isEmpty()) return null;
		MediaFormat bestInRange = null;
		int bestDist = Integer.MAX_VALUE;
		for (MediaFormat f : opusList) {
			int kbps = f.bitrateBps / 1000;
			if (kbps >= 40 && kbps <= 72) {
				int dist = Math.abs(kbps - 56);
				if (dist < bestDist) {
					bestDist = dist;
					bestInRange = f;
				}
			}
		}
		if (bestInRange != null) return bestInRange;
		return pickLowestBitrate(opusList);
	}

	@Nullable
	private static MediaFormat pickLowestBitrate(List<MediaFormat> list) {
		MediaFormat best = null;
		for (MediaFormat f : list) {
			if (best == null || f.bitrateBps < best.bitrateBps) {
				best = f;
			}
		}
		return best;
	}
}
