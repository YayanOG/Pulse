package org.pulse.mesh.media;

import org.briarproject.bramble.api.sync.SyncConstants;
import org.briarproject.briar.api.pulse.PulseMediaManager;
import org.briarproject.briar.pulse.PulseMediaManagerImpl;
import org.junit.Test;
import org.pulse.mesh.settings.PulsePreferences;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PulseVideoProtocolTest {

	@Test
	public void testTargetDimensionsAndBitrateScaling() {
		int[] dims360 = PulseVideoCompressor.computeTargetDimensions(1920, 1080, 640);
		assertEquals(640, dims360[0]);
		assertEquals(360, dims360[1]);
		assertEquals(0, dims360[0] % 2);
		assertEquals(0, dims360[1] % 2);

		int[] portrait = PulseVideoCompressor.computeTargetDimensions(1080, 1920, 854);
		assertEquals(480, portrait[0]);
		assertEquals(854, portrait[1]);

		int brShort = PulseVideoCompressor.calculateTargetBitrate(PulsePreferences.VIDEO_360P_MESH, 15_000L);
		assertEquals(350_000, brShort);

		int brLong = PulseVideoCompressor.calculateTargetBitrate(PulsePreferences.VIDEO_480P_BALANCED, 120_000L);
		assertTrue(brLong <= 240_000);
		assertTrue(brLong >= 120_000);
	}

	@Test
	public void testBrambleChunkSizeLimitAndSha256() {
		// Video chunks must remain strictly below Bramble's 32 KiB message body limit
		assertTrue(PulseMediaManager.MAX_CHUNK_BYTES + 1024 < SyncConstants.MAX_MESSAGE_BODY_LENGTH);
		String digest = PulseMediaManagerImpl.sha256Hex("pulse-video-test".getBytes());
		assertEquals(64, digest.length());
	}
}
