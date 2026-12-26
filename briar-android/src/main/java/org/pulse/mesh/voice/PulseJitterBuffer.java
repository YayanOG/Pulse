package org.pulse.mesh.voice;

import java.util.TreeMap;

import javax.annotation.Nullable;

/**
 * Per-speaker adaptive jitter buffer for real-time Opus voice packets.
 * Handles sequence number wraparound (0..65535), EWMA arrival jitter estimation
 * (adaptive target depth 2..6 frames = 40..120 ms), 1-packet FEC recovery, and
 * stale-frame eviction (>900 ms) to survive BLE L2CAP bursts and Bramble live fallback
 * bursts while keeping low-jitter links at 40 ms playout latency.
 */
public class PulseJitterBuffer {

	public static final int FRAME_MS = 20;
	public static final int MIN_DEPTH_FRAMES = 2;
	public static final int MAX_DEPTH_FRAMES = 6;
	public static final int DEFAULT_MAX_QUEUE_FRAMES = 64;
	public static final long STALE_DROP_MS = 900L;

	public static final class BufferedFrame {
		public final int seq;
		public final int sampleRateHint;
		public final byte[] payload;
		public final boolean isOpus;
		public final byte[] fecPayload;
		public final long arrivalMs;

		public BufferedFrame(int seq, int sampleRateHint, byte[] payload, boolean isOpus,
				byte[] fecPayload, long arrivalMs) {
			this.seq = seq & 0xFFFF;
			this.sampleRateHint = sampleRateHint;
			this.payload = payload;
			this.isOpus = isOpus;
			this.fecPayload = fecPayload;
			this.arrivalMs = arrivalMs;
		}
	}

	private final TreeMap<Integer, BufferedFrame> queue = new TreeMap<>();
	private final int maxQueueFrames;
	private final long staleDropMs;
	private int expectedSeq = -1;
	private long lastArrivalMs = 0L;
	private double ewmaJitterMs = 15.0;
	private boolean primed = false;

	public PulseJitterBuffer() {
		this(DEFAULT_MAX_QUEUE_FRAMES, STALE_DROP_MS);
	}

	public PulseJitterBuffer(int maxQueueFrames, long staleDropMs) {
		this.maxQueueFrames = Math.max(4, maxQueueFrames);
		this.staleDropMs = Math.max(FRAME_MS * 2L, staleDropMs);
	}

	public synchronized void push(PulseOpusCodec.VoicePacket packet, int sampleRateHint, long nowMs) {
		if (packet == null) return;
		if (packet.isDtxSilence() || packet.payload.length == 0) {
			if (expectedSeq == -1) {
				expectedSeq = (packet.seq + 1) & 0xFFFF;
			}
			return;
		}
		long prevArrivalMs = lastArrivalMs;
		boolean pausedLong = prevArrivalMs > 0L && (nowMs - prevArrivalMs) > 1_200L;
		if (prevArrivalMs > 0L && !pausedLong) {
			long delta = nowMs - prevArrivalMs;
			double deviation = Math.abs(delta - FRAME_MS);
			ewmaJitterMs = ewmaJitterMs * 0.85 + deviation * 0.15;
		}
		lastArrivalMs = nowMs;

		int seq = packet.seq & 0xFFFF;
		if (expectedSeq == -1 || (queue.isEmpty() && pausedLong)) {
			expectedSeq = seq;
			primed = false;
		} else if (!primed && seqCompare(seq, expectedSeq) < 0
				&& Math.abs(seqDiff(seq, expectedSeq)) < 50) {
			expectedSeq = seq;
		} else if (seqCompare(seq, expectedSeq) < 0 && queue.isEmpty()) {
			// Remote restarted sequence counter
			if (Math.abs(seqDiff(seq, expectedSeq)) > 50) {
				expectedSeq = seq;
				primed = false;
			} else {
				return;
			}
		}

		queue.put(seq, new BufferedFrame(seq, sampleRateHint, packet.payload,
				packet.isOpus(), packet.fecPayload, nowMs));

		// Bound queue size and drop frames older than staleDropMs
		while (queue.size() > maxQueueFrames) {
			Integer oldestKey = findOldestSeqKey();
			if (oldestKey == null) break;
			queue.remove(oldestKey);
		}
		queue.entrySet().removeIf(e -> nowMs - e.getValue().arrivalMs > staleDropMs);
	}

	@Nullable
	public synchronized BufferedFrame pollNext(long nowMs) {
		if (queue.isEmpty()) {
			primed = false;
			return null;
		}
		int targetDepth = getTargetDepthFrames();
		if (!primed && queue.size() < targetDepth) {
			Integer oldest = findOldestSeqKey();
			if (oldest != null && nowMs - queue.get(oldest).arrivalMs < targetDepth * FRAME_MS) {
				return null;
			}
		}
		primed = true;

		BufferedFrame exact = queue.remove(expectedSeq);
		if (exact != null) {
			expectedSeq = (expectedSeq + 1) & 0xFFFF;
			return exact;
		}

		// Try 1-packet FEC recovery from expectedSeq + 1
		int nextSeq = (expectedSeq + 1) & 0xFFFF;
		BufferedFrame nextFrame = queue.get(nextSeq);
		if (nextFrame != null && nextFrame.fecPayload != null && nextFrame.fecPayload.length > 0) {
			expectedSeq = nextSeq;
			return new BufferedFrame(
					(nextSeq - 1) & 0xFFFF,
					nextFrame.sampleRateHint,
					nextFrame.fecPayload,
					nextFrame.isOpus,
					new byte[0],
					nextFrame.arrivalMs
			);
		}

		// Advance to earliest available frame
		Integer earliest = findOldestSeqKey();
		if (earliest == null) return null;
		BufferedFrame f = queue.remove(earliest);
		expectedSeq = (earliest + 1) & 0xFFFF;
		return f;
	}

	public synchronized int getTargetDepthFrames() {
		int extra = (int) Math.ceil(ewmaJitterMs / FRAME_MS);
		return Math.max(MIN_DEPTH_FRAMES, Math.min(MAX_DEPTH_FRAMES, 1 + extra));
	}

	public synchronized double getEwmaJitterMs() {
		return ewmaJitterMs;
	}

	public synchronized int size() {
		return queue.size();
	}

	public synchronized void clear() {
		queue.clear();
		expectedSeq = -1;
		lastArrivalMs = 0L;
		primed = false;
	}

	@Nullable
	private Integer findOldestSeqKey() {
		Integer best = null;
		for (Integer k : queue.keySet()) {
			if (best == null || seqCompare(k, best) < 0) {
				best = k;
			}
		}
		return best;
	}

	public static int seqDiff(int a, int b) {
		int d = (a - b) & 0xFFFF;
		return (d & 0x8000) != 0 ? d - 0x10000 : d;
	}

	public static int seqCompare(int a, int b) {
		return Integer.compare(seqDiff(a, b), 0);
	}
}
