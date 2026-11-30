package org.pulse.mesh.voice;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class PulseOpusAndFloorControlTest {

	@Test
	public void testOpusBitrateProfilesAndVadDtx() throws Exception {
		assertEquals(16_000, PulseOpusCodec.sampleRateForBitrate(8));
		assertEquals(16_000, PulseOpusCodec.sampleRateForBitrate(12));
		assertEquals(24_000, PulseOpusCodec.sampleRateForBitrate(16));
		assertEquals(320, PulseOpusCodec.frameSamplesForSampleRate(16_000));
		assertEquals(480, PulseOpusCodec.frameSamplesForSampleRate(24_000));

		byte[] opusHead = PulseOpusCodec.buildOpusHead(16_000, 1);
		assertEquals(19, opusHead.length);
		assertEquals('O', opusHead[0]);
		assertEquals('p', opusHead[1]);

		PulseOpusCodec codec = new PulseOpusCodec(12, false);
		short[] speech = new short[320];
		for (int i = 0; i < speech.length; i++) {
			speech[i] = (short) (Math.sin(i * 0.2) * 8000);
		}
		byte[] encoded = codec.encodeFrame(speech, speech.length);
		assertTrue(encoded.length > 0 && encoded.length < 320);

		PulseOpusCodec.VoicePacket pkt = new PulseOpusCodec.VoicePacket(
				PulseOpusCodec.FLAG_OPUS | PulseOpusCodec.FLAG_HAS_FEC,
				7, 12345, encoded, new byte[]{1, 2, 3});
		PulseOpusCodec.VoicePacket parsed = PulseOpusCodec.VoicePacket.decode(pkt.encode());
		assertEquals(7, parsed.seq);
		assertEquals(12345, parsed.timestampMs);
		assertTrue(parsed.hasFec());
		assertEquals(encoded.length, parsed.payload.length);
		assertEquals(3, parsed.fecPayload.length);

		short[] decoded = codec.decodeFrame(parsed.payload, false);
		assertEquals(320, decoded.length);

		// VAD / DTX silence suppression test
		PulseOpusCodec.VoiceActivityDetector vad = new PulseOpusCodec.VoiceActivityDetector(-40.0, 2);
		assertTrue(vad.isSpeechActive(speech, speech.length));
		short[] silence = new short[320];
		assertTrue(vad.isSpeechActive(silence, silence.length)); // hangover 1
		assertTrue(vad.isSpeechActive(silence, silence.length)); // hangover 2
		assertFalse(vad.isSpeechActive(silence, silence.length)); // DTX suppressed
		assertTrue(vad.shouldSendDtxKeepalive());
		codec.release();
	}

	@Test
	public void testManagedGroupFloorControlAndAdminModeration() {
		long t = 10_000L;
		PulseGroupFloorController ctrl = new PulseGroupFloorController(
				"group1", "alice", "alice");
		ctrl.join("alice", "Alice", t);
		ctrl.join("bob", "Bob", t);
		ctrl.join("carol", "Carol", t);

		// Bob takes floor
		assertTrue(ctrl.requestFloor("bob", t));
		assertEquals("bob", ctrl.getCurrentSpeakerId());

		// Carol requests floor -> queued behind Bob
		assertFalse(ctrl.requestFloor("carol", t + 100));
		assertEquals(1, ctrl.getQueueSize());
		assertTrue(ctrl.isQueued("carol"));

		// Bob releases -> Carol automatically promoted
		ctrl.releaseFloor("bob", t + 500);
		assertEquals("carol", ctrl.getCurrentSpeakerId());
		assertEquals(0, ctrl.getQueueSize());

		// Lease expiration after 45s clears floor
		ctrl.tick(t + 500 + PulseGroupFloorController.MAX_TURN_LEASE_MS + 1);
		assertNull(ctrl.getCurrentSpeakerId());

		// Non-admin cannot mute or revoke
		assertFalse(ctrl.adminMuteAll("bob", t + 60_000));
		assertTrue(ctrl.requestFloor("bob", t + 60_000));

		// Admin revokes floor & mutes Bob
		assertTrue(ctrl.adminSetMuted("alice", "bob", true, t + 61_000));
		assertNull(ctrl.getCurrentSpeakerId());
		assertFalse(ctrl.requestFloor("bob", t + 62_000));
	}
}
