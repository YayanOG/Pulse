package org.pulse.mesh.video;

/**
 * Prevents social media feeds (Facebook, Instagram, X/Twitter, TikTok) from
 * preloading or autoplaying videos until the user explicitly taps Play.
 */
public final class PulseSocialVideoGuard {

	private PulseSocialVideoGuard() {
	}

	public static boolean isSocialFeedHost(String host) {
		if (host == null) return false;
		String h = host.toLowerCase();
		return h.contains("facebook.com") || h.contains("fb.com")
				|| h.contains("instagram.com") || h.contains("x.com")
				|| h.contains("twitter.com") || h.contains("tiktok.com");
	}

	public static String buildGuardScript() {
		return "(function(){"
				+ "if(window.__pulseSocialGuard)return;"
				+ "window.__pulseSocialGuard=true;"
				+ "var origPlay=HTMLMediaElement.prototype.play;"
				+ "HTMLMediaElement.prototype.play=function(){"
				+ "  if(!this.dataset.pulseUserApproved){this.pause();return Promise.resolve();}"
				+ "  return origPlay.apply(this,arguments);"
				+ "};"
				+ "function lockVideos(){"
				+ "  document.querySelectorAll('video').forEach(function(v){"
				+ "    v.autoplay=false;v.preload='none';v.removeAttribute('autoplay');"
				+ "    if(!v.dataset.pulseBound){"
				+ "      v.dataset.pulseBound='1';"
				+ "      v.pause();"
				+ "      v.addEventListener('click',function(){v.dataset.pulseUserApproved='1';origPlay.call(v);});"
				+ "    }"
				+ "  });"
				+ "}"
				+ "lockVideos();"
				+ "new MutationObserver(lockVideos).observe(document.documentElement,{childList:true,subtree:true});"
				+ "})();";
	}
}
