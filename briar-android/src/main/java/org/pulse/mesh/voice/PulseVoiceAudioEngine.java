package org.pulse.mesh.voice;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.util.Log;

import org.briarproject.briar.android.BriarService;
import org.pulse.mesh.diagnostics.PulseDiagnosticsStore;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import javax.annotation.Nullable;

/**
 * Low-latency full-duplex Opus VoIP & Walkie-Talkie audio engine:
 * - Simultaneous {@link AudioRecord} (VOICE_COMMUNICATION + AEC/NS/AGC) and {@link AudioTrack}
 * - Per-speaker {@link PulseJitterBuffer} + independent {@link PulseOpusCodec} decoders
 * - Real-time {@link PulsePcmMixer} with soft-knee anti-clipping limiter for group calls
 * - API 31+ {@code AudioManager.setCommunicationDevice()} + legacy speakerphone fallback
 */
@SuppressLint("MissingPermission")
public class PulseVoiceAudioEngine {

	private static final String TAG = "PulseVoiceAudio";
	private static final int VAD_WARMUP_FRAMES = 15; // 15 * 20 ms = 300 ms AGC ramp-up

	public interface PacketConsumer {
		void onEncodedPacket(byte[] framedPacket, int codecId, int bitrateKbps, int sampleRate);
	}

	private static final class SpeakerChannel {
		final PulseJitterBuffer jitterBuffer;
		final PulseOpusCodec decoder;
		final boolean walkieBurst;
		volatile long lastActiveMs = 0L;

		SpeakerChannel(int bitrateKbps, boolean walkieBurst, boolean tryNativeOpus) {
			this.walkieBurst = walkieBurst;
			this.jitterBuffer = walkieBurst
					? new PulseJitterBuffer(256, 10_000L)
					: new PulseJitterBuffer();
			this.decoder = PulseOpusCodec.createDecoderOnly(bitrateKbps, tryNativeOpus);
		}

		void release() {
			jitterBuffer.clear();
			decoder.release();
		}
	}

	private final Context context;
	private final boolean tryNativeOpus;
	private final AtomicBoolean transmitting = new AtomicBoolean(false);
	private final AtomicBoolean livePlayoutRunning = new AtomicBoolean(false);
	private final AtomicBoolean playoutThreadRunning = new AtomicBoolean(false);
	private final AtomicBoolean muted = new AtomicBoolean(false);
	private final AtomicBoolean speakerphone = new AtomicBoolean(true);
	private final AtomicBoolean focusInterrupted = new AtomicBoolean(false);
	private final AtomicBoolean focusDucked = new AtomicBoolean(false);
	private final AtomicInteger seqCounter = new AtomicInteger(0);
	private final AtomicInteger lastInputLevelDb = new AtomicInteger(-96);

	private final Map<String, SpeakerChannel> speakerChannels = new ConcurrentHashMap<>();
	private final Object trackLock = new Object();
	private final ReentrantReadWriteLock codecLock = new ReentrantReadWriteLock();
	private final AtomicReference<PulseOpusCodec> codecRef = new AtomicReference<>();

	@Nullable
	private volatile AudioTrack audioTrack;
	@Nullable
	private volatile Thread recordThread;
	@Nullable
	private volatile Thread playoutThread;
	@Nullable
	private volatile AudioFocusRequest audioFocusRequest;
	private volatile int activeBitrateKbps = 12;
	private volatile boolean dtxFecEnabled = true;
	private volatile long lastWalkiePacketMs = 0L;

	private final AudioManager.OnAudioFocusChangeListener audioFocusChangeListener =
			this::onAudioFocusChanged;

	public PulseVoiceAudioEngine(Context context) {
		this(context, true);
	}

	PulseVoiceAudioEngine(Context context, boolean tryNativeOpus) {
		this.context = context.getApplicationContext();
		this.tryNativeOpus = tryNativeOpus;
	}

