package org.pulse.mesh.voice;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import javax.annotation.Nullable;

/**
 * Ultra-low-power Opus speech codec + DTX (Discontinuous Transmission) + FEC packet framer.
 *
 * Profiles:
 * - 8 kbps mono @ 16 kHz (320 samples / 20 ms)
 * - 12 kbps mono @ 16 kHz (320 samples / 20 ms)
 * - 16 kbps mono @ 24 kHz (480 samples / 20 ms)
 *
 * Uses Android's native {@link MediaCodec} {@code audio/opus} on API 29+ when available,
 * with a deterministic 4-bit IMA-ADPCM fallback on older APIs / JVM test environments.
 */
public class PulseOpusCodec {

	private static final String TAG = "PulseOpus";
	public static final int CODEC_OPUS = 1;
	public static final int CODEC_ADPCM_FALLBACK = 2;
	public static final int OPUS_NATIVE_OUTPUT_SAMPLE_RATE = 48_000;

	public static final int FLAG_OPUS = 1;
	public static final int FLAG_DTX_SILENCE = 1 << 1;
	public static final int FLAG_HAS_FEC = 1 << 2;

	public static final class EncodedFrame {
		public final byte[] data;
		public final boolean isOpus;

		public EncodedFrame(byte[] data, boolean isOpus) {
			this.data = data;
			this.isOpus = isOpus;
		}
	}

	public static int sampleRateForBitrate(int bitrateKbps) {
		return bitrateKbps >= 16 ? 24_000 : 16_000;
	}

	public static int frameSamplesForSampleRate(int sampleRate) {
		return sampleRate / 50; // 20 ms frame
	}

	/**
	 * Energy-based Voice Activity Detector with 300 ms hangover for DTX silence suppression.
	 */
	public static final class VoiceActivityDetector {
		private final double thresholdDbfs;
		private final int hangoverFrames;
		private int activeHangover = 0;
		private int silentRun = 0;

		public VoiceActivityDetector(double thresholdDbfs, int hangoverFrames) {
			this.thresholdDbfs = thresholdDbfs;
			this.hangoverFrames = hangoverFrames;
		}

		public VoiceActivityDetector() {
			this(-48.0, 15); // 15 * 20ms = 300ms hangover
		}

		public static double computeRmsDbfs(short[] pcm, int len) {
			if (len <= 0) return -96.0;
			double sumSq = 0.0;
			for (int i = 0; i < len; i++) {
				double norm = pcm[i] / 32768.0;
				sumSq += norm * norm;
			}
			double rms = Math.sqrt(sumSq / len);
			if (rms < 1e-5) return -96.0;
			return 20.0 * Math.log10(rms);
		}

		public boolean isSpeechActive(short[] pcm, int len) {
			double db = computeRmsDbfs(pcm, len);
			if (db >= thresholdDbfs) {
				activeHangover = hangoverFrames;
				silentRun = 0;
				return true;
			}
			if (activeHangover > 0) {
				activeHangover--;
				silentRun = 0;
				return true;
			}
			silentRun++;
			return false;
		}

		public boolean shouldSendDtxKeepalive() {
			return silentRun == 1 || (silentRun % 20 == 0);
		}
	}

	public static final class VoicePacket {
		public final int flags;
		public final int seq;
		public final int timestampMs;
		public final byte[] payload;
		public final byte[] fecPayload;

		public VoicePacket(int flags, int seq, int timestampMs, byte[] payload, byte[] fecPayload) {
			this.flags = flags;
			this.seq = seq & 0xFFFF;
			this.timestampMs = timestampMs;
			this.payload = payload == null ? new byte[0] : payload;
			this.fecPayload = fecPayload == null ? new byte[0] : fecPayload;
		}

		public boolean isOpus() {
			return (flags & FLAG_OPUS) != 0;
		}

		public boolean isDtxSilence() {
			return (flags & FLAG_DTX_SILENCE) != 0;
		}

		public boolean hasFec() {
			return (flags & FLAG_HAS_FEC) != 0 && fecPayload.length > 0;
		}

		public byte[] encode() {
			int fecLen = hasFec() ? Math.min(255, fecPayload.length) : 0;
			int effectiveFlags = fecLen > 0 ? (flags | FLAG_HAS_FEC) : (flags & ~FLAG_HAS_FEC);
			ByteBuffer buf = ByteBuffer.allocate(1 + 2 + 4 + 2 + payload.length + 1 + fecLen);
			buf.put((byte) (effectiveFlags & 0xFF));
			buf.putShort((short) (seq & 0xFFFF));
			buf.putInt(timestampMs);
			buf.putShort((short) payload.length);
			if (payload.length > 0) buf.put(payload);
			buf.put((byte) (fecLen & 0xFF));
			if (fecLen > 0) buf.put(fecPayload, 0, fecLen);
			return buf.array();
		}

