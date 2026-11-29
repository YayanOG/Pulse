package org.pulse.mesh.video;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

/**
 * Intercepts HLS (.m3u8) live TV & stream playlists, automatically selects the
 * SD / lowest-bitrate official variant track, and rewrites media segment URLs
 * (.ts / .m4s) through {@link PulseLocalMediaServer} so every segment travels
 * over {@link org.pulse.mesh.net.PulseMultipathRouter}.
 */
public final class PulseHlsInterceptor {

	private static final Pattern BANDWIDTH_PATTERN = Pattern.compile("BANDWIDTH=(\\d+)");
	private static final Pattern RESOLUTION_PATTERN = Pattern.compile("RESOLUTION=(\\d+)x(\\d+)");

	public static final class HlsVariant {
		public final String url;
		public final long bandwidth;
		public final int height;

		public HlsVariant(String url, long bandwidth, int height) {
			this.url = url;
			this.bandwidth = bandwidth;
			this.height = height;
		}
	}

	private PulseHlsInterceptor() {
	}

	public static boolean isHlsPlaylistUrl(@Nullable String url) {
		if (url == null) return false;
		String lower = url.toLowerCase();
		return lower.contains(".m3u8");
	}

	public static boolean isMasterPlaylist(String m3u8Content) {
		return m3u8Content != null && m3u8Content.contains("#EXT-X-STREAM-INF");
	}

	public static List<HlsVariant> parseMasterVariants(String m3u8Content, String baseUrl) {
		List<HlsVariant> variants = new ArrayList<>();
		String[] lines = m3u8Content.split("\\r?\\n");
		long pendingBw = Long.MAX_VALUE;
		int pendingHeight = 0;
		boolean expectingUri = false;

		for (String raw : lines) {
			String line = raw.trim();
			if (line.isEmpty()) continue;
			if (line.startsWith("#EXT-X-STREAM-INF:")) {
				pendingBw = Long.MAX_VALUE;
				pendingHeight = 0;
				Matcher bw = BANDWIDTH_PATTERN.matcher(line);
				if (bw.find()) {
					try {
						pendingBw = Long.parseLong(bw.group(1));
					} catch (NumberFormatException ignored) {
					}
				}
				Matcher res = RESOLUTION_PATTERN.matcher(line);
				if (res.find()) {
					try {
						pendingHeight = Integer.parseInt(res.group(2));
					} catch (NumberFormatException ignored) {
					}
				}
				expectingUri = true;
			} else if (expectingUri && !line.startsWith("#")) {
				variants.add(new HlsVariant(resolveUrl(baseUrl, line), pendingBw, pendingHeight));
				expectingUri = false;
			}
		}
		return variants;
	}

	@Nullable
	public static HlsVariant selectLowestBitrateSdVariant(List<HlsVariant> variants) {
		if (variants.isEmpty()) return null;
		HlsVariant bestSd = null;
		HlsVariant lowestOverall = null;
		for (HlsVariant v : variants) {
			if (lowestOverall == null || v.bandwidth < lowestOverall.bandwidth) {
				lowestOverall = v;
			}
			if (v.height == 0 || v.height <= 480) {
				if (bestSd == null || v.bandwidth < bestSd.bandwidth) {
					bestSd = v;
				}
			}
		}
		return bestSd != null ? bestSd : lowestOverall;
	}

	public static String rewriteMediaPlaylist(String mediaPlaylist, String playlistBaseUrl,
			String localProxyPrefix) {
		String[] lines = mediaPlaylist.split("\\r?\\n");
		StringBuilder out = new StringBuilder();
		for (String raw : lines) {
			String line = raw.trim();
			if (line.isEmpty()) continue;
			if (line.startsWith("#")) {
				out.append(line).append('\n');
			} else {
				String absUrl = resolveUrl(playlistBaseUrl, line);
				out.append(localProxyPrefix)
						.append(URLEncoder.encode(absUrl, StandardCharsets.UTF_8))
						.append('\n');
			}
		}
		return out.toString();
	}

	public static String resolveUrl(String baseUrl, String relativeOrAbsolute) {
		try {
			return URI.create(baseUrl).resolve(relativeOrAbsolute).toString();
		} catch (Exception e) {
			return relativeOrAbsolute;
		}
	}
}
