package org.pulse.mesh.video;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.pulse.mesh.net.PulseMultipathRouter;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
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
 * Resolves adaptive video (AV1 / VP9 / AVC1-SD) + Opus audio formats across resilient
 * InnerTube client profiles and applies {@link YouTubeStreamSelector}.
 */
public class PulseYouTubeExtractor {

	private static final String INNERTUBE_PLAYER_URL =
			"https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
	private static final Pattern WATCH_V = Pattern.compile("[?&]v=([a-zA-Z0-9_-]{11})");
	private static final Pattern PATH_ID = Pattern.compile("/(?:shorts|embed|live)/([a-zA-Z0-9_-]{11})");
	private static final ObjectMapper MAPPER = new ObjectMapper();

	private static final class ClientProfile {
		final String clientJson;
		final String userAgent;

		ClientProfile(String clientJson, String userAgent) {
			this.clientJson = clientJson;
			this.userAgent = userAgent;
		}
	}

	private static final ClientProfile[] PROFILES = {
			new ClientProfile(
					"\"clientName\":\"ANDROID_VR\",\"clientVersion\":\"1.60.19\","
							+ "\"deviceMake\":\"Oculus\",\"deviceModel\":\"Quest 3\","
							+ "\"androidSdkVersion\":32,\"osName\":\"Android\",\"osVersion\":\"12L\",\"hl\":\"es\"",
					"com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
			),
			new ClientProfile(
					"\"clientName\":\"IOS\",\"clientVersion\":\"19.45.4\","
							+ "\"deviceMake\":\"Apple\",\"deviceModel\":\"iPhone16,2\","
							+ "\"osName\":\"iPhone\",\"osVersion\":\"18.1.0.22B83\",\"hl\":\"es\"",
					"com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X;)"
			),
			new ClientProfile(
					"\"clientName\":\"ANDROID\",\"clientVersion\":\"19.44.38\","
							+ "\"androidSdkVersion\":34,\"hl\":\"es\"",
					"com.google.android.youtube/19.44.38 (Linux; U; Android 14) gzip"
			)
	};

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
		OkHttpClient client = buildClient(router);
		IOException lastError = null;
		ExtractionResult fallbackResult = null;

		for (ClientProfile profile : PROFILES) {
			String jsonReq = "{\"context\":{\"client\":{" + profile.clientJson + "}},"
					+ "\"videoId\":\"" + videoId + "\","
					+ "\"contentCheckOk\":true,\"racyCheckOk\":true}";
			Request req = new Request.Builder()
					.url(INNERTUBE_PLAYER_URL)
					.header("User-Agent", profile.userAgent)
					.header("Content-Type", "application/json")
					.post(RequestBody.create(jsonReq.getBytes(StandardCharsets.UTF_8),
							MediaType.parse("application/json")))
					.build();

			try (Response resp = client.newCall(req).execute()) {
				ResponseBody body = resp.body();
				if (body == null) continue;
				JsonNode root = MAPPER.readTree(body.string());
				String title = root.path("videoDetails").path("title").asText(videoId);
				JsonNode streaming = root.path("streamingData");
				String hlsUrl = streaming.hasNonNull("hlsManifestUrl")
						? streaming.get("hlsManifestUrl").asText() : null;

				List<YouTubeStreamSelector.MediaFormat> formats = new ArrayList<>();
				collectFormats(streaming.path("adaptiveFormats"), formats);
				collectFormats(streaming.path("formats"), formats);

				YouTubeStreamSelector.SelectedStreams selected =
						YouTubeStreamSelector.selectBestPair(formats, singleBluetoothOnly, raidSpeedBps);
				ExtractionResult candidate = new ExtractionResult(videoId, title, selected, hlsUrl);
				if (selected.video != null || hlsUrl != null) {
					return candidate;
				}
				if (fallbackResult == null) {
					fallbackResult = candidate;
				}
			} catch (IOException e) {
				lastError = e;
			}
		}

		if (fallbackResult != null) return fallbackResult;
		if (lastError != null) throw lastError;
		throw new IOException("Unable to extract streams for " + videoId);
	}

	private static void collectFormats(JsonNode arr,
			List<YouTubeStreamSelector.MediaFormat> out) {
		if (!arr.isArray()) return;
		for (JsonNode n : arr) {
			String url = n.path("url").asText("");
			if (url.isEmpty()) continue;
			int itag = n.path("itag").asInt(0);
			String mime = n.path("mimeType").asText("");
			String codec = parseCodecFromMime(mime);
			int height = n.path("height").asInt(0);
			int bitrate = n.path("bitrate").asInt(0);
			boolean audioOnly = mime.startsWith("audio/");
			out.add(new YouTubeStreamSelector.MediaFormat(
					itag, url, mime, codec, height, bitrate, audioOnly));
		}
	}

	private OkHttpClient buildClient(PulseMultipathRouter router) {
		List<org.pulse.mesh.net.PulsePeerNode> gateways = router.getInternetGateways();
		if (!gateways.isEmpty()) {
			return router.createTunnelClientForPeer(
					PulseMultipathRouter.selectPeerForChunk(gateways, 0));
		}
		return router.getDirectClient();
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