		public static VoicePacket decode(byte[] raw) throws IOException {
			if (raw == null || raw.length < 10) {
				throw new IOException("Truncated voice packet");
			}
			ByteBuffer buf = ByteBuffer.wrap(raw);
			int flags = buf.get() & 0xFF;
			int seq = buf.getShort() & 0xFFFF;
			int ts = buf.getInt();
			int len = buf.getShort() & 0xFFFF;
			if (buf.remaining() < len + 1) {
				throw new IOException("Truncated voice payload");
			}
			byte[] payload = new byte[len];
			if (len > 0) buf.get(payload);
			int fecLen = buf.get() & 0xFF;
			byte[] fec = new byte[0];
			if (fecLen > 0 && buf.remaining() >= fecLen) {
				fec = new byte[fecLen];
				buf.get(fec);
			}
			return new VoicePacket(flags, seq, ts, payload, fec);
		}
	}

	private volatile int bitrateKbps;
	private final int sampleRate;
	private final int frameSamples;
	@Nullable
	private MediaCodec nativeEncoder;
	@Nullable
	private MediaCodec nativeDecoder;
	private boolean usingNativeOpus = false;
	private volatile boolean released = false;
	// Android's c2.android.opus.decoder decodes Opus frames at 48 kHz PCM by default (RFC 7845)
	private volatile int decoderOutputSampleRate = OPUS_NATIVE_OUTPUT_SAMPLE_RATE;
	private long encPtsUs = 0L;
	private long decPtsUs = 0L;

	// Lightweight IMA-ADPCM fallback state for API < 29 or JVM tests
	private int encStepIndex = 0;
	private int encPredicted = 0;
	private int decStepIndex = 0;
	private int decPredicted = 0;

	public PulseOpusCodec(int bitrateKbps, boolean tryNativeHardware) {
		this(bitrateKbps, tryNativeHardware, false);
	}

	public static PulseOpusCodec createDecoderOnly(int bitrateKbps, boolean tryNativeHardware) {
		return new PulseOpusCodec(bitrateKbps, tryNativeHardware, true);
	}

	public static int clampBitrateKbps(int bitrateKbps) {
		return bitrateKbps <= 8 ? 8 : (bitrateKbps >= 24 ? 24 : (bitrateKbps >= 16 ? 16 : 12));
	}

	private PulseOpusCodec(int bitrateKbps, boolean tryNativeHardware, boolean decoderOnly) {
		this.bitrateKbps = clampBitrateKbps(bitrateKbps);
		this.sampleRate = sampleRateForBitrate(this.bitrateKbps);
		this.frameSamples = frameSamplesForSampleRate(this.sampleRate);
		if (tryNativeHardware && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
			initNativeOpus(decoderOnly);
		}
	}

