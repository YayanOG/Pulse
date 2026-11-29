package org.pulse.mesh.video;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class PulseHlsInterceptorTest {

	@Test
	public void testSelectsLowestBitrateSdVariantAndRewritesSegments() {
		String master = "#EXTM3U\n"
				+ "#EXT-X-STREAM-INF:BANDWIDTH=4200000,RESOLUTION=1920x1080\n"
				+ "1080p/index.m3u8\n"
				+ "#EXT-X-STREAM-INF:BANDWIDTH=1800000,RESOLUTION=1280x720\n"
				+ "720p/index.m3u8\n"
				+ "#EXT-X-STREAM-INF:BANDWIDTH=450000,RESOLUTION=640x360\n"
				+ "360p/index.m3u8\n"
				+ "#EXT-X-STREAM-INF:BANDWIDTH=750000,RESOLUTION=854x480\n"
				+ "480p/index.m3u8\n";

		assertTrue(PulseHlsInterceptor.isMasterPlaylist(master));
		List<PulseHlsInterceptor.HlsVariant> variants =
				PulseHlsInterceptor.parseMasterVariants(master, "https://tv.example.com/live/master.m3u8");
		assertEquals(4, variants.size());

		PulseHlsInterceptor.HlsVariant chosen =
				PulseHlsInterceptor.selectLowestBitrateSdVariant(variants);
		assertNotNull(chosen);
		assertEquals(450_000L, chosen.bandwidth);
		assertEquals("https://tv.example.com/live/360p/index.m3u8", chosen.url);

		String media = "#EXTM3U\n#EXTINF:6.0,\nseg001.ts\n#EXTINF:6.0,\nseg002.ts\n";
		String rewritten = PulseHlsInterceptor.rewriteMediaPlaylist(
				media, chosen.url, "http://127.0.0.1:9999/proxy?token=abc&url=");
		assertTrue(rewritten.contains("http://127.0.0.1:9999/proxy?token=abc&url=https%3A%2F%2Ftv.example.com%2Flive%2F360p%2Fseg001.ts"));
	}
}
