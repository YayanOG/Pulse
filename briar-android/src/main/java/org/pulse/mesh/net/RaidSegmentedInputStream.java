package org.pulse.mesh.net;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Ordered sliding-window reassembly stream for RAID 0 striped Range chunks.
 * Supports out-of-order block arrival and seamless failover without breaking readers.
 */
public class RaidSegmentedInputStream extends InputStream {

	private final long totalLength;
	private final int totalChunks;
	private final Map<Integer, byte[]> completedChunks = new ConcurrentHashMap<>();
	private final Object waitLock = new Object();
	private final AtomicBoolean closed = new AtomicBoolean(false);
	private final AtomicReference<IOException> failure = new AtomicReference<>();

	private int currentChunkIndex = 0;
	private int currentChunkOffset = 0;
	private long totalBytesRead = 0L;

	public RaidSegmentedInputStream(long totalLength, int totalChunks) {
		this.totalLength = totalLength;
		this.totalChunks = totalChunks;
	}

	public void putChunk(int index, byte[] data) {
		if (closed.get()) return;
		completedChunks.put(index, data);
		synchronized (waitLock) {
			waitLock.notifyAll();
		}
	}

	public void fail(IOException error) {
		failure.compareAndSet(null, error);
		synchronized (waitLock) {
			waitLock.notifyAll();
		}
	}

	@Override
	public int read() throws IOException {
		byte[] single = new byte[1];
		int n = read(single, 0, 1);
		return n == -1 ? -1 : (single[0] & 0xFF);
	}

	@Override
	public int read(byte[] b, int off, int len) throws IOException {
		if (len == 0) return 0;
		if (closed.get()) throw new IOException("Stream closed");
		if (totalLength >= 0 && totalBytesRead >= totalLength) return -1;
		if (currentChunkIndex >= totalChunks) return -1;

		byte[] chunk = awaitChunk(currentChunkIndex);
		if (chunk == null) return -1;

		int available = chunk.length - currentChunkOffset;
		int toCopy = Math.min(len, available);
		System.arraycopy(chunk, currentChunkOffset, b, off, toCopy);
		currentChunkOffset += toCopy;
		totalBytesRead += toCopy;

		if (currentChunkOffset >= chunk.length) {
			completedChunks.remove(currentChunkIndex);
			currentChunkIndex++;
			currentChunkOffset = 0;
		}
		return toCopy;
	}

	private byte[] awaitChunk(int index) throws IOException {
		synchronized (waitLock) {
			while (!closed.get()) {
				byte[] chunk = completedChunks.get(index);
				if (chunk != null) return chunk;
				IOException err = failure.get();
				if (err != null) throw err;
				if (index >= totalChunks) return null;
				try {
					waitLock.wait(250);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IOException("Interrupted waiting for RAID chunk " + index, e);
				}
			}
		}
		return null;
	}

	@Override
	public void close() {
		if (closed.compareAndSet(false, true)) {
			completedChunks.clear();
			synchronized (waitLock) {
				waitLock.notifyAll();
			}
		}
	}
}
