package org.pulse.mesh.video;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class YouTubeStreamSelectorTest {

	@Test
	public void testPrefersAv1UpTo720pOr480pOnSingleBluetooth() {
		List<YouTubeStreamSelector.MediaFormat> formats = Arrays.asList(
				new YouTubeStreamSelector.MediaFormat(398, "https://v/av1_720", "video/mp4", "av01.0.05M.08", 720, 900_000, false),
				new YouTubeStreamSelector.MediaFormat(397, "https://v/av1_480", "video/mp4", "av01.0.04M.08", 480, 500_000, false),
				new YouTubeStreamSelector.MediaFormat(247, "https://v/vp9_720", "video/webm", "vp09.00.31.08", 720, 1_100_000, false),
				new YouTubeStreamSelector.MediaFormat(250, "https://a/opus_64", "audio/webm", "opus", 0, 64_000, true),
				new YouTubeStreamSelector.MediaFormat(251, "https://a/opus_128", "audio/webm", "opus", 0, 128_000, true)
		);

		YouTubeStreamSelector.SelectedStreams multi =
				YouTubeStreamSelector.selectBestPair(formats, false, 3_000_000L);
		assertNotNull(multi.video);
		assertEquals("AV1", multi.codecLabel);
		assertEquals(720, multi.video.height);
		assertNotNull(multi.audio);
		assertEquals(64_000, multi.audio.bitrateBps);

		YouTubeStreamSelector.SelectedStreams singleBt =
				YouTubeStreamSelector.selectBestPair(formats, true, 300_000L);
		assertNotNull(singleBt.video);
		assertEquals("AV1", singleBt.codecLabel);
		assertEquals(480, singleBt.video.height);
	}

	@Test
	public void testFallsBackToVp9ThenBlocksHdOnAvc1() {
		List<YouTubeStreamSelector.MediaFormat> vp9List = Arrays.asList(
				new YouTubeStreamSelector.MediaFormat(247, "https://v/vp9_720", "video/webm", "vp09.00.31.08", 720, 1_200_000, false),
				new YouTubeStreamSelector.MediaFormat(244, "https://v/vp9_480", "video/webm", "vp09.00.30.08", 480, 600_000, false),
				new YouTubeStreamSelector.MediaFormat(249, "https://a/opus_48", "audio/webm", "opus", 0, 48_000, true)
		);
		YouTubeStreamSelector.SelectedStreams slowVp9 =
				YouTubeStreamSelector.selectBestPair(vp9List, false, 700_000L);
		assertEquals("VP9", slowVp9.codecLabel);
		assertEquals(480, slowVp9.video.height);

		YouTubeStreamSelector.SelectedStreams fastVp9 =
				YouTubeStreamSelector.selectBestPair(vp9List, false, 2_500_000L);
		assertEquals("VP9", fastVp9.codecLabel);
		assertEquals(720, fastVp9.video.height);

		List<YouTubeStreamSelector.MediaFormat> avcOnly = Arrays.asList(
				new YouTubeStreamSelector.MediaFormat(137, "https://v/avc_1080", "video/mp4", "avc1.640028", 1080, 3_000_000, false),
				new YouTubeStreamSelector.MediaFormat(136, "https://v/avc_720", "video/mp4", "avc1.4d401f", 720, 1_500_000, false),
				new YouTubeStreamSelector.MediaFormat(134, "https://v/avc_360", "video/mp4", "avc1.4d401e", 360, 450_000, false),
				new YouTubeStreamSelector.MediaFormat(250, "https://a/opus_56", "audio/webm", "opus", 0, 56_000, true)
		);
		YouTubeStreamSelector.SelectedStreams avcRes =
				YouTubeStreamSelector.selectBestPair(avcOnly, false, 10_000_000L);
		assertEquals("AVC1-SD", avcRes.codecLabel);
		assertNotNull(avcRes.video);
		assertTrue("AVC1 must block HD >=720p", avcRes.video.height <= 480);
		assertEquals(360, avcRes.video.height);
	}
}
