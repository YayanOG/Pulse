package org.pulse.mesh.browser;

import android.app.Application;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Local-only browser bookmarks & offline WebArchive (.mht) store.
 * Bookmarked pages never auto-refresh or consume background mesh/mobile bandwidth.
 */
@Singleton
public class PulseBookmarkManager {

	@JsonIgnoreProperties(ignoreUnknown = true)
	public static class BookmarkItem {
		public String id = "";
		public String title = "";
		public String url = "";
		public long savedAtMs = 0L;
		@Nullable
		public String offlineArchivePath = null;
		public long offlineSavedAtMs = 0L;
		public long offlineSizeBytes = 0L;

		public BookmarkItem() {
		}

		public BookmarkItem(String id, String title, String url, long savedAtMs) {
			this.id = id;
			this.title = title;
			this.url = url;
			this.savedAtMs = savedAtMs;
		}
	}

	private final File bookmarksFile;
	private final File offlinePagesDir;
	private final ObjectMapper mapper = new ObjectMapper();
	private final Object lock = new Object();
	private final List<BookmarkItem> items = new ArrayList<>();

	@Inject
	public PulseBookmarkManager(Application app) {
		this(new File(app.getNoBackupFilesDir(), "pulse_bookmarks.json"),
				new File(app.getNoBackupFilesDir(), "pulse_offline_pages"));
	}

	// Constructor for JVM unit tests
	public PulseBookmarkManager(File bookmarksFile, File offlinePagesDir) {
		this.bookmarksFile = bookmarksFile;
		this.offlinePagesDir = offlinePagesDir;
		if (!offlinePagesDir.exists()) {
			//noinspection ResultOfMethodCallIgnored
			offlinePagesDir.mkdirs();
		}
		loadFromDisk();
	}

	public List<BookmarkItem> getBookmarks() {
		synchronized (lock) {
			return Collections.unmodifiableList(new ArrayList<>(items));
		}
	}

	public int getBookmarkCount() {
		synchronized (lock) {
			return items.size();
		}
	}

	public boolean isBookmarked(@Nullable String url) {
		return getBookmark(url) != null;
	}

	@Nullable
	public BookmarkItem getBookmark(@Nullable String url) {
		String norm = normalizeUrl(url);
		if (norm.isEmpty()) return null;
		synchronized (lock) {
			for (BookmarkItem item : items) {
				if (norm.equals(item.url)) return item;
			}
		}
		return null;
	}

	public BookmarkItem addOrUpdateBookmark(@Nullable String title, String url) {
		String norm = normalizeUrl(url);
		if (norm.isEmpty()) {
			throw new IllegalArgumentException("Empty bookmark URL");
		}
		String cleanTitle = (title == null || title.trim().isEmpty()) ? norm : title.trim();
		synchronized (lock) {
			for (BookmarkItem item : items) {
				if (norm.equals(item.url)) {
					item.title = cleanTitle;
					saveToDisk();
					return item;
				}
			}
			BookmarkItem created = new BookmarkItem(
					UUID.randomUUID().toString(), cleanTitle, norm, System.currentTimeMillis());
			items.add(0, created);
			saveToDisk();
			return created;
		}
	}

	public boolean removeBookmark(@Nullable String url) {
		String norm = normalizeUrl(url);
		if (norm.isEmpty()) return false;
		synchronized (lock) {
			for (int i = 0; i < items.size(); i++) {
				BookmarkItem item = items.get(i);
				if (norm.equals(item.url)) {
					deleteOfflineFileQuietly(item.offlineArchivePath);
					items.remove(i);
					saveToDisk();
					return true;
				}
			}
		}
		return false;
	}

	public File createTargetArchiveFile(String url) {
		if (!offlinePagesDir.exists()) {
			//noinspection ResultOfMethodCallIgnored
			offlinePagesDir.mkdirs();
		}
		return new File(offlinePagesDir, sha256Prefix(normalizeUrl(url)) + ".mht");
	}

	public boolean isInternalOfflineArchive(@Nullable File file) {
		if (file == null) return false;
		try {
			String base = offlinePagesDir.getCanonicalPath();
			String target = file.getCanonicalPath();
			return target.startsWith(base + File.separator);
		} catch (IOException e) {
			return false;
		}
	}

	public void attachOfflineArchive(@Nullable String title, String url,
			String archivePath, long sizeBytes) {
		String norm = normalizeUrl(url);
		if (norm.isEmpty()) return;
		synchronized (lock) {
			BookmarkItem item = getBookmark(norm);
			if (item == null) {
				item = addOrUpdateBookmark(title, norm);
			} else if (title != null && !title.trim().isEmpty()) {
				item.title = title.trim();
			}
			item.offlineArchivePath = archivePath;
			item.offlineSavedAtMs = System.currentTimeMillis();
			item.offlineSizeBytes = Math.max(0L, sizeBytes);
			saveToDisk();
		}
	}

	public long getTotalOfflineBytes() {
		synchronized (lock) {
			long total = 0L;
			for (BookmarkItem item : items) {
				if (item.offlineArchivePath != null) {
					File f = new File(item.offlineArchivePath);
					if (f.exists()) total += f.length();
				}
			}
			return total;
		}
	}

	public void clearAllOfflineArchives() {
		synchronized (lock) {
			for (BookmarkItem item : items) {
				deleteOfflineFileQuietly(item.offlineArchivePath);
				item.offlineArchivePath = null;
				item.offlineSavedAtMs = 0L;
				item.offlineSizeBytes = 0L;
			}
			File[] files = offlinePagesDir.listFiles();
			if (files != null) {
				for (File f : files) {
					//noinspection ResultOfMethodCallIgnored
					f.delete();
				}
			}
			saveToDisk();
		}
	}

	private void loadFromDisk() {
		synchronized (lock) {
			items.clear();
			if (!bookmarksFile.exists()) return;
			try {
				List<BookmarkItem> loaded = mapper.readValue(
						bookmarksFile, new TypeReference<List<BookmarkItem>>() {});
				if (loaded != null) {
					items.addAll(loaded);
				}
			} catch (Exception ignored) {
			}
		}
	}

	private void saveToDisk() {
		try {
			File parent = bookmarksFile.getParentFile();
			if (parent != null && !parent.exists()) {
				//noinspection ResultOfMethodCallIgnored
				parent.mkdirs();
			}
			mapper.writerWithDefaultPrettyPrinter().writeValue(bookmarksFile, items);
		} catch (IOException ignored) {
		}
	}

	private static void deleteOfflineFileQuietly(@Nullable String path) {
		if (path == null || path.isEmpty()) return;
		try {
			File f = new File(path);
			if (f.exists()) {
				//noinspection ResultOfMethodCallIgnored
				f.delete();
			}
		} catch (Exception ignored) {
		}
	}

	public static String normalizeUrl(@Nullable String url) {
		if (url == null) return "";
		return url.trim();
	}

	private static String sha256Prefix(String s) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
			StringBuilder sb = new StringBuilder(24);
			for (int i = 0; i < 12 && i < d.length; i++) {
				sb.append(String.format("%02x", d[i] & 0xFF));
			}
			return sb.toString();
		} catch (Exception e) {
			return Integer.toHexString(s.hashCode());
		}
	}
}