	public void configure(int bitrateKbps, boolean dtxFec, boolean speakerDefault) {
		this.activeBitrateKbps = bitrateKbps;
		this.dtxFecEnabled = dtxFec;
		setSpeakerphone(speakerDefault);
		codecLock.writeLock().lock();
		try {
			PulseOpusCodec current = codecRef.get();
			if (current == null) {
				PulseOpusCodec created = new PulseOpusCodec(bitrateKbps, tryNativeOpus);
				codecRef.set(created);
				int playRate = created.getPlaybackSampleRate(
						created.isUsingNativeOpus(), created.getSampleRate());
				synchronized (trackLock) {
					resetAudioTrackLocked(playRate);
				}
			} else if (transmitting.get() || livePlayoutRunning.get() || playoutThreadRunning.get()) {
				// Never release or swap sampleRate while PulseVoiceTx / AudioRecord is actively running
				current.updateBitrateLive(bitrateKbps);
			} else if (current.getBitrateKbps() != PulseOpusCodec.clampBitrateKbps(bitrateKbps)) {
				PulseOpusCodec created = new PulseOpusCodec(bitrateKbps, tryNativeOpus);
				codecRef.set(created);
				current.release();
				int playRate = created.getPlaybackSampleRate(
						created.isUsingNativeOpus(), created.getSampleRate());
				synchronized (trackLock) {
					resetAudioTrackLocked(playRate);
				}
			}
		} finally {
			codecLock.writeLock().unlock();
		}
	}

	public void updateBitrateAdaptive(int bitrateKbps) {
		this.activeBitrateKbps = bitrateKbps;
		codecLock.readLock().lock();
		try {
			PulseOpusCodec current = codecRef.get();
			if (current != null) {
				current.updateBitrateLive(bitrateKbps);
			}
		} finally {
			codecLock.readLock().unlock();
		}
	}

	@Nullable
	PulseOpusCodec.EncodedFrame encodeForTest(short[] pcm, int sampleCount) {
		codecLock.readLock().lock();
		try {
			PulseOpusCodec current = codecRef.get();
			if (current == null) return null;
			return current.encodeFrameWithMeta(pcm, sampleCount);
		} finally {
			codecLock.readLock().unlock();
		}
	}

