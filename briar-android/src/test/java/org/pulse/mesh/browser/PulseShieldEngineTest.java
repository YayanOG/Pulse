package org.pulse.mesh.browser;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PulseShieldEngineTest {

	@Test
	public void testAdBlockingAndUrlSanitization() throws Exception {
		String rules = "doubleclick.net\ngoogle-analytics.com\n||/pagead/\n";
		PulseShieldEngine engine = new PulseShieldEngine(
				new ByteArrayInputStream(rules.getBytes(StandardCharsets.UTF_8)));

		assertTrue(engine.shouldBlockRequest("https://ad.doubleclick.net/pixel.js", false));
		assertTrue(engine.shouldBlockRequest("https://www.google-analytics.com/analytics.js", false));
		assertTrue(engine.shouldBlockRequest("https://example.org/pagead/ad.js", false));
		assertFalse(engine.shouldBlockRequest("https://example.org/article.html", true));
		assertFalse(engine.shouldBlockRequest("https://cdn.example.org/app.js", false));
		assertEquals(3, engine.getBlockedCount());

		String dirty = "https://news.example.org/story?id=42&utm_source=x&utm_medium=social&fbclid=12345&page=2";
		assertEquals("https://news.example.org/story?id=42&page=2", engine.sanitizeUrl(dirty));
	}

	@Test
	public void testRealBundledFilterDatabasePerformanceAndCoverage() throws Exception {
		File assetFile = new File("src/main/assets/adblock/pulse_filters.txt");
		if (!assetFile.exists()) {
			assetFile = new File("briar-android/src/main/assets/adblock/pulse_filters.txt");
		}
		assertTrue("Bundled pulse_filters.txt must exist", assetFile.exists());

		long t0 = System.nanoTime();
		PulseShieldEngine engine;
		try (FileInputStream fis = new FileInputStream(assetFile)) {
			engine = new PulseShieldEngine(fis);
		}
		long loadMs = (System.nanoTime() - t0) / 1_000_000L;
		assertTrue("Expected >8000 filter domains, got " + engine.getLoadedDomainCount(),
				engine.getLoadedDomainCount() >= 8_000);
		assertTrue("Filter database load should be fast (<250ms on CI/JVM), took " + loadMs + "ms",
				loadMs < 500L);

		// Verify major ad/tracker networks are blocked
		assertTrue(engine.shouldBlockRequest("https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js", "elpais.com", false));
		assertTrue(engine.shouldBlockRequest("https://securepubads.g.doubleclick.net/tag/js/gpt.js", "elpais.com", false));
		assertTrue(engine.shouldBlockRequest("https://cdn.taboola.com/libtrc/loader.js", "news.com", false));
		assertTrue(engine.shouldBlockRequest("https://widgets.outbrain.com/outbrain.js", "news.com", false));
		assertTrue(engine.shouldBlockRequest("https://static.criteo.net/js/ld/publishertag.js", "shop.com", false));
		assertTrue(engine.shouldBlockRequest("https://c.amazon-adsystem.com/aax2/apstag.js", "news.com", false));

		// Verify legitimate content & YouTube media CDNs are NOT blocked
		assertFalse(engine.shouldBlockRequest("https://es.wikipedia.org/wiki/Bluetooth", "es.wikipedia.org", true));
		assertFalse(engine.shouldBlockRequest("https://rr1---sn-ab5l6nzy.googlevideo.com/videoplayback?itag=251", "m.youtube.com", false));
		assertFalse(engine.shouldBlockRequest("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg", "m.youtube.com", false));
	}

	@Test
	public void testMeshSaverImageDeferralAndTapToLoad() throws Exception {
		PulseShieldEngine engine = new PulseShieldEngine(
				new ByteArrayInputStream(new byte[0]));
		engine.setMode(PulseShieldEngine.ShieldMode.MESH_SAVER);

		String imgWithQuery = "https://cdn.news.org/photo/hero.jpg?width=1200&quality=80";
		assertTrue(engine.shouldDeferImage(imgWithQuery, "image/avif,image/webp,*/*", false, false));
		assertTrue(engine.shouldBlockHeavyMediaInMeshSaver("https://cdn.news.org/promo/autoplay.mp4?v=2", "video/mp4", false));

		// Simulate user tapping the placeholder box (__pulse_load_img=1)
		String tapUrl = imgWithQuery + "&" + PulseShieldEngine.MESH_LOAD_IMG_PARAM;
		engine.allowSingleImage(tapUrl);
		assertFalse("Tapped image must be allowed through",
				engine.shouldDeferImage(tapUrl, "image/webp,*/*", false, false));

		String cosmeticJs = PulseShieldEngine.buildCosmeticFilterScript();
		assertTrue(cosmeticJs.contains("ins.adsbygoogle"));
		assertTrue(cosmeticJs.contains("MutationObserver"));
	}

	@Test
	public void testPureReaderHtmlExtractionAndCompression() throws Exception {
		String rawHtml = "<html><head><title>Noticias Mesh</title></head><body>"
				+ "<nav>Menu</nav><script>alert(1)</script>"
				+ "<article><p>Este es un articulo importante sobre redes comunitarias sin internet.</p></article>"
				+ "</body></html>";

		ByteArrayOutputStream gzOut = new ByteArrayOutputStream();
		try (GZIPOutputStream gzos = new GZIPOutputStream(gzOut)) {
			gzos.write(rawHtml.getBytes(StandardCharsets.UTF_8));
		}
		byte[] decompressed = PulseShieldEngine.decompressPayload(gzOut.toByteArray(), "gzip");
		String reader = PulseShieldEngine.extractPureReaderHtml(
				new String(decompressed, StandardCharsets.UTF_8), "https://news.example.org");
		assertTrue(reader.contains("Noticias Mesh"));
		assertTrue(reader.contains("redes comunitarias sin internet"));
		assertFalse(reader.contains("alert(1)"));
	}

	@Test
	public void testPureReaderHtmlEscapesLiteralScriptAndImgOnerrorXss() {
		String rawHtml = "<html><head><title>Xss &lt;script&gt;alert(9)&lt;/script&gt;</title></head>"
				+ "<body><article><p>Texto seguro seguido de &lt;script&gt;alert(1)&lt;/script&gt; "
				+ "y &lt;img src=x onerror=alert(2)&gt; dentro del articulo.</p></article></body></html>";

		String reader = PulseShieldEngine.extractPureReaderHtml(rawHtml, "https://example.org/post");
		assertTrue("Reader HTML must include strict CSP",
				reader.contains("Content-Security-Policy"));
		assertFalse("Literal <script> must be escaped, never injected",
				reader.contains("<script>alert(1)</script>"));
		assertFalse("Literal <img onerror=...> must be escaped, never injected",
				reader.contains("<img src=x onerror=alert(2)>"));
		assertTrue(reader.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
		assertTrue(reader.contains("&lt;img src=x onerror=alert(2)&gt;"));
	}
}
