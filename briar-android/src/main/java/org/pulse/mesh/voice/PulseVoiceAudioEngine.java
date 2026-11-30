package org.pulse.mesh.voice;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import javax.annotation.Nullable;

/**
 * Low-latency full-duplex speech audio I/O engine using {@link AudioRecord} (with hardware AEC/NS)
 * and {@link AudioTrack}, encoding/decoding via {@link PulseOpusCodec}.
 */
@SuppressLint("MissingPermission")
public class PulseVoiceAudioEngine {

	private static final String TAG = "PulseVoiceAudio";

	public interface PacketConsumer {
		void onEncodedPacket(byte[] framedPacket, int codecId, int bitrateKbps, int sampleRate);
	}

	private final Context context;
	private final AtomicBoolean transmitting = new AtomicBoolean(false);
	private final AtomicBoolean muted = new AtomicBoolean(false);
	private final AtomicBoolean speakerphone = new AtomicBoolean(true);
	private final AtomicInteger seqCounter = new AtomicInteger(0);
	private final AtomicInteger lastInputLevelDb = new AtomicInteger(-96);

	@Nullable
	private volatile PulseOpusCodec codec;
	@Nullable
	private volatile AudioTrack audioTrack;
	@Nullable
	private volatile Thread recordThread;
	private volatile int activeBitrateKbps = 12;
	private volatile boolean dtxFecEnabled = true;

	public PulseVoiceAudioEngine(Context context) {
		this.context = context.getApplicationContext();
	}

	public synchronized void configure(int bitrateKbps, boolean dtxFec, boolean speakerDefault) {
		boolean recreate = codec == null || activeBitrateKbps != bitrateKbps;
		this.activeBitrateKbps = bitrateKbps;
		this.dtxFecEnabled = dtxFec;
		setSpeakerphone(speakerDefault);
		if (recreate) {
			if (codec != null) codec.release();
			codec = new PulseOpusCodec(bitrateKbps, true);
			resetAudioTrack(codec.getPlaybackSampleRate(codec.isUsingNativeOpus(), codec.getSampleRate()));
		}
	}

