package org.pulse.mesh.voice;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for Full-Duplex Live Calls:
 * - Multi-speaker PCM mixer + soft-knee limiter (no clipping distortion)
 * - Linear resampler for heterogeneous speaker rates (16 kHz / 24 kHz / 48 kHz)
 * - Adaptive Jitter Buffer ordering, wraparound & 1-packet FEC recovery
 * - Opus 24 kbps HD profile
 */
public class PulseLiveCallAndMixerTest {

	@Test
	public void testMultiSpeakerPcmMixerSoftKneeLimiterPreventsClipping() {
		short[] s1 = new short[320];
		short[] s2 = new short[320];
		short[] s3 = new short[320];
		Arrays.fill(s1, (short) 20_000);
		Arrays.fill(s2, (short) 20_000);
		Arrays.fill(s3, (short) 20_000);

		short[] mixed = PulsePcmMixer.mixFrames(Arrays.asList(s1, s2, s3), 320);
		assertEquals(320, mixed.length);
		// Total unclipped sum is +60,000, which soft-knee limiter must bound <= 32767 and keep >= 28000
		assertTrue(mixed[0] <= 32_767 && mixed[0] > 28_000);

		// Below linear threshold, single speaker passes bit-exactly
		short[] quiet = new short[320];
		Arrays.fill(quiet, (short) -5_000);
		short[] single = PulsePcmMixer.mixFrames(Collections.singletonList(quiet), 320);
		assertEquals(-5_000, single[100]);

		// Cancellation check
		short[] neg = new short[320];
		Arrays.fill(neg, (short) -20_000);
		short[] cancelled = PulsePcmMixer.mixFrames(Arrays.asList(s1, neg), 320);
		assertEquals(0, cancelled[0]);
	}

	@Test
	public void testLinearResamplerScalesLengthsAcrossRates() {
		short[] pcm24k = new short[480]; // 20 ms @ 24 kHz
		for (int i = 0; i < pcm24k.length; i++) {
			pcm24k[i] = (short) (Math.sin(i * 0.1) * 10_000);
		}
		short[] down16k = PulsePcmMixer.resampleLinear(pcm24k, 24_000, 16_000);
		assertEquals(320, down16k.length);

		short[] up48k = PulsePcmMixer.resampleLinear(down16k, 16_000, 48_000);
		assertEquals(960, up48k.length);
	}

	@Test
	public void testJitterBufferReordersOutOfOrderAndRecoversFec() {
		PulseJitterBuffer jb = new PulseJitterBuffer();
		long t0 = 1_000L;

		// Push seq 20 before seq 19 (simulating multipath out-of-order arrival)
		jb.push(new PulseOpusCodec.VoicePacket(
				PulseOpusCodec.FLAG_OPUS | PulseOpusCodec.FLAG_HAS_FEC,
				20, 40, new byte[]{2, 2}, new byte[]{9, 9}), 16_000, t0);
		jb.push(new PulseOpusCodec.VoicePacket(
				PulseOpusCodec.FLAG_OPUS,
				19, 20, new byte[]{1, 1}, new byte[0]), 16_000, t0 + 10);

		PulseJitterBuffer.BufferedFrame first = jb.pollNext(t0 + 20);
		assertNotNull(first);
		assertEquals(19, first.seq);
		assertEquals(1, first.payload[0]);

		PulseJitterBuffer.BufferedFrame second = jb.pollNext(t0 + 40);
		assertNotNull(second);
		assertEquals(20, second.seq);
		assertEquals(2, second.payload[0]);

		// Drop seq 21, push seq 22 with FEC piggyback for seq 21, plus seq 23
		jb.push(new PulseOpusCodec.VoicePacket(
				PulseOpusCodec.FLAG_OPUS | PulseOpusCodec.FLAG_HAS_FEC,
				22, 80, new byte[]{4, 4}, new byte[]{3, 3}), 16_000, t0 + 60);
		jb.push(new PulseOpusCodec.VoicePacket(
				PulseOpusCodec.FLAG_OPUS,
				23, 100, new byte[]{5, 5}, new byte[0]), 16_000, t0 + 80);

		PulseJitterBuffer.BufferedFrame recovered21 = jb.pollNext(t0 + 85);
		assertNotNull(recovered21);
		assertEquals(21, recovered21.seq);
		assertEquals(3, recovered21.payload[0]); // recovered via FEC

		PulseJitterBuffer.BufferedFrame frame22 = jb.pollNext(t0 + 105);
		assertNotNull(frame22);
		assertEquals(22, frame22.seq);
		assertEquals(4, frame22.payload[0]);

		PulseJitterBuffer.BufferedFrame frame23 = jb.pollNext(t0 + 125);
		assertNotNull(frame23);
		assertEquals(23, frame23.seq);

		assertNull(jb.pollNext(t0 + 145));
	}

	@Test
	public void testOpus24KbpsHdProfile() {
		assertEquals(24_000, PulseOpusCodec.sampleRateForBitrate(24));
		assertEquals(480, PulseOpusCodec.frameSamplesForSampleRate(24_000));
		PulseOpusCodec codec = new PulseOpusCodec(24, false);
		assertEquals(24_000, codec.getSampleRate());
		assertEquals(480, codec.getFrameSamples());
		codec.release();
	}
}