	/**
	 * Adjusts target Opus bitrate dynamically without releasing {@link MediaCodec} or altering
	 * the capture {@code sampleRate} so {@link android.media.AudioRecord} remains synchronized.
	 */
	public synchronized boolean updateBitrateLive(int newBitrateKbps) {
		if (released) return false;
		int clamped = clampBitrateKbps(newBitrateKbps);
		this.bitrateKbps = clamped;
		if (usingNativeOpus && nativeEncoder != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
			try {
				Bundle params = new Bundle();
				params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped * 1000);
				nativeEncoder.setParameters(params);
			} catch (Throwable ignored) {
			}
		}
		return true;
	}

	public int getBitrateKbps() {
		return bitrateKbps;
	}

	public int getSampleRate() {
		return sampleRate;
	}

	public int getFrameSamples() {
		return frameSamples;
	}

	public int getCodecId() {
		return usingNativeOpus ? CODEC_OPUS : CODEC_ADPCM_FALLBACK;
	}

	public boolean isUsingNativeOpus() {
		return usingNativeOpus;
	}

	public int getDecoderOutputSampleRate() {
		return decoderOutputSampleRate;
	}

	public int getPlaybackSampleRate(boolean isOpusPayload, int fallbackSampleRate) {
		if (isOpusPayload && usingNativeOpus) {
			return decoderOutputSampleRate;
		}
		return fallbackSampleRate > 0 ? fallbackSampleRate : sampleRate;
	}

	private void initNativeOpus(boolean decoderOnly) {
		try {
			if (!decoderOnly) {
				MediaFormat encFmt = MediaFormat.createAudioFormat(
						MediaFormat.MIMETYPE_AUDIO_OPUS, sampleRate, 1);
				encFmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000);
				encFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frameSamples * 2 * 2);
				nativeEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
				nativeEncoder.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
				nativeEncoder.start();
			}

			// RFC 7845 / Android c2.android.opus.decoder outputs 48 kHz PCM regardless of OpusHead input rate
			MediaFormat decFmt = MediaFormat.createAudioFormat(
					MediaFormat.MIMETYPE_AUDIO_OPUS, OPUS_NATIVE_OUTPUT_SAMPLE_RATE, 1);
			decFmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096);
			decFmt.setByteBuffer("csd-0", ByteBuffer.wrap(buildOpusHead(sampleRate, 1)));
			ByteBuffer csd1 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0L);
			csd1.flip();
			ByteBuffer csd2 = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(80_000_000L);
			csd2.flip();
			decFmt.setByteBuffer("csd-1", csd1);
			decFmt.setByteBuffer("csd-2", csd2);
			nativeDecoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
			nativeDecoder.configure(decFmt, null, null, 0);
			nativeDecoder.start();
			decoderOutputSampleRate = OPUS_NATIVE_OUTPUT_SAMPLE_RATE;

			usingNativeOpus = true;
			safeLogI("Native Android Opus MediaCodec active ("
					+ (decoderOnly ? "decoder-only" : bitrateKbps + " kbps")
					+ ", capture=" + sampleRate + " Hz, decoderOut=" + decoderOutputSampleRate + " Hz)");
		} catch (Throwable e) {
			safeLogW("Native Opus MediaCodec unavailable, using ADPCM fallback: " + e.getMessage());
			releaseNative();
			usingNativeOpus = false;
		}
	}

	@Nullable
	public synchronized EncodedFrame encodeFrameWithMeta(short[] pcm, int sampleCount) {
		if (released) return null;
		if (usingNativeOpus && nativeEncoder != null) {
			byte[] encoded = encodeNativeOpus(pcm, sampleCount);
			if (encoded == null) {
				// Encoder still priming or no packet ready yet: never fall back to ADPCM with FLAG_OPUS!
				return null;
			}
			if (encoded.length > 0) {
				return new EncodedFrame(encoded, true);
			}
			return null;
		}
		return new EncodedFrame(encodeAdpcm(pcm, sampleCount), false);
	}

	public synchronized byte[] encodeFrame(short[] pcm, int sampleCount) {
		if (released) return new byte[0];
		if (usingNativeOpus && nativeEncoder != null) {
			byte[] encoded = encodeNativeOpus(pcm, sampleCount);
			if (encoded != null && encoded.length > 0) {
				return encoded;
			}
		}
		return encodeAdpcm(pcm, sampleCount);
	}

	public synchronized short[] decodeFrame(byte[] encoded, boolean isOpusPayload) {
		if (released) return new short[0];
		if (isOpusPayload && usingNativeOpus && nativeDecoder != null) {
			short[] decoded = decodeNativeOpus(encoded);
			if (decoded != null && decoded.length > 0) {
				return decoded;
			}
			return new short[0];
		}
		if (!isOpusPayload) {
			return decodeAdpcm(encoded, frameSamples);
		}
		return new short[0];
	}

	@Nullable
	private byte[] encodeNativeOpus(short[] pcm, int sampleCount) {
		if (nativeEncoder == null) return null;
		try {
			int inIdx = nativeEncoder.dequeueInputBuffer(5_000);
			if (inIdx >= 0) {
				ByteBuffer inBuf = nativeEncoder.getInputBuffer(inIdx);
				if (inBuf == null) {
					nativeEncoder.queueInputBuffer(inIdx, 0, 0, encPtsUs, 0);
					return null;
				}
				inBuf.clear();
				inBuf.order(ByteOrder.LITTLE_ENDIAN);
				int count = Math.min(sampleCount, inBuf.remaining() / 2);
				for (int i = 0; i < count; i++) {
					inBuf.putShort(pcm[i]);
				}
				long pts = encPtsUs;
				encPtsUs += 20_000L;
				nativeEncoder.queueInputBuffer(inIdx, 0, count * 2, pts, 0);
			}
			MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
			for (int i = 0; i < 4; i++) {
				int outIdx = nativeEncoder.dequeueOutputBuffer(info, i == 0 ? 10_000 : 2_000);
				if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
					continue;
				}
				if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER || outIdx < 0) {
					return null;
				}
				ByteBuffer outBuf = nativeEncoder.getOutputBuffer(outIdx);
				if (outBuf == null || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || info.size <= 0) {
					nativeEncoder.releaseOutputBuffer(outIdx, false);
					continue;
				}
				byte[] out = new byte[info.size];
				outBuf.position(info.offset);
				outBuf.limit(info.offset + info.size);
				outBuf.get(out);
				nativeEncoder.releaseOutputBuffer(outIdx, false);
				return out;
			}
		} catch (Throwable e) {
			safeLogW("encodeNativeOpus error: " + e.getMessage());
		}
		return null;
	}

	@Nullable
	private short[] decodeNativeOpus(byte[] encoded) {
		if (nativeDecoder == null) return null;
		List<short[]> drained = null;
		try {
			MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
			int inIdx = -1;
			for (int attempt = 0; attempt < 3; attempt++) {
				inIdx = nativeDecoder.dequeueInputBuffer(5_000);
				if (inIdx >= 0) break;
				// Drain pending output buffers first so bursty packets never stall or drop input frames
				drained = drainDecoderOutputs(nativeDecoder, info, drained, 0);
			}
			if (inIdx >= 0) {
				ByteBuffer inBuf = nativeDecoder.getInputBuffer(inIdx);
				if (inBuf == null) {
					nativeDecoder.queueInputBuffer(inIdx, 0, 0, decPtsUs, 0);
					return combineChunks(drained);
				}
				inBuf.clear();
				int len = Math.min(encoded.length, inBuf.remaining());
				inBuf.put(encoded, 0, len);
				long pts = decPtsUs;
				decPtsUs += 20_000L;
				nativeDecoder.queueInputBuffer(inIdx, 0, len, pts, 0);
			}
			for (int i = 0; i < 4; i++) {
				int outIdx = nativeDecoder.dequeueOutputBuffer(info, i == 0 ? 10_000 : 2_000);
				if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
					updateDecoderOutputSampleRate(nativeDecoder.getOutputFormat());
					continue;
				}
				if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER || outIdx < 0) {
					break;
				}
				short[] samples = readPcmOutputBuffer(nativeDecoder, outIdx, info);
				if (samples != null && samples.length > 0) {
					if (drained == null) drained = new ArrayList<>(2);
					drained.add(samples);
					break;
				}
			}
			return combineChunks(drained);
		} catch (Throwable e) {
			safeLogW("decodeNativeOpus error: " + e.getMessage());
		}
		return combineChunks(drained);
	}

	@Nullable
	private List<short[]> drainDecoderOutputs(MediaCodec decoder,
			MediaCodec.BufferInfo info, @Nullable List<short[]> acc, long timeoutUs) {
		for (int i = 0; i < 8; i++) {
			int outIdx = decoder.dequeueOutputBuffer(info, timeoutUs);
			if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
				updateDecoderOutputSampleRate(decoder.getOutputFormat());
				continue;
			}
			if (outIdx < 0) break;
			short[] samples = readPcmOutputBuffer(decoder, outIdx, info);
			if (samples != null && samples.length > 0) {
				if (acc == null) acc = new ArrayList<>(4);
				acc.add(samples);
			}
		}
		return acc;
	}

	private void updateDecoderOutputSampleRate(MediaFormat outFmt) {
		if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
			int sr = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
			if (sr > 0) {
				decoderOutputSampleRate = sr;
				safeLogI("Opus decoder output format changed: sampleRate=" + sr + " Hz");
			}
		}
	}

	@Nullable
	private static short[] readPcmOutputBuffer(MediaCodec decoder, int outIdx,
			MediaCodec.BufferInfo info) {
		ByteBuffer outBuf = decoder.getOutputBuffer(outIdx);
		if (outBuf == null || info.size <= 0) {
			decoder.releaseOutputBuffer(outIdx, false);
			return null;
		}
		outBuf.position(info.offset);
		outBuf.limit(info.offset + info.size);
		outBuf.order(ByteOrder.LITTLE_ENDIAN);
		short[] samples = new short[info.size / 2];
		for (int s = 0; s < samples.length; s++) {
			samples[s] = outBuf.getShort();
		}
		decoder.releaseOutputBuffer(outIdx, false);
		return samples;
	}

	@Nullable
	private static short[] combineChunks(@Nullable List<short[]> chunks) {
		if (chunks == null || chunks.isEmpty()) return null;
		if (chunks.size() == 1) return chunks.get(0);
		int total = 0;
		for (short[] c : chunks) total += c.length;
		short[] merged = new short[total];
		int pos = 0;
		for (short[] c : chunks) {
			System.arraycopy(c, 0, merged, pos, c.length);
			pos += c.length;
		}
		return merged;
	}

	private static void safeLogI(String msg) {
		try {
			Log.i(TAG, msg);
		} catch (Throwable ignored) {
		}
	}

	private static void safeLogW(String msg) {
		try {
			Log.w(TAG, msg);
		} catch (Throwable ignored) {
		}
	}

	public static byte[] buildOpusHead(int sampleRate, int channels) {
		ByteBuffer head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
		head.put(new byte[]{'O', 'p', 'u', 's', 'H', 'e', 'a', 'd'});
		head.put((byte) 1); // version
		head.put((byte) channels);
		head.putShort((short) 0); // pre-skip
		head.putInt(sampleRate);
		head.putShort((short) 0); // output gain
		head.put((byte) 0); // mapping family
		return head.array();
	}

	public synchronized void release() {
		released = true;
		releaseNative();
	}

	private void releaseNative() {
		if (nativeEncoder != null) {
			try {
				nativeEncoder.stop();
			} catch (Exception ignored) {
			}
			nativeEncoder.release();
			nativeEncoder = null;
		}
		if (nativeDecoder != null) {
			try {
				nativeDecoder.stop();
			} catch (Exception ignored) {
			}
			nativeDecoder.release();
			nativeDecoder = null;
		}
	}

	// ---- Deterministic IMA-ADPCM 4-bit speech fallback ----
	private static final int[] STEP_TABLE = {
			7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
			34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
			157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544,
			598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707,
			1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871,
			5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635,
			13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
	};
	private static final int[] INDEX_TABLE = {
			-1, -1, -1, -1, 2, 4, 6, 8,
			-1, -1, -1, -1, 2, 4, 6, 8
	};

	private byte[] encodeAdpcm(short[] pcm, int count) {
		int n = Math.min(count, pcm.length);
		byte[] out = new byte[3 + (n + 1) / 2];
		out[0] = (byte) (encPredicted & 0xFF);
		out[1] = (byte) ((encPredicted >>> 8) & 0xFF);
		out[2] = (byte) (encStepIndex & 0xFF);
		for (int i = 0; i < n; i++) {
			int step = STEP_TABLE[encStepIndex];
			int diff = pcm[i] - encPredicted;
			int nibble = 0;
			if (diff < 0) {
				nibble = 8;
				diff = -diff;
			}
			int delta = step >> 3;
			if (diff >= step) {
				nibble |= 4;
				diff -= step;
				delta += step;
			}
			if (diff >= (step >> 1)) {
				nibble |= 2;
				diff -= (step >> 1);
				delta += (step >> 1);
			}
			if (diff >= (step >> 2)) {
				nibble |= 1;
				delta += (step >> 2);
			}
			if ((nibble & 8) != 0) encPredicted -= delta;
			else encPredicted += delta;
			if (encPredicted > 32767) encPredicted = 32767;
			if (encPredicted < -32768) encPredicted = -32768;

			encStepIndex += INDEX_TABLE[nibble];
			if (encStepIndex < 0) encStepIndex = 0;
			if (encStepIndex > 88) encStepIndex = 88;

			int bytePos = 3 + (i >> 1);
			if ((i & 1) == 0) out[bytePos] = (byte) (nibble & 0x0F);
			else out[bytePos] |= (byte) ((nibble & 0x0F) << 4);
		}
		return out;
	}

	private short[] decodeAdpcm(byte[] data, int maxSamples) {
		if (data == null || data.length < 4) return new short[maxSamples];
		decPredicted = (short) ((data[0] & 0xFF) | ((data[1] & 0xFF) << 8));
		decStepIndex = Math.max(0, Math.min(88, data[2] & 0xFF));
		int totalSamples = Math.min(maxSamples, (data.length - 3) * 2);
		short[] pcm = new short[totalSamples];
		for (int i = 0; i < totalSamples; i++) {
			int byteVal = data[3 + (i >> 1)] & 0xFF;
			int nibble = (i & 1) == 0 ? (byteVal & 0x0F) : ((byteVal >>> 4) & 0x0F);
			int step = STEP_TABLE[decStepIndex];
			int delta = step >> 3;
			if ((nibble & 4) != 0) delta += step;
			if ((nibble & 2) != 0) delta += (step >> 1);
			if ((nibble & 1) != 0) delta += (step >> 2);
			if ((nibble & 8) != 0) decPredicted -= delta;
			else decPredicted += delta;
			if (decPredicted > 32767) decPredicted = 32767;
			if (decPredicted < -32768) decPredicted = -32768;
			decStepIndex += INDEX_TABLE[nibble];
			if (decStepIndex < 0) decStepIndex = 0;
			if (decStepIndex > 88) decStepIndex = 88;
			pcm[i] = (short) decPredicted;
		}
		return pcm;
	}
}