	private void resetAudioTrackLocked(int sampleRate) {
		if (audioTrack != null) {
			try {
				audioTrack.stop();
			} catch (Exception ignored) {
			}
			try {
				audioTrack.release();
			} catch (Exception ignored) {
			}
			audioTrack = null;
		}
		try {
			int minBuf = AudioTrack.getMinBufferSize(
					sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
			if (minBuf <= 0) minBuf = sampleRate / 5;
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
		} catch (Throwable t) {
			safeLogW("AudioTrack init failed: " + t.getMessage());
			audioTrack = null;
		}
	}

	public void setMuted(boolean isMuted) {
		this.muted.set(isMuted);
	}

	public boolean isMuted() {
		return muted.get();
	}

	public void setSpeakerphone(boolean on) {
		this.speakerphone.set(on);
		applyAudioRouting(on);
	}

	public static int selectPreferredCommunicationDeviceType(
			List<Integer> availableTypes, boolean speakerOn) {
		if (availableTypes != null) {
			// Prioritize external Bluetooth / USB / wired headsets over built-in speaker or earpiece
			int[] priorityOrder = new int[]{
					AudioDeviceInfo.TYPE_BLE_HEADSET,
					AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
					AudioDeviceInfo.TYPE_USB_HEADSET,
					AudioDeviceInfo.TYPE_WIRED_HEADSET,
					AudioDeviceInfo.TYPE_WIRED_HEADPHONES
			};
			for (int preferred : priorityOrder) {
				if (availableTypes.contains(preferred)) {
					return preferred;
				}
			}
		}
		return speakerOn
				? AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
				: AudioDeviceInfo.TYPE_BUILTIN_EARPIECE;
	}

	private void applyAudioRouting(boolean speakerOn) {
		try {
			AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
			if (am == null) return;
			am.setMode(AudioManager.MODE_IN_COMMUNICATION);
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
				List<AudioDeviceInfo> devices = am.getAvailableCommunicationDevices();
				List<Integer> types = new ArrayList<>(devices.size());
				for (AudioDeviceInfo dev : devices) {
					types.add(dev.getType());
				}
				int targetType = selectPreferredCommunicationDeviceType(types, speakerOn);
				for (AudioDeviceInfo dev : devices) {
					if (dev.getType() == targetType) {
						am.setCommunicationDevice(dev);
						return;
					}
				}
			} else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
				AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
				List<Integer> types = new ArrayList<>(outputs.length);
				for (AudioDeviceInfo dev : outputs) {
					types.add(dev.getType());
				}
				int targetType = selectPreferredCommunicationDeviceType(types, speakerOn);
				if (targetType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
						|| targetType == AudioDeviceInfo.TYPE_BLE_HEADSET) {
					try { am.startBluetoothSco(); } catch (Throwable ignored) {}
					am.setBluetoothScoOn(true);
					am.setSpeakerphoneOn(false);
					return;
				}
				if (targetType == AudioDeviceInfo.TYPE_USB_HEADSET
						|| targetType == AudioDeviceInfo.TYPE_WIRED_HEADSET
						|| targetType == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) {
					try { am.stopBluetoothSco(); } catch (Throwable ignored) {}
					am.setBluetoothScoOn(false);
					am.setSpeakerphoneOn(false);
					return;
				}
			}
			am.setBluetoothScoOn(false);
			am.setSpeakerphoneOn(speakerOn);
		} catch (Throwable ignored) {
		}
	}

	void onAudioFocusChanged(int focusChange) {
		if (focusChange == AudioManager.AUDIOFOCUS_LOSS
				|| focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
			focusInterrupted.set(true);
			focusDucked.set(false);
		} else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
			focusInterrupted.set(false);
			focusDucked.set(true);
		} else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
			focusInterrupted.set(false);
			focusDucked.set(false);
		}
	}

	public boolean isAudioFocusInterrupted() {
		return focusInterrupted.get();
	}

	public boolean isAudioFocusDucked() {
		return focusDucked.get();
	}

	private void requestAudioFocus() {
		try {
			AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
			if (am == null) return;
			am.setMode(AudioManager.MODE_IN_COMMUNICATION);
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
				AudioFocusRequest req = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
						.setAudioAttributes(new AudioAttributes.Builder()
								.setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
								.setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
								.build())
						.setOnAudioFocusChangeListener(audioFocusChangeListener)
						.build();
				audioFocusRequest = req;
				int res = am.requestAudioFocus(req);
				if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
					focusInterrupted.set(false);
					focusDucked.set(false);
				}
			} else {
				int res = am.requestAudioFocus(audioFocusChangeListener,
						AudioManager.STREAM_VOICE_CALL,
						AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
				if (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
					focusInterrupted.set(false);
					focusDucked.set(false);
				}
			}
		} catch (Throwable ignored) {
		}
	}

	private void abandonAudioFocus() {
		focusInterrupted.set(false);
		focusDucked.set(false);
		try {
			AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
			if (am == null) return;
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
				am.clearCommunicationDevice();
			} else {
				try { am.stopBluetoothSco(); } catch (Throwable ignored) {}
				am.setBluetoothScoOn(false);
			}
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && audioFocusRequest != null) {
				am.abandonAudioFocusRequest(audioFocusRequest);
				audioFocusRequest = null;
			} else {
				am.abandonAudioFocus(audioFocusChangeListener);
			}
			am.setMode(AudioManager.MODE_NORMAL);
		} catch (Throwable ignored) {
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

	public boolean isLivePlayoutRunning() {
		return livePlayoutRunning.get();
	}

	public String getDiagnosticSummary() {
		PulseOpusCodec c = codecRef.get();
		String codecDesc = c == null ? "idle"
				: (c.isUsingNativeOpus() ? "NativeOpus@" + c.getBitrateKbps() + "kbps"
				: "ADPCM-Fallback@" + c.getBitrateKbps() + "kbps");
		return codecDesc + ", tx=" + transmitting.get()
				+ ", rxMix=" + playoutThreadRunning.get()
				+ ", speakers=" + speakerChannels.size();
	}

	public Set<String> getActiveSpeakerIds(long activeWindowMs) {
		long cutoff = System.currentTimeMillis() - activeWindowMs;
		Set<String> active = new HashSet<>();
		for (Map.Entry<String, SpeakerChannel> e : speakerChannels.entrySet()) {
			if (e.getValue().lastActiveMs >= cutoff) {
				active.add(e.getKey());
			}
		}
		return active;
	}

	public void startTransmitting(PacketConsumer consumer) {
		if (!transmitting.compareAndSet(false, true)) return;
		if (codecRef.get() == null) {
			configure(activeBitrateKbps, dtxFecEnabled, speakerphone.get());
		}
		requestAudioFocus();
		applyAudioRouting(speakerphone.get());
		BriarService.updateMicrophoneForegroundType(true);

		PulseOpusCodec initialCodec = codecRef.get();
		if (initialCodec == null) {
			transmitting.set(false);
			return;
		}
		final int sr = initialCodec.getSampleRate();
		final int frameSamples = initialCodec.getFrameSamples();

		recordThread = new Thread(() -> {
			AudioRecord recorder = null;
			AcousticEchoCanceler aec = null;
			NoiseSuppressor ns = null;
			AutomaticGainControl agc = null;
			try {
				int minBuf = AudioRecord.getMinBufferSize(
						sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
				if (minBuf <= 0) minBuf = frameSamples * 4;
				recorder = new AudioRecord(
						MediaRecorder.AudioSource.VOICE_COMMUNICATION,
						sr,
						AudioFormat.CHANNEL_IN_MONO,
						AudioFormat.ENCODING_PCM_16BIT,
						Math.max(minBuf, frameSamples * 4));
				if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
					safeLogW("AudioRecord failed to initialize");
					PulseDiagnosticsStore.recordEvent(context, "AUDIO", "AudioRecord init failed");
					return;
				}
				int sessionId = recorder.getAudioSessionId();
				try {
					if (AcousticEchoCanceler.isAvailable()) {
						aec = AcousticEchoCanceler.create(sessionId);
						if (aec != null) aec.setEnabled(true);
					}
				} catch (Throwable ignored) {
				}
				try {
					if (NoiseSuppressor.isAvailable()) {
						ns = NoiseSuppressor.create(sessionId);
						if (ns != null) ns.setEnabled(true);
					}
				} catch (Throwable ignored) {
				}
				try {
					if (AutomaticGainControl.isAvailable()) {
						agc = AutomaticGainControl.create(sessionId);
						if (agc != null) agc.setEnabled(true);
					}
				} catch (Throwable ignored) {
				}

				recorder.startRecording();
				short[] pcm = new short[frameSamples];
				PulseOpusCodec.VoiceActivityDetector vad = new PulseOpusCodec.VoiceActivityDetector();
				byte[] prevPayload = new byte[0];
				int warmupFramesRemaining = VAD_WARMUP_FRAMES;

				while (transmitting.get()) {
					int read = 0;
					while (read < frameSamples && transmitting.get()) {
						int r = recorder.read(pcm, read, frameSamples - read);
						if (r <= 0) break;
						read += r;
					}
					if (!transmitting.get() || read <= 0) break;

					if (muted.get() || focusInterrupted.get()) {
						lastInputLevelDb.set(-96);
						continue;
					}
					double db = PulseOpusCodec.VoiceActivityDetector.computeRmsDbfs(pcm, read);
					lastInputLevelDb.set((int) Math.round(db));

					boolean speech;
					if (warmupFramesRemaining > 0) {
						warmupFramesRemaining--;
						speech = true;
						if (dtxFecEnabled) {
							vad.isSpeechActive(pcm, read);
						}
					} else {
						speech = !dtxFecEnabled || vad.isSpeechActive(pcm, read);
					}
					int seq = seqCounter.getAndIncrement();
					int ts = (int) (System.currentTimeMillis() & 0x7FFFFFFF);
					if (!speech) {
						if (vad.shouldSendDtxKeepalive()) {
							final boolean nativeOpus;
							final int codecId;
							final int br;
							codecLock.readLock().lock();
							try {
								PulseOpusCodec c = codecRef.get();
								if (c == null) continue;
								nativeOpus = c.isUsingNativeOpus();
								codecId = c.getCodecId();
								br = c.getBitrateKbps();
							} finally {
								codecLock.readLock().unlock();
							}
							int flags = (nativeOpus ? PulseOpusCodec.FLAG_OPUS : 0)
									| PulseOpusCodec.FLAG_DTX_SILENCE;
							PulseOpusCodec.VoicePacket dtxPkt = new PulseOpusCodec.VoicePacket(
									flags, seq, ts, new byte[0], new byte[0]);
							consumer.onEncodedPacket(dtxPkt.encode(), codecId, br, sr);
						}
						continue;
					}

					final PulseOpusCodec.EncodedFrame encodedFrame;
					final int br;
					codecLock.readLock().lock();
					try {
						PulseOpusCodec c = codecRef.get();
						if (c == null) continue;
						encodedFrame = c.encodeFrameWithMeta(pcm, read);
						br = c.getBitrateKbps();
					} finally {
						codecLock.readLock().unlock();
					}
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
							br, sr);
				}
			} catch (Throwable e) {
				safeLogW("Audio capture error: " + e.getMessage());
				PulseDiagnosticsStore.recordEvent(context, "AUDIO", "TX error: " + e.getMessage());
			} finally {
				if (aec != null) try { aec.release(); } catch (Throwable ignored) {}
				if (ns != null) try { ns.release(); } catch (Throwable ignored) {}
				if (agc != null) try { agc.release(); } catch (Throwable ignored) {}
				if (recorder != null) {
					try { recorder.stop(); } catch (Throwable ignored) {}
					try { recorder.release(); } catch (Throwable ignored) {}
				}
				BriarService.updateMicrophoneForegroundType(false);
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
		if (!livePlayoutRunning.get() && !playoutThreadRunning.get()) {
			abandonAudioFocus();
		}
	}

	/**
	 * Starts the full-duplex 20ms mixing playout loop for 1:1 and Group Live Calls.
	 */
	public void startLivePlayout() {
		if (!livePlayoutRunning.compareAndSet(false, true)) return;
		if (codecRef.get() == null) {
			configure(activeBitrateKbps, dtxFecEnabled, speakerphone.get());
		}
		requestAudioFocus();
		applyAudioRouting(speakerphone.get());
		ensurePlayoutThreadStarted();
	}

	private void ensurePlayoutThreadStarted() {
		if (!playoutThreadRunning.compareAndSet(false, true)) return;
		playoutThread = new Thread(() -> {
			List<short[]> framesToMix = new ArrayList<>(8);
			try {
				while (livePlayoutRunning.get() || hasPendingWalkieAudio()) {
					long tickStart = System.currentTimeMillis();
					try {
						framesToMix.clear();
						PulseOpusCodec c = codecRef.get();
						int targetSampleRate = c != null
								? c.getPlaybackSampleRate(c.isUsingNativeOpus(), c.getSampleRate())
								: PulseOpusCodec.OPUS_NATIVE_OUTPUT_SAMPLE_RATE;
						int targetSamples = PulseOpusCodec.frameSamplesForSampleRate(targetSampleRate);

						for (SpeakerChannel ch : speakerChannels.values()) {
							PulseJitterBuffer.BufferedFrame bf = ch.jitterBuffer.pollNext(tickStart);
							if (bf == null) continue;
							short[] pcm = ch.decoder.decodeFrame(bf.payload, bf.isOpus);
							if (pcm.length == 0) continue;
							ch.lastActiveMs = tickStart;
							int decodedRate = bf.isOpus
									? ch.decoder.getDecoderOutputSampleRate()
									: (bf.sampleRateHint > 0 ? bf.sampleRateHint : ch.decoder.getSampleRate());
							if (decodedRate != targetSampleRate) {
								pcm = PulsePcmMixer.resampleLinear(pcm, decodedRate, targetSampleRate);
							}
							framesToMix.add(pcm);
						}

						if (!framesToMix.isEmpty() && !focusInterrupted.get()) {
							short[] mixed = PulsePcmMixer.mixFrames(framesToMix, targetSamples);
							if (focusDucked.get()) {
								for (int i = 0; i < mixed.length; i++) {
									mixed[i] = (short) (mixed[i] / 4);
								}
							}
							writePcmToAudioTrack(mixed, targetSampleRate);
						}
					} catch (Throwable ignored) {
					}
					long elapsed = System.currentTimeMillis() - tickStart;
					long sleepMs = Math.max(4L, PulseJitterBuffer.FRAME_MS - elapsed);
					try {
						Thread.sleep(sleepMs);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						break;
					}
				}
			} finally {
				playoutThreadRunning.set(false);
				if (!transmitting.get() && !livePlayoutRunning.get()) {
					abandonAudioFocus();
				}
			}
		}, "PulseLiveMixRx");
		playoutThread.setDaemon(true);
		playoutThread.start();
	}

	private boolean hasPendingWalkieAudio() {
		if (!playoutThreadRunning.get()) return false;
		for (SpeakerChannel ch : speakerChannels.values()) {
			if (ch.walkieBurst && ch.jitterBuffer.size() > 0) {
				return true;
			}
		}
		return (System.currentTimeMillis() - lastWalkiePacketMs) < 2_500L;
	}

	public void stopLivePlayout() {
		livePlayoutRunning.set(false);
		playoutThreadRunning.set(false);
		Thread t = playoutThread;
		playoutThread = null;
		if (t != null) {
			t.interrupt();
		}
		for (SpeakerChannel ch : speakerChannels.values()) {
			ch.release();
		}
		speakerChannels.clear();
		if (!transmitting.get()) {
			abandonAudioFocus();
		}
	}

	public void feedLivePacket(String senderAuthorHex, byte[] framedPacket, int sampleRateHint) {
		try {
			PulseOpusCodec.VoicePacket pkt = PulseOpusCodec.VoicePacket.decode(framedPacket);
			String key = (senderAuthorHex == null || senderAuthorHex.isEmpty()) ? "peer" : senderAuthorHex;
			SpeakerChannel ch = speakerChannels.computeIfAbsent(key,
					k -> new SpeakerChannel(activeBitrateKbps, false, tryNativeOpus));
			long now = System.currentTimeMillis();
			ch.jitterBuffer.push(pkt, sampleRateHint, now);
			if (!pkt.isDtxSilence() && pkt.payload.length > 0) {
				ch.lastActiveMs = now;
			}
		} catch (Exception ignored) {
		}
	}

	public void feedIncomingPacket(byte[] framedPacket, int sampleRateHint) {
		feedIncomingPacket("wt", framedPacket, sampleRateHint);
	}

	public void feedIncomingPacket(String senderAuthorHex, byte[] framedPacket, int sampleRateHint) {
		try {
			PulseOpusCodec.VoicePacket pkt = PulseOpusCodec.VoicePacket.decode(framedPacket);
			if (pkt.isDtxSilence() || pkt.payload.length == 0) {
				return;
			}
			String key = "wt:" + ((senderAuthorHex == null || senderAuthorHex.isEmpty())
					? "peer" : senderAuthorHex);
			SpeakerChannel ch = speakerChannels.computeIfAbsent(key,
					k -> new SpeakerChannel(activeBitrateKbps, true, tryNativeOpus));
			long now = System.currentTimeMillis();
			lastWalkiePacketMs = now;
			ch.jitterBuffer.push(pkt, sampleRateHint, now);
			ch.lastActiveMs = now;
			if (!playoutThreadRunning.get()) {
				requestAudioFocus();
				applyAudioRouting(speakerphone.get());
				ensurePlayoutThreadStarted();
			}
		} catch (Throwable ignored) {
		}
	}

	int getSpeakerChannelQueueSize(String key) {
		SpeakerChannel ch = speakerChannels.get(key);
		return ch == null ? 0 : ch.jitterBuffer.size();
	}

	private void writePcmToAudioTrack(short[] pcm, int targetPlaybackRate) {
		synchronized (trackLock) {
			if (audioTrack == null || audioTrack.getSampleRate() != targetPlaybackRate) {
				try {
					Log.i(TAG, "Configuring AudioTrack playback rate -> " + targetPlaybackRate + " Hz");
				} catch (Throwable ignored) {
				}
				resetAudioTrackLocked(targetPlaybackRate);
			}
			AudioTrack track = audioTrack;
			if (track != null && track.getState() == AudioTrack.STATE_INITIALIZED) {
				if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
					track.play();
				}
				track.write(pcm, 0, pcm.length);
			}
		}
	}

	private static void safeLogW(String msg) {
		try {
			Log.w(TAG, msg);
		} catch (Throwable ignored) {
		}
	}

	public void release() {
		stopTransmitting();
		stopLivePlayout();
		synchronized (trackLock) {
			if (audioTrack != null) {
				try { audioTrack.stop(); } catch (Throwable ignored) {}
				try { audioTrack.release(); } catch (Throwable ignored) {}
				audioTrack = null;
			}
		}
		codecLock.writeLock().lock();
		try {
			PulseOpusCodec current = codecRef.getAndSet(null);
			if (current != null) {
				current.release();
			}
		} finally {
			codecLock.writeLock().unlock();
		}
		abandonAudioFocus();
	}
}
