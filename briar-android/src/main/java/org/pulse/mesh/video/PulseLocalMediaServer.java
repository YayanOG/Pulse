package org.pulse.mesh.video;

import org.pulse.mesh.net.PulseMultipathRouter;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import fi.iki.elonen.NanoHTTPD;

/**
 * Localhost-only (127.0.0.1) HTTP media proxy backed by {@link PulseMultipathRouter}.
 * Streams RAID-segmented video/audio chunks and rewritten SD HLS playlists to the
 * WebView HTML5 player without using any external transcoder servers.
 */
public class PulseLocalMediaServer extends NanoHTTPD {

	private final PulseMultipathRouter router;
	private final String sessionToken = UUID.randomUUID().toString();

	public PulseLocalMediaServer(PulseMultipathRouter router) throws IOException {
		super("127.0.0.1", 0);
		this.router = router;
		start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
	}

	public String getBaseUrl() {
		return "http://127.0.0.1:" + getListeningPort();
	}

	public String buildProxyUrl(String targetUrl) {
		return getBaseUrl() + "/proxy?token=" + sessionToken
				+ "&url=" + URLEncoder.encode(targetUrl, StandardCharsets.UTF_8);
	}

	public String buildHlsProxyUrl(String m3u8Url) {
		return getBaseUrl() + "/hls?token=" + sessionToken
				+ "&url=" + URLEncoder.encode(m3u8Url, StandardCharsets.UTF_8);
	}

	public String buildPlayerHtml(String title, String videoStreamUrl,
			String audioStreamUrl, String badgeText) {
		String vProxy = videoStreamUrl.isEmpty() ? "" : buildProxyUrl(videoStreamUrl);
		String aProxy = audioStreamUrl.isEmpty() ? "" : buildProxyUrl(audioStreamUrl);
		return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
				+ "<meta name='viewport' content='width=device-width,initial-scale=1'>"
				+ "<style>body{margin:0;background:#08111A;color:#E6F1F5;font-family:sans-serif;padding:12px;}"
				+ ".badge{display:inline-block;background:#0D5C63;color:#00E5A3;padding:4px 10px;"
				+ "border-radius:10px;font-size:12px;font-weight:bold;margin-bottom:8px;}"
				+ "video{width:100%;max-height:58vh;background:#000;border-radius:8px;}"
				+ "h3{margin:8px 0 6px;font-size:16px;}</style></head><body>"
				+ "<div class='badge'>" + escape(badgeText) + "</div>"
				+ "<h3>" + escape(title) + "</h3>"
				+ "<video id='pv' controls playsinline preload='metadata' src='" + vProxy + "'></video>"
				+ (aProxy.isEmpty() ? "" : "<audio id='pa' preload='metadata' src='" + aProxy + "'></audio>")
				+ "<script>"
				+ "var v=document.getElementById('pv'),a=document.getElementById('pa');"
				+ "if(v&&a){"
				+ "  v.addEventListener('play',function(){a.currentTime=v.currentTime;a.play();});"
				+ "  v.addEventListener('pause',function(){a.pause();});"
				+ "  v.addEventListener('seeking',function(){a.currentTime=v.currentTime;});"
				+ "  v.addEventListener('ratechange',function(){a.playbackRate=v.playbackRate;});"
				+ "}"
				+ "</script></body></html>";
	}

	@Override
	public Response serve(IHTTPSession session) {
		Map<String, List<String>> params = session.getParameters();
		List<String> tokList = params.get("token");
		if (tokList == null || tokList.isEmpty() || !sessionToken.equals(tokList.get(0))) {
			return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "Forbidden");
		}
		String uri = session.getUri();
		List<String> urlList = params.get("url");
		if (urlList == null || urlList.isEmpty()) {
			return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "Missing url");
		}
		String targetUrl = urlList.get(0);

		try {
			if ("/hls".equals(uri)) {
				return serveHls(targetUrl);
			}
			return serveMediaProxy(session, targetUrl);
		} catch (IOException e) {
			return newFixedLengthResponse(Response.Status.INTERNAL_ERROR,
					MIME_PLAINTEXT, "Mesh error: " + e.getMessage());
		}
	}

	private Response serveHls(String m3u8Url) throws IOException {
		PulseMultipathRouter.HttpFetchResult res =
				router.fetchUrl(m3u8Url, new HashMap<String, String>(), false);
		String playlist = new String(res.readAllBytes(), StandardCharsets.UTF_8);
		String activePlaylistUrl = m3u8Url;
		if (PulseHlsInterceptor.isMasterPlaylist(playlist)) {
			List<PulseHlsInterceptor.HlsVariant> variants =
					PulseHlsInterceptor.parseMasterVariants(playlist, m3u8Url);
			PulseHlsInterceptor.HlsVariant chosen =
					PulseHlsInterceptor.selectLowestBitrateSdVariant(variants);
			if (chosen != null) {
				activePlaylistUrl = chosen.url;
				PulseMultipathRouter.HttpFetchResult sub =
						router.fetchUrl(activePlaylistUrl, new HashMap<String, String>(), false);
				playlist = new String(sub.readAllBytes(), StandardCharsets.UTF_8);
			}
		}
		String prefix = getBaseUrl() + "/proxy?token=" + sessionToken + "&url=";
		String rewritten = PulseHlsInterceptor.rewriteMediaPlaylist(playlist, activePlaylistUrl, prefix);
		return newFixedLengthResponse(Response.Status.OK,
				"application/vnd.apple.mpegurl", rewritten);
	}

	private Response serveMediaProxy(IHTTPSession session, String targetUrl) throws IOException {
		Map<String, String> headers = new HashMap<>();
		String range = session.getHeaders().get("range");
		if (range != null && !range.isEmpty()) {
			headers.put("Range", range);
		}
		PulseMultipathRouter.HttpFetchResult res = router.fetchUrl(targetUrl, headers, false);
		Response.IStatus status = res.statusCode == 206
				? Response.Status.PARTIAL_CONTENT : Response.Status.OK;
		if (res.contentLength > 0) {
			return newFixedLengthResponse(status, res.contentType, res.bodyStream, res.contentLength);
		}
		byte[] all = res.readAllBytes();
		return newFixedLengthResponse(status, res.contentType,
				new ByteArrayInputStream(all), all.length);
	}

	private static String escape(String s) {
		return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
	}
}
