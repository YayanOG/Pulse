package org.pulse.mesh.browser;

import android.app.Application;

import org.brotli.dec.BrotliInputStream;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

import io.airlift.compress.zstd.ZstdInputStream;

/**
 * Brave-style origin ad/tracker blocker + 3 bandwidth-saving shield modes:
 * 1. STANDARD: Blocks ads, trackers, telemetry, and strips UTM/fbclid params.
 * 2. MESH_SAVER: Also replaces unrequested images with tap-to-load SVG placeholders.
 * 3. PURE_READER: Requests Brotli/Zstd compressed text and extracts clean article HTML via Jsoup.
 */
@Singleton
public class PulseShieldEngine {

	public enum ShieldMode {
		STANDARD,
		MESH_SAVER,
		PURE_READER
	}

	private final Set<String> blockedDomains = new HashSet<>();
	private final List<String> blockedPathPatterns = new ArrayList<>();
	private final AtomicInteger blockedCount = new AtomicInteger(0);
	private volatile ShieldMode mode = ShieldMode.STANDARD;

	@Inject
	public PulseShieldEngine(Application app) {
		try (InputStream is = app.getAssets().open("adblock/pulse_filters.txt")) {
			loadRules(is);
		} catch (IOException ignored) {
			loadBuiltinFallbackRules();
		}
	}

	// Constructor for JVM unit tests
	public PulseShieldEngine(InputStream rulesStream) throws IOException {
		loadRules(rulesStream);
	}

	private void loadRules(InputStream is) throws IOException {
		try (BufferedReader br = new BufferedReader(
				new InputStreamReader(is, StandardCharsets.UTF_8))) {
			String line;
			while ((line = br.readLine()) != null) {
				String trimmed = line.trim().toLowerCase(Locale.US);
				if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
				if (trimmed.startsWith("||")) {
					blockedPathPatterns.add(trimmed.substring(2));
				} else {
					blockedDomains.add(trimmed);
				}
			}
		}
	}

	private void loadBuiltinFallbackRules() {
		blockedDomains.add("doubleclick.net");
		blockedDomains.add("googlesyndication.com");
		blockedDomains.add("google-analytics.com");
		blockedDomains.add("ads.youtube.com");
		blockedPathPatterns.add("/pagead/");
		blockedPathPatterns.add("/ptracking");
		blockedPathPatterns.add("/youtubei/v1/log_event");
	}

	public ShieldMode getMode() {
		return mode;
	}

	public void setMode(ShieldMode mode) {
		this.mode = mode;
	}

	public int getBlockedCount() {
		return blockedCount.get();
	}

	public void resetBlockedCount() {
		blockedCount.set(0);
	}

	public String sanitizeUrl(String url) {
		return UrlSanitizer.stripTrackingParams(url);
	}

	public boolean shouldBlockRequest(String url, boolean isMainFrame) {
		if (url == null || isMainFrame) return false;
		String lower = url.toLowerCase(Locale.US);
		if (lower.startsWith("http://127.0.0.1") || lower.startsWith("http://localhost")) {
			return false;
		}
		String host = extractHost(lower);
		if (host != null && isBlockedHost(host)) {
			blockedCount.incrementAndGet();
			return true;
		}
		for (String pattern : blockedPathPatterns) {
			if (lower.contains(pattern)) {
				blockedCount.incrementAndGet();
				return true;
			}
		}
		return false;
	}

	private boolean isBlockedHost(String host) {
		String candidate = host;
		while (!candidate.isEmpty()) {
			if (blockedDomains.contains(candidate)) return true;
			int dot = candidate.indexOf('.');
			if (dot < 0) break;
			candidate = candidate.substring(dot + 1);
		}
		return false;
	}

	@Nullable
	private static String extractHost(String url) {
		try {
			URI uri = URI.create(url);
			return uri.getHost();
		} catch (Exception e) {
			return null;
		}
	}

	public boolean shouldDeferImage(String url, boolean isMainFrame, boolean explicitlyAllowed) {
		if (mode != ShieldMode.MESH_SAVER || isMainFrame || explicitlyAllowed) return false;
		String lower = url.toLowerCase(Locale.US);
		return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
				|| lower.endsWith(".webp") || lower.endsWith(".gif") || lower.contains("format=webp");
	}

	public static byte[] createImagePlaceholderSvgBytes() {
		String svg = "<svg xmlns='http://www.w3.org/2000/svg' width='240' height='120' viewBox='0 0 240 120'>"
				+ "<rect width='240' height='120' rx='8' fill='#10253A'/>"
				+ "<text x='120' y='64' text-anchor='middle' fill='#00E5A3' font-family='sans-serif' font-size='13'>"
				+ "Pulse Ahorro de Malla</text></svg>";
		return svg.getBytes(StandardCharsets.UTF_8);
	}

	public static byte[] decompressPayload(byte[] compressed, @Nullable String contentEncoding)
			throws IOException {
		if (contentEncoding == null || contentEncoding.trim().isEmpty()) {
			return compressed;
		}
		String enc = contentEncoding.trim().toLowerCase(Locale.US);
		if ("br".equals(enc)) {
			try (InputStream in = new BrotliInputStream(new ByteArrayInputStream(compressed))) {
				return readAll(in);
			}
		} else if ("zstd".equals(enc) || "zst".equals(enc)) {
			try (InputStream in = new ZstdInputStream(new ByteArrayInputStream(compressed))) {
				return readAll(in);
			}
		} else if ("gzip".equals(enc)) {
			try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
				return readAll(in);
			}
		}
		return compressed;
	}

	private static byte[] readAll(InputStream in) throws IOException {
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		byte[] buf = new byte[8192];
		int n;
		while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
		return bos.toByteArray();
	}

	public static String extractPureReaderHtml(String rawHtml, String baseUrl) {
		Document doc = Jsoup.parse(rawHtml, baseUrl);
		doc.select("script, style, iframe, noscript, img, video, audio, svg, nav, footer, aside").remove();
		String title = doc.title();
		Elements paragraphs = doc.select("article p, main p, p, h1, h2, h3, li");
		StringBuilder body = new StringBuilder();
		for (Element el : paragraphs) {
			String text = el.text().trim();
			if (text.length() < 20 && el.tagName().equals("p")) continue;
			body.append("<").append(el.tagName()).append(">")
					.append(Jsoup.parse(text).text())
					.append("</").append(el.tagName()).append(">");
		}
		if (body.length() == 0 && doc.body() != null) {
			body.append("<p>").append(doc.body().text()).append("</p>");
		}
		return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
				+ "<meta name='viewport' content='width=device-width,initial-scale=1'>"
				+ "<style>body{font-family:sans-serif;background:#08111A;color:#E6F1F5;"
				+ "max-width:720px;margin:0 auto;padding:18px;line-height:1.6;}"
				+ "h1,h2,h3{color:#00E5A3;} .badge{display:inline-block;padding:4px 10px;"
				+ "border-radius:12px;background:#0D5C63;color:#FFF;font-size:12px;margin-bottom:12px;}"
				+ "</style></head><body>"
				+ "<div class='badge'>Pulse Modo Lectura Pura (Brotli/Zstd)</div>"
				+ "<h1>" + escapeHtml(title.isEmpty() ? baseUrl : title) + "</h1>"
				+ body
				+ "</body></html>";
	}

	private static String escapeHtml(String s) {
		return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
	}
}
