package org.pulse.mesh.browser;

import android.app.Application;

import org.pulse.mesh.settings.PulsePreferences;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Local bounded LRU disk cache for HTTP GET responses served via {@link PulseLocalHttpProxy}.
 * Drastically reduces redundant Bluetooth / Mesh round-trips when browsing pages repeatedly.
 */
@Singleton
public class PulseProxyDiskCache {

	public static final class CacheEntry {
		public final int statusCode;
		public final String contentType;
		public final String contentEncoding;
		public final String etag;
		public final long expiresAtMs;
		public final byte[] body;

		public CacheEntry(int statusCode, String contentType, String contentEncoding,
				String etag, long expiresAtMs, byte[] body) {
			this.statusCode = statusCode;
			this.contentType = contentType == null ? "application/octet-stream" : contentType;
			this.contentEncoding = contentEncoding == null ? "" : contentEncoding;
			this.etag = etag == null ? "" : etag;
			this.expiresAtMs = expiresAtMs;
			this.body = body;
		}
	}

	private static final int MAGIC = 0x50434131; // "PCA1"
	private static final int MAX_SINGLE_ENTRY_BYTES = 8 * 1024 * 1024;
	private static final long DEFAULT_TTL_MS = 10 * 60 * 1000L;

	private final File cacheDir;
	private final AtomicLong maxBytes;
	private final Object ioLock = new Object();

	@Inject
	public PulseProxyDiskCache(Application app, PulsePreferences prefs) {
		this(new File(app.getCacheDir(), "pulse_proxy_cache"),
				(long) prefs.getBrowserCacheMaxMb() * 1024L * 1024L);
		prefs.addListener(() -> setMaxBytes((long) prefs.getBrowserCacheMaxMb() * 1024L * 1024L));
	}

	// Constructor for JVM unit tests
	public PulseProxyDiskCache(File cacheDir, long maxBytes) {
		this.cacheDir = cacheDir;
		this.maxBytes = new AtomicLong(Math.max(1024L * 1024L, maxBytes));
		if (!cacheDir.exists()) {
			//noinspection ResultOfMethodCallIgnored
			cacheDir.mkdirs();
		}
	}

	public void setMaxBytes(long bytes) {
		this.maxBytes.set(Math.max(1024L * 1024L, bytes));
		evictIfNeeded();
	}

	@Nullable
	public CacheEntry get(String url, boolean allowStaleIfOffline) {
		File f = fileForUrl(url);
		if (!f.exists()) return null;
		synchronized (ioLock) {
			if (!f.exists()) return null;
			try (DataInputStream dis = new DataInputStream(new FileInputStream(f))) {
				int magic = dis.readInt();
				if (magic != MAGIC) return null;
				int status = dis.readInt();
				String ct = dis.readUTF();
				String ce = dis.readUTF();
				String etag = dis.readUTF();
				long expiresAt = dis.readLong();
				int len = dis.readInt();
				if (len < 0 || len > MAX_SINGLE_ENTRY_BYTES) return null;
				if (!allowStaleIfOffline && expiresAt > 0 && System.currentTimeMillis() > expiresAt) {
					return null;
				}
				byte[] body = new byte[len];
				dis.readFully(body);
				//noinspection ResultOfMethodCallIgnored
				f.setLastModified(System.currentTimeMillis());
				return new CacheEntry(status, ct, ce, etag, expiresAt, body);
			} catch (IOException e) {
				//noinspection ResultOfMethodCallIgnored
				f.delete();
				return null;
			}
		}
	}

