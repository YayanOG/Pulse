package org.pulse.mesh.browser;

import android.app.Application;
import android.util.Log;
import android.webkit.WebResourceResponse;

import org.brotli.dec.BrotliInputStream;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.pulse.mesh.net.AdGuardDnsResolver;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

import io.airlift.compress.zstd.ZstdInputStream;

/**
 * 3-Layer Open-Source Shield Engine for Pulse Browser & Local Mesh Proxy:
 * Layer 1: AdGuard DNS (DoH + UDP/TCP fallback) sinkhole/NXDOMAIN integration & live counter.
 * Layer 2: Fast O(1) parent-domain HashSet (~10,000+ open-source AdGuard/Peter Lowe/EasyPrivacy
 *          root domains loaded in <25ms) + URL path/tracker pattern blocking for all subresources.
 * Layer 3: Cosmetic CSS + MutationObserver injection to collapse ad slots & whitespace, plus
 *          tap-to-load image placeholders in MESH_SAVER mode and Brotli/Zstd Jsoup PURE_READER.
 */
@Singleton
public class PulseShieldEngine {

	private static final String TAG = "PulseShield";
	public static final String MESH_LOAD_IMG_PARAM = "__pulse_load_img=1";

	private static final byte[] TRANSPARENT_GIF_1X1 = new byte[]{
			0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00, (byte) 0x80, 0x00,
			0x00, 0x00, 0x00, 0x00, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x21, (byte) 0xF9,
			0x04, 0x01, 0x00, 0x00, 0x00, 0x00, 0x2C, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00,
			0x01, 0x00, 0x00, 0x02, 0x02, 0x44, 0x01, 0x00, 0x3B
	};

	public enum ShieldMode {
		STANDARD,
		MESH_SAVER,
		PURE_READER
	}

	public interface ShieldListener {
		void onBlockedCountChanged(int totalBlocked);
	}

	private final Set<String> blockedDomains = new HashSet<>(16384);
	private final List<String> blockedPathPatterns = new ArrayList<>(64);
	private final Set<String> allowedSingleImages =
			Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
	private final CopyOnWriteArrayList<ShieldListener> listeners = new CopyOnWriteArrayList<>();
	private final AtomicInteger blockedCount = new AtomicInteger(0);
	private volatile ShieldMode mode = ShieldMode.STANDARD;

	@Inject
	public PulseShieldEngine(Application app, AdGuardDnsResolver adGuardDnsResolver) {
		long t0 = System.currentTimeMillis();
		try (InputStream is = app.getAssets().open("adblock/pulse_filters.txt")) {
			loadRules(is);
		} catch (IOException ignored) {
			loadBuiltinFallbackRules();
		}
		long dt = System.currentTimeMillis() - t0;
		Log.i(TAG, "Loaded " + blockedDomains.size() + " ad/tracker domains and "
				+ blockedPathPatterns.size() + " URL rules in " + dt + "ms");

		adGuardDnsResolver.setBlockListener((hostname, reason) -> recordExternalBlock());
	}

	// Constructor for JVM unit tests
	public PulseShieldEngine(InputStream rulesStream) throws IOException {
		loadRules(rulesStream);
	}