	private void resetAudioTrack(int sampleRate) {
		if (audioTrack != null) {
			try {
				audioTrack.stop();
			} catch (Exception ignored) {
			}
			audioTrack.release();
			audioTrack = null;
		}
		int minBuf = AudioTrack.getMinBufferSize(
				sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
		int bufBytes = Math.max(minBuf, sampleRate / 10 * 2);
		audioTrack = new AudioTrack.Builder()
				.setAudioAttributes(new AudioAttributes.Builder()
						.setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
						.setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
						.build())
				.setAudioFormat(new AudioFormat.Builder()
						.setSampleRate(sampleRate)
						.setEncoding(AudioFormat.ENCODING_PCM_16BIT)
						.setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
						.build())
				.setBufferSizeInBytes(bufBytes)
				.setTransferMode(AudioTrack.MODE_STREAM)
				.build();
	}

	public void setMuted(boolean isMuted) {
		this.muted.set(isMuted);
	}

	public boolean isMuted() {
		return muted.get();
	}

	public void setSpeakerphone(boolean on) {
		this.speakerphone.set(on);
		try {
			AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
			if (am != null) {
				am.setMode(AudioManager.MODE_IN_COMMUNICATION);
				am.setSpeakerphoneOn(on);
			}
		} catch (Exception ignored) {
		}
	}

	public boolean isSpeakerphone() {
		return speakerphone.get();
	}

	public int getLastInputLevelDb() {
		return lastInputLevelDb.get();
	}

	public boolean isTransmitting() {
		return transmitting.get();
	}

	public void startTransmitting(PacketConsumer consumer) {
		if (!transmitting.compareAndSet(false, true)) return;
		if (codec == null) {
			configure(activeBitrateKbps, dtxFecEnabled, speakerphone.get());
		}
		final PulseOpusCodec activeCodec = codec;
		final int sr = activeCodec.getSampleRate();
		final int frameSamples = activeCodec.getFrameSamples();

		recordThread = new Thread(() -> {
			AudioRecord recorder = null;
			AcousticEchoCanceler aec = null;
			NoiseSuppressor ns = null;
			try {
				int minBuf = AudioRecord.getMinBufferSize(
						sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
				recorder = new AudioRecord(
						MediaRecorder.AudioSource.VOICE_COMMUNICATION,
						sr,
						AudioFormat.CHANNEL_IN_MONO,
						AudioFormat.ENCODING_PCM_16BIT,
						Math.max(minBuf, frameSamples * 4));
				if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
					Log.w(TAG, "AudioRecord failed to initialize");
					return;
				}
				int sessionId = recorder.getAudioSessionId();
				if (AcousticEchoCanceler.isAvailable()) {
					aec = AcousticEchoCanceler.create(sessionId);
					if (aec != null) aec.setEnabled(true);
				}
				if (NoiseSuppressor.isAvailable()) {
					ns = NoiseSuppressor.create(sessionId);
					if (ns != null) ns.setEnabled(true);
				}
				recorder.startRecording();
				short[] pcm = new short[frameSamples];
				PulseOpusCodec.VoiceActivityDetector vad = new PulseOpusCodec.VoiceActivityDetector();
				byte[] prevPayload = new byte[0];

				while (transmitting.get()) {
					int read = 0;
					while (read < frameSamples && transmitting.get()) {
						int r = recorder.read(pcm, read, frameSamples - read);
						if (r <= 0) break;
						read += r;
					}
					if (!transmitting.get() || read <= 0) break;

					if (muted.get()) {
						lastInputLevelDb.set(-96);
						continue;
					}
					double db = PulseOpusCodec.VoiceActivityDetector.computeRmsDbfs(pcm, read);
					lastInputLevelDb.set((int) Math.round(db));

					boolean speech = !dtxFecEnabled || vad.isSpeechActive(pcm, read);
					int seq = seqCounter.getAndIncrement();
					int ts = (int) (System.currentTimeMillis() & 0x7FFFFFFF);
					if (!speech) {
						if (vad.shouldSendDtxKeepalive()) {
							int flags = (activeCodec.isUsingNativeOpus() ? PulseOpusCodec.FLAG_OPUS : 0)
									| PulseOpusCodec.FLAG_DTX_SILENCE;
							PulseOpusCodec.VoicePacket dtxPkt = new PulseOpusCodec.VoicePacket(
									flags, seq, ts, new byte[0], new byte[0]);
							consumer.onEncodedPacket(dtxPkt.encode(),
									activeCodec.getCodecId(), activeCodec.getBitrateKbps(), sr);
						}
						continue;
					}

					PulseOpusCodec.EncodedFrame encodedFrame = activeCodec.encodeFrameWithMeta(pcm, read);
					if (encodedFrame == null || encodedFrame.data.length == 0) {
						continue;
					}
					byte[] encoded = encodedFrame.data;
					int flags = encodedFrame.isOpus ? PulseOpusCodec.FLAG_OPUS : 0;
					byte[] fec = (dtxFecEnabled && prevPayload.length <= 200) ? prevPayload : new byte[0];
					PulseOpusCodec.VoicePacket pkt = new PulseOpusCodec.VoicePacket(
							flags, seq, ts, encoded, fec);
					prevPayload = encoded;
					consumer.onEncodedPacket(pkt.encode(),
							encodedFrame.isOpus ? PulseOpusCodec.CODEC_OPUS : PulseOpusCodec.CODEC_ADPCM_FALLBACK,
							activeCodec.getBitrateKbps(), sr);
				}
			} catch (Exception e) {
				Log.w(TAG, "Audio capture error: " + e.getMessage());
			} finally {
				if (aec != null) aec.release();
				if (ns != null) ns.release();
				if (recorder != null) {
					try {
						recorder.stop();
					} catch (Exception ignored) {
					}
					recorder.release();
				}
			}
		}, "PulseVoiceTx");
		recordThread.start();
	}

	public void stopTransmitting() {
		transmitting.set(false);
		Thread t = recordThread;
		recordThread = null;
		if (t != null) {
			t.interrupt();
		}
		lastInputLevelDb.set(-96);
	}

	public synchronized void feedIncomingPacket(byte[] framedPacket, int sampleRateHint) {
		try {
			PulseOpusCodec.VoicePacket pkt = PulseOpusCodec.VoicePacket.decode(framedPacket);
			if (pkt.isDtxSilence() || pkt.payload.length == 0) {
				return;
			}
			if (codec == null) {
				configure(activeBitrateKbps, dtxFecEnabled, speakerphone.get());
			}
			short[] pcm = codec.decodeFrame(pkt.payload, pkt.isOpus());
			if (pcm.length == 0) {
				return;
			}
			int fallbackRate = sampleRateHint > 0 ? sampleRateHint : codec.getSampleRate();
			int targetPlaybackRate = codec.getPlaybackSampleRate(pkt.isOpus(), fallbackRate);
			if (audioTrack == null || audioTrack.getSampleRate() != targetPlaybackRate) {
				Log.i(TAG, "Configuring AudioTrack playback rate -> " + targetPlaybackRate
						+ " Hz (isOpus=" + pkt.isOpus() + ", hint=" + sampleRateHint + ")");
				resetAudioTrack(targetPlaybackRate);
			}
			AudioTrack track = audioTrack;
			if (track != null) {
				if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
					track.play();
				}
				track.write(pcm, 0, pcm.length);
			}
		} catch (Exception ignored) {
		}
	}

	public synchronized void release() {
		stopTransmitting();
		if (audioTrack != null) {
			try {
				audioTrack.stop();
			} catch (Exception ignored) {
			}
			audioTrack.release();
			audioTrack = null;
		}
		if (codec != null) {
			codec.release();
			codec = null;
		}
		try {
			AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
			if (am != null) {
				am.setMode(AudioManager.MODE_NORMAL);
			}
		} catch (Exception ignored) {
		}
	}
}
