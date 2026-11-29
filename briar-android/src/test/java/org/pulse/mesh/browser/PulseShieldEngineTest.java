package org.pulse.mesh.browser;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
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
}
