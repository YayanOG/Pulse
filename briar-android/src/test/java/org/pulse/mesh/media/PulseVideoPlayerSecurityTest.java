package org.pulse.mesh.media;

import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class PulseVideoPlayerSecurityTest {

	@Test
	public void testResolveSafeVideoFileBlocksTraversalAndOutsidePaths() throws Exception {
		File filesDir = Files.createTempDirectory("pulse_player_sec").toFile();
		try {
			File videosDir = new File(filesDir, "pulse_videos");
			//noinspection ResultOfMethodCallIgnored
			videosDir.mkdirs();

			File validVideo = new File(videosDir, "clip.mp4");
			try (FileOutputStream fos = new FileOutputStream(validVideo)) {
				fos.write(new byte[]{1, 2, 3});
			}

			File outsideFile = new File(filesDir, "secret.db");
			try (FileOutputStream fos = new FileOutputStream(outsideFile)) {
				fos.write(new byte[]{4, 5, 6});
			}

			// Valid video inside files/pulse_videos/
			File resolved = PulseVideoPlayerActivity.resolveSafeVideoFile(
					filesDir, validVideo.getAbsolutePath());
			assertNotNull(resolved);
			assertEquals(validVideo.getCanonicalPath(), resolved.getCanonicalPath());

			// Traversal outside pulse_videos/ must be rejected
			String traversalPath = videosDir.getAbsolutePath() + File.separator + ".."
					+ File.separator + "secret.db";
			assertNull(PulseVideoPlayerActivity.resolveSafeVideoFile(filesDir, traversalPath));

			// Arbitrary external file must be rejected
			assertNull(PulseVideoPlayerActivity.resolveSafeVideoFile(
					filesDir, outsideFile.getAbsolutePath()));

			// Null / missing file must be rejected
			assertNull(PulseVideoPlayerActivity.resolveSafeVideoFile(filesDir, null));
			assertNull(PulseVideoPlayerActivity.resolveSafeVideoFile(
					filesDir, new File(videosDir, "nonexistent.mp4").getAbsolutePath()));
		} finally {
			deleteRecursive(filesDir);
		}
	}

	private static void deleteRecursive(File f) {
		if (f == null || !f.exists()) return;
		File[] children = f.listFiles();
		if (children != null) {
			for (File c : children) deleteRecursive(c);
		}
		//noinspection ResultOfMethodCallIgnored
		f.delete();
	}
}