	public void put(String url, int statusCode, @Nullable String contentType,
			@Nullable String contentEncoding, @Nullable String etag,
			@Nullable String cacheControl, byte[] body) {
		if (statusCode != 200 || body == null || body.length == 0
				|| body.length > MAX_SINGLE_ENTRY_BYTES) {
			return;
		}
		if (cacheControl != null) {
			String cc = cacheControl.toLowerCase();
			if (cc.contains("no-store") || cc.contains("private")) return;
		}
		long ttl = parseMaxAgeMs(cacheControl);
		long expiresAt = System.currentTimeMillis() + ttl;
		File f = fileForUrl(url);
		synchronized (ioLock) {
			if (!cacheDir.exists()) {
				//noinspection ResultOfMethodCallIgnored
				cacheDir.mkdirs();
			}
			File tmp = new File(cacheDir, f.getName() + ".tmp");
			try (DataOutputStream dos = new DataOutputStream(new FileOutputStream(tmp))) {
				dos.writeInt(MAGIC);
				dos.writeInt(statusCode);
				dos.writeUTF(contentType == null ? "application/octet-stream" : contentType);
				dos.writeUTF(contentEncoding == null ? "" : contentEncoding);
				dos.writeUTF(etag == null ? "" : etag);
				dos.writeLong(expiresAt);
				dos.writeInt(body.length);
				dos.write(body);
				dos.flush();
			} catch (IOException e) {
				//noinspection ResultOfMethodCallIgnored
				tmp.delete();
				return;
			}
			if (f.exists()) {
				//noinspection ResultOfMethodCallIgnored
				f.delete();
			}
			if (!tmp.renameTo(f)) {
				//noinspection ResultOfMethodCallIgnored
				tmp.delete();
			}
			evictIfNeeded();
		}
	}

	public long getUsedBytes() {
		synchronized (ioLock) {
			File[] files = cacheDir.listFiles();
			if (files == null) return 0L;
			long sum = 0L;
			for (File f : files) {
				if (f.isFile()) sum += f.length();
			}
			return sum;
		}
	}

	public int getEntryCount() {
		synchronized (ioLock) {
			File[] files = cacheDir.listFiles();
			if (files == null) return 0;
			int count = 0;
			for (File f : files) {
				if (f.isFile() && f.getName().endsWith(".pcc")) count++;
			}
			return count;
		}
	}

	public void clear() {
		synchronized (ioLock) {
			File[] files = cacheDir.listFiles();
			if (files == null) return;
			for (File f : files) {
				//noinspection ResultOfMethodCallIgnored
				f.delete();
			}
		}
	}

	private void evictIfNeeded() {
		long limit = maxBytes.get();
		File[] files = cacheDir.listFiles();
		if (files == null) return;
		long total = 0L;
		for (File f : files) {
			if (f.isFile()) total += f.length();
		}
		if (total <= limit) return;
		Arrays.sort(files, Comparator.comparingLong(File::lastModified));
		for (File f : files) {
			if (total <= limit) break;
			long len = f.length();
			if (f.delete()) {
				total -= len;
			}
		}
	}

	private static long parseMaxAgeMs(@Nullable String cacheControl) {
		if (cacheControl == null) return DEFAULT_TTL_MS;
		String lower = cacheControl.toLowerCase();
		int idx = lower.indexOf("max-age=");
		if (idx < 0) return DEFAULT_TTL_MS;
		int start = idx + 8;
		int end = start;
		while (end < lower.length() && Character.isDigit(lower.charAt(end))) {
			end++;
		}
		if (end == start) return DEFAULT_TTL_MS;
		try {
			long sec = Long.parseLong(lower.substring(start, end));
			return Math.max(30_000L, Math.min(7L * 24 * 3600 * 1000L, sec * 1000L));
		} catch (NumberFormatException e) {
			return DEFAULT_TTL_MS;
		}
	}

	private File fileForUrl(String url) {
		return new File(cacheDir, sha256Hex(url) + ".pcc");
	}

	private static String sha256Hex(String input) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] d = md.digest(input.getBytes(StandardCharsets.UTF_8));
			StringBuilder sb = new StringBuilder(d.length * 2);
			for (byte b : d) {
				sb.append(String.format("%02x", b & 0xFF));
			}
			return sb.toString();
		} catch (Exception e) {
			return Integer.toHexString(input.hashCode());
		}
	}
}
