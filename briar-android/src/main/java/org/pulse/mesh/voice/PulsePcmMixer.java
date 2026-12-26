package org.pulse.mesh.voice;

import java.util.List;

/**
 * Real-time multi-speaker PCM 16-bit audio mixer with smooth soft-knee limiter
 * and lightweight linear sample-rate resampler for heterogeneous group calls.
 */
public final class PulsePcmMixer {

	private static final int LINEAR_THRESHOLD = 24_000;
	private static final int MAX_AMPLITUDE = 32_767;
	private static final double HEADROOM = MAX_AMPLITUDE - LINEAR_THRESHOLD;

	private PulsePcmMixer() {
	}

	/**
	 * Mixes an arbitrary number of simultaneous speaker PCM frames into a single
	 * {@code targetLength}-sample mono PCM16 output buffer without hard clipping.
	 */
	public static short[] mixFrames(List<short[]> speakerFrames, int targetLength) {
		if (targetLength <= 0) return new short[0];
		if (speakerFrames == null || speakerFrames.isEmpty()) {
			return new short[targetLength];
		}
		if (speakerFrames.size() == 1) {
			short[] single = speakerFrames.get(0);
			if (single != null && single.length == targetLength) {
				return single;
			}
		}
		int[] sum = new int[targetLength];
		for (int s = 0; s < speakerFrames.size(); s++) {
			short[] frame = speakerFrames.get(s);
			if (frame == null || frame.length == 0) continue;
			int n = Math.min(targetLength, frame.length);
			for (int i = 0; i < n; i++) {
				sum[i] += frame[i];
			}
		}
		short[] out = new short[targetLength];
		for (int i = 0; i < targetLength; i++) {
			out[i] = softLimit(sum[i]);
		}
		return out;
	}

	/**
	 * Smooth soft-knee limiter: linear up to +/-24,000 and smoothly compresses
	 * excess energy asymptotically into [-32767, 32767] using tanh.
	 */
	public static short softLimit(int sample) {
		int abs = Math.abs(sample);
		if (abs <= LINEAR_THRESHOLD) {
			return (short) sample;
		}
		double excess = (abs - LINEAR_THRESHOLD) / 16_000.0;
		double limited = LINEAR_THRESHOLD + HEADROOM * Math.tanh(excess);
		int rounded = (int) Math.min(MAX_AMPLITUDE, Math.round(limited));
		return (short) (sample < 0 ? -rounded : rounded);
	}

	/**
	 * Resamples mono PCM16 from {@code inRate} to {@code outRate} using linear interpolation.
	 */
	public static short[] resampleLinear(short[] in, int inRate, int outRate) {
		if (in == null || in.length == 0 || inRate <= 0 || outRate <= 0 || inRate == outRate) {
			return in == null ? new short[0] : in;
		}
		int outLen = Math.max(1, (int) Math.round((double) in.length * outRate / inRate));
		short[] out = new short[outLen];
		if (in.length == 1) {
			for (int i = 0; i < outLen; i++) out[i] = in[0];
			return out;
		}
		double step = (double) (in.length - 1) / (double) Math.max(1, outLen - 1);
		for (int i = 0; i < outLen; i++) {
			double pos = i * step;
			int idx = (int) pos;
			double frac = pos - idx;
			short s0 = in[idx];
			short s1 = idx + 1 < in.length ? in[idx + 1] : s0;
			out[i] = (short) Math.round(s0 + frac * (s1 - s0));
		}
		return out;
	}
}
