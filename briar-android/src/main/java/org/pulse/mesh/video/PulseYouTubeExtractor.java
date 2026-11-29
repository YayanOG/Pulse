package org.pulse.mesh.video;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.pulse.mesh.net.PulseMultipathRouter;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Lightweight client-side YouTube InnerTube extractor (zero external transcoding servers).
 * Resolves adaptive video + Opus audio formats and applies {@link YouTubeStreamSelector}.
 */
public class PulseYouTubeExtractor {

	private static final String INNERTUBE_PLAYER_URL =
			"https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
	private static final Pattern WATCH_V = Pattern.compile("[?&]v=([a-zA-Z0-9_-]{11})");
	private static final Pattern PATH_ID = Pattern.compile("/(?:shorts|embed|live)/([a-zA-Z0-9_-]{11})");
	private static final ObjectMapper MAPPER = new ObjectMapper();

	public static final class ExtractionResult {
		public final String videoId;
		public final String title;
		public final YouTubeStreamSelector.SelectedStreams selected;
		@Nullable
		public final String hlsManifestUrl;

		public ExtractionResult(String videoId, String title,
				YouTubeStreamSelector.SelectedStreams selected,
				@Nullable String hlsManifestUrl) {
			this.videoId = videoId;
			this.title = title;
			this.selected = selected;
			this.hlsManifestUrl = hlsManifestUrl;
		}
	}

	@Nullable
	public static String extractVideoId(@Nullable String url) {
		if (url == null || url.isEmpty()) return null;
		try {
			URI uri = URI.create(url);
			String host = uri.getHost();
			if (host == null) return null;
			String lowerHost = host.toLowerCase();
			if (lowerHost.contains("youtu.be")) {
				String p = uri.getPath();
				if (p != null && p.length() >= 12) {
					return p.substring(1, 12);
				}
			}
			if (lowerHost.contains("youtube.com") || lowerHost.contains("youtube-nocookie.com")) {
				Matcher m = WATCH_V.matcher(url);
				if (m.find()) return m.group(1);
				String path = uri.getPath();
				if (path != null) {
					Matcher pm = PATH_ID.matcher(path);
					if (pm.find()) return pm.group(1);
				}
			}
		} catch (Exception ignored) {
		}
		return null;
	}

	public ExtractionResult extract(String videoId, PulseMultipathRouter router,
			boolean singleBluetoothOnly, long raidSpeedBps) throws IOException {
		String jsonReq = "{\"context\":{\"client\":{\"clientName\":\"ANDROID\","
				+ "\"clientVersion\":\"19.29.37\",\"androidSdkVersion\":33,\"hl\":\"es\"}},"
				+ "\"videoId\":\"" + videoId + "\"}";

		OkHttpClient client = buildClient(router);
		Request req = new Request.Builder()
				.url(INNERTUBE_PLAYER_URL)
				.header("User-Agent", "com.google.android.youtube/19.29.37 (Linux; U; Android 13) gzip")
				.header("Content-Type", "application/json")
				.post(RequestBody.create(jsonReq.getBytes(StandardCharsets.UTF_8),
						MediaType.parse("application/json")))
				.build();

		try (Response resp = client.newCall(req).execute()) {
			ResponseBody body = resp.body();
			if (body == null) throw new IOException("Empty InnerTube response");
			JsonNode root = MAPPER.readTree(body.string());
			String title = root.path("videoDetails").path("title").asText(videoId);
			JsonNode streaming = root.path("streamingData");
			String hlsUrl = streaming.hasNonNull("hlsManifestUrl")
					? streaming.get("hlsManifestUrl").asText() : null;

			List<YouTubeStreamSelector.MediaFormat> formats = new ArrayList<>();
			JsonNode adaptive = streaming.path("adaptiveFormats");
			if (adaptive.isArray()) {
				for (JsonNode n : adaptive) {
					String url = n.path("url").asText("");
					if (url.isEmpty()) continue;
					int itag = n.path("itag").asInt(0);
					String mime = n.path("mimeType").asText("");
					String codec = parseCodecFromMime(mime);
					int height = n.path("height").asInt(0);
					int bitrate = n.path("bitrate").asInt(0);
					boolean audioOnly = mime.startsWith("audio/");
					formats.add(new YouTubeStreamSelector.MediaFormat(
							itag, url, mime, codec, height, bitrate, audioOnly));
				}
			}

			YouTubeStreamSelector.SelectedStreams selected =
					YouTubeStreamSelector.selectBestPair(formats, singleBluetoothOnly, raidSpeedBps);
			return new ExtractionResult(videoId, title, selected, hlsUrl);
		}
	}

	private OkHttpClient buildClient(PulseMultipathRouter router) {
		List<org.pulse.mesh.net.PulsePeerNode> gateways = router.getInternetGateways();
		if (!gateways.isEmpty()) {
			return router.createTunnelClientForPeer(
					PulseMultipathRouter.selectPeerForChunk(gateways, 0));
		}
		return new OkHttpClient.Builder()
				.connectTimeout(15, TimeUnit.SECONDS)
				.readTimeout(20, TimeUnit.SECONDS)
				.build();
	}

	public static String parseCodecFromMime(String mimeType) {
		int idx = mimeType.indexOf("codecs=\"");
		if (idx >= 0) {
			int start = idx + 8;
			int end = mimeType.indexOf('"', start);
			if (end > start) return mimeType.substring(start, end);
		}
		return mimeType;
	}
}
