package org.pulse.mesh.browser;

import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.Provider;
import java.security.Security;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class PulseBookmarkManagerTest {

	@BeforeClass
	public static void stripUnixPrngOnWindows() {
		if (!new File("/dev/urandom").exists()) {
			for (Provider p : Security.getProviders()) {
				if (p.getClass().getName().contains("UnixSecureRandomProvider")) {
					Security.removeProvider(p.getName());
				}
			}
		}
	}

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@Test
	public void testBookmarkPersistenceAndOfflineArchive() throws Exception {
		File json = new File(tmp.getRoot(), "bookmarks.json");
		File offlineDir = tmp.newFolder("offline_pages");

		PulseBookmarkManager mgr = new PulseBookmarkManager(json, offlineDir);
		assertEquals(0, mgr.getBookmarkCount());

		mgr.addOrUpdateBookmark("Wikipedia ES", "https://es.wikipedia.org/wiki/Bluetooth");
		assertTrue(mgr.isBookmarked("https://es.wikipedia.org/wiki/Bluetooth"));
		assertEquals(1, mgr.getBookmarkCount());

		File mht = mgr.createTargetArchiveFile("https://es.wikipedia.org/wiki/Bluetooth");
		assertTrue(mgr.isInternalOfflineArchive(mht));
		byte[] dummyMht = "MIME-Version: 1.0\r\nContent-Type: text/html\r\n\r\n<h1>Offline</h1>"
				.getBytes(StandardCharsets.UTF_8);
		try (FileOutputStream fos = new FileOutputStream(mht)) {
			fos.write(dummyMht);
		}
		mgr.attachOfflineArchive("Wikipedia ES", "https://es.wikipedia.org/wiki/Bluetooth",
				mht.getAbsolutePath(), dummyMht.length);
		assertEquals(dummyMht.length, mgr.getTotalOfflineBytes());

		// Reload from disk in fresh instance
		PulseBookmarkManager reloaded = new PulseBookmarkManager(json, offlineDir);
		assertEquals(1, reloaded.getBookmarkCount());
		PulseBookmarkManager.BookmarkItem item = reloaded.getBookmark("https://es.wikipedia.org/wiki/Bluetooth");
		assertNotNull(item);
		assertEquals("Wikipedia ES", item.title);
		assertEquals(mht.getAbsolutePath(), item.offlineArchivePath);

		reloaded.clearAllOfflineArchives();
		assertEquals(0L, reloaded.getTotalOfflineBytes());
		assertTrue(reloaded.isBookmarked("https://es.wikipedia.org/wiki/Bluetooth"));

		assertTrue(reloaded.removeBookmark("https://es.wikipedia.org/wiki/Bluetooth"));
		assertFalse(reloaded.isBookmarked("https://es.wikipedia.org/wiki/Bluetooth"));
		assertEquals(0, reloaded.getBookmarkCount());
	}
}
