package org.pulse.mesh.browser;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Strips known cross-site tracking query parameters locally before any request
 * leaves the client over the mesh.
 */
public final class UrlSanitizer {

	private static final Set<String> TRACKING_PARAMS = new HashSet<>(Arrays.asList(
			"fbclid", "gclid", "dclid", "msclkid", "twclid", "igshid",
			"mc_cid", "mc_eid", "_hsenc", "_hsmi", "yclid", "wickedid",
			"oly_anon_id", "oly_enc_id", "vero_id", "spm", "si", "feature"
	));

	private UrlSanitizer() {
	}

	public static String stripTrackingParams(String rawUrl) {
		if (rawUrl == null || rawUrl.isEmpty()) return rawUrl;
		int qIdx = rawUrl.indexOf('?');
		if (qIdx < 0 || qIdx == rawUrl.length() - 1) return rawUrl;

		int fragIdx = rawUrl.indexOf('#', qIdx);
		String base = rawUrl.substring(0, qIdx);
		String query = fragIdx >= 0
				? rawUrl.substring(qIdx + 1, fragIdx)
				: rawUrl.substring(qIdx + 1);
		String fragment = fragIdx >= 0 ? rawUrl.substring(fragIdx) : "";

		String[] pairs = query.split("&");
		StringBuilder kept = new StringBuilder();
		for (String pair : pairs) {
			if (pair.isEmpty()) continue;
			int eq = pair.indexOf('=');
			String key = (eq >= 0 ? pair.substring(0, eq) : pair).toLowerCase();
			if (key.startsWith("utm_") || TRACKING_PARAMS.contains(key)) {
				continue;
			}
			if (kept.length() > 0) kept.append('&');
			kept.append(pair);
		}
		if (kept.length() == 0) {
			return base + fragment;
		}
		return base + "?" + kept + fragment;
	}
}
