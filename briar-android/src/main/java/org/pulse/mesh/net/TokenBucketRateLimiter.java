package org.pulse.mesh.net;

/**
 * Thread-safe token bucket bandwidth limiter for shared Community Gateway & mobile hotspot uplinks.
 */
public class TokenBucketRateLimiter {

	private volatile long bytesPerSecond;
	private double tokens;
	private long lastRefillNs;

	public TokenBucketRateLimiter(int maxMbps) {
		setMaxMbps(maxMbps);
		this.lastRefillNs = System.nanoTime();
	}

	public synchronized void setMaxMbps(int maxMbps) {
		if (maxMbps <= 0) {
			this.bytesPerSecond = 0L; // unlimited
		} else {
			this.bytesPerSecond = (maxMbps * 1_000_000L) / 8L;
			this.tokens = Math.min(this.tokens, this.bytesPerSecond);
		}
	}

	public int getMaxMbps() {
		long bps = bytesPerSecond;
		return bps <= 0 ? 0 : (int) ((bps * 8L) / 1_000_000L);
	}

	public void acquire(int byteCount) {
		if (byteCount <= 0) return;
		long rate = bytesPerSecond;
		if (rate <= 0) return;

		while (true) {
			long sleepMs = 0L;
			synchronized (this) {
				rate = bytesPerSecond;
				if (rate <= 0) return;
				long now = System.nanoTime();
				double elapsedSec = (now - lastRefillNs) / 1_000_000_000.0;
				if (elapsedSec > 0) {
					tokens = Math.min(rate, tokens + elapsedSec * rate);
					lastRefillNs = now;
				}
				if (tokens >= byteCount) {
					tokens -= byteCount;
					return;
				}
				double deficit = byteCount - tokens;
				sleepMs = Math.max(2L, (long) ((deficit / rate) * 1000.0));
			}
			try {
				Thread.sleep(Math.min(sleepMs, 100L));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return;
			}
		}
	}
}
