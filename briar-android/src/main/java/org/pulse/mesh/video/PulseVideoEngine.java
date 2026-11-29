package org.pulse.mesh.video;

import android.util.Log;

import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.net.PulsePeerNode;

import java.io.IOException;
import java.util.List;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Coordinates YouTube adaptive extraction, live TV HLS SD selection,
 * social feed autoplay blocking, and localhost RAID media streaming.
 */
@Singleton
public class PulseVideoEngine {

	private static final String TAG = "PulseVideo";
	private final PulseMultipathRouter router;
	private final PulseYouTubeExtractor youTubeExtractor = new PulseYouTubeExtractor();
	@Nullable
	private volatile PulseLocalMediaServer localMediaServer;

	@Inject
	public PulseVideoEngine(PulseMultipathRouter router) {
		this.router = router;
	}

	public synchronized PulseLocalMediaServer getOrStartMediaServer() throws IOException {
		if (localMediaServer == null) {
			localMediaServer = new PulseLocalMediaServer(router);
		}
		return localMediaServer;
	}

	public boolean isSingleBluetoothOnlyMode() {
		List<PulsePeerNode> gateways = router.getInternetGateways();
		if (gateways.size() != 1) return false;
		return gateways.get(0).getLinkType() == PulsePeerNode.LinkType.BLUETOOTH;
	}

	@Nullable
	public String tryBuildAdaptiveYouTubeHtml(String url) {
		String videoId = PulseYouTubeExtractor.extractVideoId(url);
		if (videoId == null) return null;
		try {
			PulseMultipathRouter.MeshStatusSnapshot snap = router.getStatusSnapshot();
			PulseYouTubeExtractor.ExtractionResult res = youTubeExtractor.extract(
					videoId, router, isSingleBluetoothOnlyMode(), snap.combinedThroughputBps);
			PulseLocalMediaServer server = getOrStartMediaServer();
			YouTubeStreamSelector.SelectedStreams sel = res.selected;
			if (sel.video != null) {
				String videoUrl = sel.video.url;
				String audioUrl = sel.audio != null ? sel.audio.url : "";
				int audioKbps = sel.audio != null ? Math.max(32, sel.audio.bitrateBps / 1000) : 48;
				String badge = "Pulse Adaptive: " + sel.codecLabel + " " + sel.video.height
						+ "p · Opus " + audioKbps + " kbps";
				Log.i(TAG, "Resolved adaptive YouTube stream for " + videoId + " -> " + badge);
				return server.buildPlayerHtml(res.title, videoUrl, audioUrl, badge);
			}
			if (res.hlsManifestUrl != null) {
				String hlsProxy = server.buildHlsProxyUrl(res.hlsManifestUrl);
				Log.i(TAG, "Resolved Live HLS SD stream for " + videoId);
				return server.buildPlayerHtml(res.title, hlsProxy, "",
						"Pulse Live HLS SD");
			}
			return buildPrivacyEmbedFallbackHtml(videoId, res.title);
		} catch (Exception e) {
			Log.w(TAG, "Adaptive YouTube fallback to nocookie embed for " + videoId + ": " + e.getMessage());
			return buildPrivacyEmbedFallbackHtml(videoId, "YouTube (" + videoId + ")");
		}
	}

	private static String buildPrivacyEmbedFallbackHtml(String videoId, String title) {
		String safeTitle = title.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
		return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
				+ "<meta name='viewport' content='width=device-width,initial-scale=1'>"
				+ "<style>body{margin:0;background:#08111A;color:#E6F1F5;font-family:sans-serif;padding:12px;}"
				+ ".badge{display:inline-block;background:#0D5C63;color:#00E5A3;padding:4px 10px;"
				+ "border-radius:10px;font-size:12px;font-weight:bold;margin-bottom:8px;}"
				+ "iframe{width:100%;height:56vw;max-height:58vh;border:0;border-radius:8px;background:#000;}"
				+ "h3{margin:8px 0 6px;font-size:16px;}</style></head><body>"
				+ "<div class='badge'>Pulse Sin Rastreo · youtube-nocookie</div>"
				+ "<h3>" + safeTitle + "</h3>"
				+ "<iframe src='https://www.youtube-nocookie.com/embed/" + videoId
				+ "?playsinline=1&rel=0&modestbranding=1' allowfullscreen></iframe>"
				+ "</body></html>";
	}

	public synchronized void stop() {
		if (localMediaServer != null) {
			localMediaServer.stop();
			localMediaServer = null;
		}
	}
}
