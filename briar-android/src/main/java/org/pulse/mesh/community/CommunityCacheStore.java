package org.pulse.mesh.community;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import javax.annotation.Nullable;

/**
 * Bounded LRU disk cache ("Almacén Local") for public mesh resources and
 * video/web segments on Community Server base stations (configurable 1 GB - 10 GB).
 */
public class CommunityCacheStore {

	private static final long GB_BYTES = 1024L * 1024L * 1024L;

	private final File cacheDir;
	private final Object lock = new Object();
	private final LinkedHashMap<String, CacheEntry> entries =
			new LinkedHashMap<String, CacheEntry>(64, 0.75f, true);

	private long maxBytes;
	private long usedBytes = 0L;
	private final AtomicLong hitCount = new AtomicLong(0);
	private final AtomicLong bytesServedLocally = new AtomicLong(0);

	private static class CacheEntry {
		final File file;
		final long length;

		CacheEntry(File file, long length) {
			this.file = file;
			this.length = length;
		}
	}

	public CommunityCacheStore(File cacheDir, int maxCacheGb) {
		this.cacheDir = cacheDir;
		if (!cacheDir.exists()) {
			cacheDir.mkdirs();
		}
		setMaxCacheGb(maxCacheGb);
		loadExistingIndex();
	}

	private void loadExistingIndex() {
		synchronized (lock) {
			File[] files = cacheDir.listFiles();
			if (files == null) return;
			for (File f : files) {
				if (f.isFile() && f.getName().endsWith(".chunk")) {
					long len = f.length();
					entries.put(f.getName(), new CacheEntry(f, len));
					usedBytes += len;
				}
			}
			evictIfNeeded();
		}
	}

	public void setMaxCacheGb(int gb) {
		int clamped = Math.max(1, Math.min(10, gb));
		synchronized (lock) {
			this.maxBytes = clamped * GB_BYTES;
			evictIfNeeded();
		}
	}

	public int getMaxCacheGb() {
		synchronized (lock) {
			return (int) Math.max(1, Math.min(10, maxBytes / GB_BYTES));
		}
	}

	public long getMaxBytes() {
		synchronized (lock) {
			return maxBytes;
		}
	}

	public long getUsedBytes() {
		synchronized (lock) {
			return usedBytes;
		}
	}

	public long getHitCount() {
		return hitCount.get();
	}

	public long getBytesServedLocally() {
		return bytesServedLocally.get();
	}

	@Nullable
	public byte[] get(String cacheKey) {
		String fileKey = hashKey(cacheKey) + ".chunk";
		File target;
		synchronized (lock) {
			CacheEntry entry = entries.get(fileKey);
			if (entry == null || !entry.file.exists()) {
				if (entry != null) {
					usedBytes -= entry.length;
					entries.remove(fileKey);
				}
				return null;
			}
			target = entry.file;
		}
		try (FileInputStream fis = new FileInputStream(target);
			 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
			byte[] buf = new byte[16384];
			int n;
			while ((n = fis.read(buf)) != -1) {
				bos.write(buf, 0, n);
			}
			byte[] data = bos.toByteArray();
			hitCount.incrementAndGet();
			bytesServedLocally.addAndGet(data.length);
			return data;
		} catch (IOException e) {
			return null;
		}
	}

	public void put(String cacheKey, byte[] data) {
		if (data == null || data.length == 0) return;
		if (data.length > 16 * 1024 * 1024) return; // cap single chunk at 16 MB
		String fileKey = hashKey(cacheKey) + ".chunk";
		File target = new File(cacheDir, fileKey);
		try (FileOutputStream fos = new FileOutputStream(target)) {
			fos.write(data);
		} catch (IOException e) {
			return;
		}
		synchronized (lock) {
			CacheEntry prev = entries.remove(fileKey);
			if (prev != null) {
				usedBytes -= prev.length;
			}
			entries.put(fileKey, new CacheEntry(target, data.length));
			usedBytes += data.length;
			evictIfNeeded();
		}
	}

	public void clear() {
		synchronized (lock) {
			for (CacheEntry entry : entries.values()) {
				if (entry.file.exists()) {
					entry.file.delete();
				}
			}
			entries.clear();
			usedBytes = 0L;
		}
	}

	private void evictIfNeeded() {
		Iterator<Map.Entry<String, CacheEntry>> it = entries.entrySet().iterator();
		while (usedBytes > maxBytes && it.hasNext()) {
			Map.Entry<String, CacheEntry> oldest = it.next();
			CacheEntry e = oldest.getValue();
			if (e.file.exists()) {
				e.file.delete();
			}
			usedBytes -= e.length;
			it.remove();
		}
	}

	private static String hashKey(String input) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
			StringBuilder sb = new StringBuilder(digest.length * 2);
			for (byte b : digest) {
				sb.append(Character.forDigit((b >> 4) & 0xF, 16));
				sb.append(Character.forDigit(b & 0xF, 16));
			}
			return sb.toString();
		} catch (NoSuchAlgorithmException e) {
			return Integer.toHexString(input.hashCode());
		}
	}
}