	private void loadRules(InputStream is) throws IOException {
		try (BufferedReader br = new BufferedReader(
				new InputStreamReader(is, StandardCharsets.UTF_8), 32768)) {
			String line;
			while ((line = br.readLine()) != null) {
				String trimmed = line.trim().toLowerCase(Locale.US);
				if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
					continue;
				}
				if (trimmed.startsWith("||")) {
					String body = trimmed.substring(2);
					if (body.startsWith("/") || body.contains("/")) {
						blockedPathPatterns.add(body);
					} else {
						int caret = body.indexOf('^');
						String dom = caret > 0 ? body.substring(0, caret) : body;
						if (!dom.isEmpty()) blockedDomains.add(dom);
					}
				} else if (trimmed.contains("/")) {
					blockedPathPatterns.add(trimmed);
				} else {
					blockedDomains.add(trimmed);
				}
			}
		}
	}

	private void loadBuiltinFallbackRules() {
		blockedDomains.add("doubleclick.net");
		blockedDomains.add("googlesyndication.com");
		blockedDomains.add("googleadservices.com");
		blockedDomains.add("google-analytics.com");
		blockedDomains.add("googletagmanager.com");
		blockedDomains.add("ads.youtube.com");
		blockedDomains.add("adnxs.com");
		blockedDomains.add("criteo.com");
		blockedDomains.add("taboola.com");
		blockedDomains.add("outbrain.com");
		blockedPathPatterns.add("/pagead/");
		blockedPathPatterns.add("/ptracking");
		blockedPathPatterns.add("/youtubei/v1/log_event");
	}

	public void addListener(ShieldListener listener) {
		listeners.addIfAbsent(listener);
	}

	public void removeListener(ShieldListener listener) {
		listeners.remove(listener);
	}

	private void notifyBlockedIncremented() {
		int current = blockedCount.incrementAndGet();
		for (ShieldListener l : listeners) {
			l.onBlockedCountChanged(current);
		}
	}

	public void recordExternalBlock() {
		notifyBlockedIncremented();
	}

	public ShieldMode getMode() {
		return mode;
	}

	public void setMode(ShieldMode mode) {
		this.mode = mode;
		if (mode != ShieldMode.MESH_SAVER) {
			allowedSingleImages.clear();
		}
	}

	public int getBlockedCount() {
		return blockedCount.get();
	}

	public int getLoadedDomainCount() {
		return blockedDomains.size();
	}

	public void resetBlockedCount() {
		blockedCount.set(0);
		for (ShieldListener l : listeners) {
			l.onBlockedCountChanged(0);
		}
	}

	public String sanitizeUrl(String url) {
		return UrlSanitizer.stripTrackingParams(url);
	}

	public boolean shouldBlockHost(@Nullable String host) {
		if (host == null || host.isEmpty()) return false;
		String lower = host.trim().toLowerCase(Locale.US);
		if ("127.0.0.1".equals(lower) || "localhost".equals(lower)) return false;
		if (isBlockedHost(lower)) {
			notifyBlockedIncremented();
			return true;
		}
		return false;
	}

	public boolean shouldBlockRequest(String url, boolean isMainFrame) {
		return shouldBlockRequest(url, null, isMainFrame);
	}

	public boolean shouldBlockRequest(String url, @Nullable String pageHost, boolean isMainFrame) {
		if (url == null) return false;
		String lower = url.toLowerCase(Locale.US);
		if (lower.startsWith("http://127.0.0.1") || lower.startsWith("http://localhost")
				|| lower.startsWith("about:") || lower.startsWith("data:")) {
			return false;
		}
		String host = extractHost(lower);
		// Block known ad/tracker domains for all subresources, and also block unambiguous ad popups
		if (host != null && isBlockedHost(host)) {
			if (!isMainFrame || isPopupAdHost(host, pageHost)) {
				notifyBlockedIncremented();
				return true;
			}
		}
		if (!isMainFrame) {
			for (String pattern : blockedPathPatterns) {
				if (lower.contains(pattern)) {
					notifyBlockedIncremented();
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isPopupAdHost(String targetHost, @Nullable String pageHost) {
		if (pageHost != null && targetHost.endsWith(pageHost.toLowerCase(Locale.US))) {
			return false;
		}
		return targetHost.contains("doubleclick.") || targetHost.contains("googlesyndication.")
				|| targetHost.contains("googleadservices.") || targetHost.contains("popads.")
				|| targetHost.contains("adsterra.") || targetHost.contains("propellerads.");
	}

	public boolean isBlockedHost(String host) {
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
	public static String extractHost(String url) {
		try {
			URI uri = URI.create(url);
			String h = uri.getHost();
			if (h != null) return h;
		} catch (Exception ignored) {
		}
		int schemeIdx = url.indexOf("://");
		int start = schemeIdx >= 0 ? schemeIdx + 3 : 0;
		int end = url.length();
		for (int i = start; i < url.length(); i++) {
			char c = url.charAt(i);
			if (c == '/' || c == ':' || c == '?' || c == '#') {
				end = i;
				break;
			}
		}
		return end > start ? url.substring(start, end) : null;
	}

	public WebResourceResponse createBlockedResponse(String url, @Nullable String acceptHeader) {
		String lower = url != null ? url.toLowerCase(Locale.US) : "";
		String accept = acceptHeader != null ? acceptHeader.toLowerCase(Locale.US) : "";
		Map<String, String> headers = new HashMap<>();
		headers.put("Access-Control-Allow-Origin", "*");
		headers.put("Cache-Control", "no-store");

		if (accept.contains("image/") || hasImageExtension(lower)) {
			return new WebResourceResponse("image/gif", null, 200, "OK", headers,
					new ByteArrayInputStream(TRANSPARENT_GIF_1X1));
		}
		if (accept.contains("javascript") || lower.contains(".js")) {
			return new WebResourceResponse("application/javascript", "utf-8", 200, "OK", headers,
					new ByteArrayInputStream(new byte[0]));
		}
		if (accept.contains("text/css") || lower.contains(".css")) {
			return new WebResourceResponse("text/css", "utf-8", 200, "OK", headers,
					new ByteArrayInputStream(new byte[0]));
		}
		if (accept.contains("text/html")) {
			byte[] emptyHtml = "<!DOCTYPE html><html><head></head><body></body></html>"
					.getBytes(StandardCharsets.UTF_8);
			return new WebResourceResponse("text/html", "utf-8", 200, "OK", headers,
					new ByteArrayInputStream(emptyHtml));
		}
		return new WebResourceResponse("text/plain", "utf-8", 204, "No Content", headers,
				new ByteArrayInputStream(new byte[0]));
	}

	public void allowSingleImage(String cleanUrl) {
		if (cleanUrl != null && !cleanUrl.isEmpty()) {
			allowedSingleImages.add(stripMeshLoadParam(cleanUrl));
		}
	}

	public boolean shouldDeferImage(String url, boolean isMainFrame, boolean explicitlyAllowed) {
		return shouldDeferImage(url, null, isMainFrame, explicitlyAllowed);
	}

	public boolean shouldDeferImage(String url, @Nullable String acceptHeader,
			boolean isMainFrame, boolean explicitlyAllowed) {
		if (mode != ShieldMode.MESH_SAVER || isMainFrame || explicitlyAllowed || url == null) {
			return false;
		}
		if (url.contains(MESH_LOAD_IMG_PARAM)
				|| allowedSingleImages.contains(stripMeshLoadParam(url))) {
			return false;
		}
		String lower = url.toLowerCase(Locale.US);
		if (lower.endsWith(".ico") || lower.contains("favicon")) {
			return false;
		}
		if (acceptHeader != null && acceptHeader.toLowerCase(Locale.US).startsWith("image/")) {
			return true;
		}
		return hasImageExtension(lower);
	}

	public boolean shouldBlockHeavyMediaInMeshSaver(String url, @Nullable String acceptHeader,
			boolean isMainFrame) {
		if (mode != ShieldMode.MESH_SAVER || isMainFrame || url == null) return false;
		if (url.contains(MESH_LOAD_IMG_PARAM)) return false;
		String path = extractPathLower(url);
		if (path.endsWith(".mp4") || path.endsWith(".webm") || path.endsWith(".mov")
				|| path.endsWith(".avi") || path.endsWith(".mkv")) {
			return true;
		}
		if (acceptHeader != null) {
			String acc = acceptHeader.toLowerCase(Locale.US);
			if (acc.startsWith("video/")) return true;
		}
		return false;
	}

	private static boolean hasImageExtension(String lowerUrl) {
		String path = extractPathLower(lowerUrl);
		return path.endsWith(".jpg") || path.endsWith(".jpeg") || path.endsWith(".png")
				|| path.endsWith(".webp") || path.endsWith(".gif") || path.endsWith(".avif")
				|| lowerUrl.contains("format=webp") || lowerUrl.contains("format=jpg")
				|| lowerUrl.contains("format=png") || lowerUrl.contains("auto=webp");
	}

	private static String extractPathLower(String lowerUrl) {
		int q = lowerUrl.indexOf('?');
		String noQuery = q >= 0 ? lowerUrl.substring(0, q) : lowerUrl;
		int h = noQuery.indexOf('#');
		return h >= 0 ? noQuery.substring(0, h) : noQuery;
	}

	private static String stripMeshLoadParam(String url) {
		int idx = url.indexOf(MESH_LOAD_IMG_PARAM);
		if (idx < 0) return url;
		int start = idx > 0 && (url.charAt(idx - 1) == '?' || url.charAt(idx - 1) == '&')
				? idx - 1 : idx;
		return url.substring(0, start);
	}

	public static byte[] createImagePlaceholderSvgBytes() {
		String svg = "<svg xmlns='http://www.w3.org/2000/svg' width='300' height='130' viewBox='0 0 300 130'>"
				+ "<rect width='300' height='130' rx='10' fill='#10253A' stroke='#00B4D8' stroke-width='2'/>"
				+ "<text x='150' y='56' text-anchor='middle' fill='#00E5A3' font-family='sans-serif' font-weight='bold' font-size='14'>"
				+ "Pulse · Ahorro de Malla</text>"
				+ "<text x='150' y='82' text-anchor='middle' fill='#B8D4E3' font-family='sans-serif' font-size='12'>"
				+ "Toca para cargar imagen</text></svg>";
		return svg.getBytes(StandardCharsets.UTF_8);
	}

	/**
	 * Layer 3 Cosmetic Filtering: Injects CSS rules and a MutationObserver to collapse
	 * empty ad containers, Google AdSense slots, Taboola/Outbrain boxes, and ad iframes.
	 */
	public static String buildCosmeticFilterScript() {
		return "(function(){"
				+ "var css='ins.adsbygoogle,[id^=\"google_ads_\"],[id*=\"google_ads_iframe\"],"
				+ "[id^=\"div-gpt-ad\"],[class*=\"gpt-ad\"],iframe[src*=\"doubleclick\"],"
				+ "iframe[src*=\"googlesyndication\"],iframe[id*=\"google_ads\"],"
				+ ".ad-banner,.ad-slot,.ad-container,.ad-wrapper,.ad-box,.ad-unit,"
				+ ".advertisement,.sponsored-content,[data-ad-slot],[data-ad-client],"
				+ "[data-google-query-id],[id*=\"taboola\"],[class*=\"taboola\"],"
				+ "[id*=\"outbrain\"],[class*=\"outbrain\"],.OUTBRAIN,[id*=\"mgid\"],"
				+ "[class*=\"mgid\"],[class*=\"criteo\"],amp-ad,amp-embed,amp-sticky-ad"
				+ "{display:none!important;height:0!important;min-height:0!important;"
				+ "max-height:0!important;margin:0!important;padding:0!important;"
				+ "overflow:hidden!important;visibility:hidden!important;border:0!important;}';"
				+ "function injectStyle(){"
				+ "  if(document.getElementById('__pulse_cosmetic_css'))return;"
				+ "  var s=document.createElement('style');"
				+ "  s.id='__pulse_cosmetic_css';"
				+ "  s.textContent=css;"
				+ "  (document.head||document.documentElement).appendChild(s);"
				+ "}"
				+ "function sweepAds(){"
				+ "  injectStyle();"
				+ "  var sel='ins.adsbygoogle,[id^=\"google_ads_\"],[id^=\"div-gpt-ad\"],"
				+ "[data-ad-slot],[data-google-query-id],.OUTBRAIN,[id*=\"taboola\"],amp-ad';"
				+ "  document.querySelectorAll(sel).forEach(function(el){"
				+ "    el.style.setProperty('display','none','important');"
				+ "    if(el.parentElement&&el.parentElement.children.length===1"
				+ "       &&el.parentElement.innerText.trim()===''){"
				+ "      el.parentElement.style.setProperty('display','none','important');"
				+ "    }"
				+ "  });"
				+ "}"
				+ "sweepAds();"
				+ "if(!window.__pulseCosmeticObs){"
				+ "  window.__pulseCosmeticObs=new MutationObserver(function(){sweepAds();});"
				+ "  window.__pulseCosmeticObs.observe(document.documentElement,{childList:true,subtree:true});"
				+ "}"
				+ "})();";
	}

	/**
	 * MESH_SAVER Tap-to-Load Script: Allows tapping any deferred image placeholder to load
	 * that specific image on demand, and disables automatic video preload/autoplay.
	 */
	public static String buildMeshSaverTapScript() {
		return "(function(){"
				+ "function bindDeferredImages(){"
				+ "  document.querySelectorAll('img').forEach(function(img){"
				+ "    if(img.dataset.pulseTapBound)return;"
				+ "    img.dataset.pulseTapBound='1';"
				+ "    img.style.cursor='pointer';"
				+ "    if(img.srcset){img.dataset.pulseOrigSrcset=img.srcset;img.removeAttribute('srcset');}"
				+ "    img.addEventListener('click',function(e){"
				+ "      var u=img.currentSrc||img.src||img.getAttribute('data-src');"
				+ "      if(u&&u.indexOf('" + MESH_LOAD_IMG_PARAM + "')===-1){"
				+ "        e.preventDefault();e.stopPropagation();"
				+ "        var sep=u.indexOf('?')>=0?'&':'?';"
				+ "        img.src=u+sep+'" + MESH_LOAD_IMG_PARAM + "';"
				+ "      }"
				+ "    },true);"
				+ "  });"
				+ "  document.querySelectorAll('video').forEach(function(v){"
				+ "    v.autoplay=false;v.preload='none';v.pause();"
				+ "  });"
				+ "}"
				+ "bindDeferredImages();"
				+ "if(!window.__pulseMeshSaverObs){"
				+ "  window.__pulseMeshSaverObs=new MutationObserver(function(){bindDeferredImages();});"
				+ "  window.__pulseMeshSaverObs.observe(document.documentElement,{childList:true,subtree:true});"
				+ "}"
				+ "})();";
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
					.append(escapeHtml(text))
					.append("</").append(el.tagName()).append(">");
		}
		if (body.length() == 0 && doc.body() != null) {
			body.append("<p>").append(escapeHtml(doc.body().text())).append("</p>");
		}
		return "<!DOCTYPE html><html><head><meta charset='utf-8'>"
				+ "<meta http-equiv='Content-Security-Policy' content=\"default-src 'none'; style-src 'unsafe-inline';\">"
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
		return s.replace("&", "&amp;")
				.replace("<", "&lt;")
				.replace(">", "&gt;")
				.replace("\"", "&quot;")
				.replace("'", "&#39;");
	}
}
