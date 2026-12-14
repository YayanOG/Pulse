package org.pulse.mesh.community;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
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
	private static final int RECORD_MAGIC = 0x50434332; // "PCC2"
	public static final long DEFAULT_TTL_MS = 10 * 60 * 1000L;

	public static final class CacheRecord {
		public final int statusCode;
		public final String contentType;
		public final String contentEncoding;
		public final long expiresAtMs;
		public final byte[] body;

		public CacheRecord(int statusCode, @Nullable String contentType,
				@Nullable String contentEncoding, long expiresAtMs, byte[] body) {
			this.statusCode = statusCode;
			this.contentType = (contentType == null || contentType.isEmpty())
					? "application/octet-stream" : contentType;
			this.contentEncoding = contentEncoding == null ? "" : contentEncoding;
			this.expiresAtMs = expiresAtMs;
			this.body = body;
		}

		public boolean isExpired(long nowMs) {
			return expiresAtMs > 0L && nowMs > expiresAtMs;
		}

		public byte[] encode() throws IOException {
			ByteArrayOutputStream bos = new ByteArrayOutputStream(64 + body.length);
			DataOutputStream dos = new DataOutputStream(bos);
			dos.writeInt(RECORD_MAGIC);
			dos.writeInt(statusCode);
			dos.writeUTF(contentType);
			dos.writeUTF(contentEncoding);
			dos.writeLong(expiresAtMs);
			dos.writeInt(body.length);
			dos.write(body);
			dos.flush();
			return bos.toByteArray();
		}

		@Nullable
		public static CacheRecord decode(@Nullable byte[] raw) {
			if (raw == null || raw.length < 20) return null;
			try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(raw))) {
				int magic = dis.readInt();
				if (magic != RECORD_MAGIC) return null;
				int status = dis.readInt();
				String ct = dis.readUTF();
				String ce = dis.readUTF();
				long exp = dis.readLong();
				int bodyLen = dis.readInt();
				if (bodyLen < 0 || bodyLen > 16 * 1024 * 1024) return null;
				byte[] body = new byte[bodyLen];
				dis.readFully(body);
				return new CacheRecord(status, ct, ce, exp, body);
			} catch (IOException e) {
				return null;
			}
		}
	}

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
		CacheRecord rec = getRecord(cacheKey);
		return rec != null ? rec.body : null;
	}

	@Nullable
	public CacheRecord getRecord(String cacheKey) {
		byte[] raw = readRawFile(cacheKey);
		if (raw == null) return null;
		CacheRecord rec = CacheRecord.decode(raw);
		if (rec == null || rec.isExpired(System.currentTimeMillis())) {
			evictKey(cacheKey);
			return null;
		}
		hitCount.incrementAndGet();
		bytesServedLocally.addAndGet(rec.body.length);
		return rec;
	}

	@Nullable
	public byte[] getEncodedRecord(String cacheKey) {
		byte[] raw = readRawFile(cacheKey);
		if (raw == null) return null;
		CacheRecord rec = CacheRecord.decode(raw);
		if (rec == null || rec.isExpired(System.currentTimeMillis())) {
			evictKey(cacheKey);
			return null;
		}
		hitCount.incrementAndGet();
		bytesServedLocally.addAndGet(rec.body.length);
		return raw;
	}

	@Nullable
	private byte[] readRawFile(String cacheKey) {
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
			return bos.toByteArray();
		} catch (IOException e) {
			return null;
		}
	}

	private void evictKey(String cacheKey) {
		String fileKey = hashKey(cacheKey) + ".chunk";
		synchronized (lock) {
			CacheEntry entry = entries.remove(fileKey);
			if (entry != null) {
				usedBytes = Math.max(0L, usedBytes - entry.length);
				if (entry.file.exists()) {
					entry.file.delete();
				}
			}
		}
	}

	public void put(String cacheKey, byte[] data) {
		put(cacheKey, 200, "application/octet-stream", "", DEFAULT_TTL_MS, data);
	}

	public void put(String cacheKey, int statusCode, @Nullable String contentType,
			@Nullable String contentEncoding, long ttlMs, byte[] data) {
		if (data == null || data.length == 0) return;
		if (data.length > 16 * 1024 * 1024) return; // cap single chunk at 16 MB
		long effectiveTtl = ttlMs > 0L ? ttlMs : DEFAULT_TTL_MS;
		long expiresAtMs = System.currentTimeMillis() + effectiveTtl;
		CacheRecord record = new CacheRecord(statusCode, contentType, contentEncoding, expiresAtMs, data);
		byte[] encoded;
		try {
			encoded = record.encode();
		} catch (IOException e) {
			return;
		}
		String fileKey = hashKey(cacheKey) + ".chunk";
		File target = new File(cacheDir, fileKey);
		try (FileOutputStream fos = new FileOutputStream(target)) {
			fos.write(encoded);
		} catch (IOException e) {
			return;
		}
		synchronized (lock) {
			CacheEntry prev = entries.remove(fileKey);
			if (prev != null) {
				usedBytes -= prev.length;
			}
			entries.put(fileKey, new CacheEntry(target, encoded.length));
			usedBytes += encoded.length;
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
