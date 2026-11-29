package org.pulse.mesh.video;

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
				return server.buildPlayerHtml(res.title, videoUrl, audioUrl, badge);
			}
			if (res.hlsManifestUrl != null) {
				String hlsProxy = server.buildHlsProxyUrl(res.hlsManifestUrl);
				return server.buildPlayerHtml(res.title, hlsProxy, "",
						"Pulse Live HLS SD");
			}
		} catch (Exception ignored) {
		}
		return null;
	}

	public synchronized void stop() {
		if (localMediaServer != null) {
			localMediaServer.stop();
			localMediaServer = null;
		}
	}
}
