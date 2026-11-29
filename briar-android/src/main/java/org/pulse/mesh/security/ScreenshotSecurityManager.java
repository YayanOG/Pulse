package org.pulse.mesh.security;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.view.Window;

import java.lang.ref.WeakReference;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

import static android.view.WindowManager.LayoutParams.FLAG_SECURE;

/**
 * Dynamically controls {@link android.view.WindowManager.LayoutParams#FLAG_SECURE}
 * across all Pulse activities without requiring an app restart.
 * Disabled by default for usability and testing.
 */
@Singleton
public class ScreenshotSecurityManager implements Application.ActivityLifecycleCallbacks {

	public static final String PREF_BLOCK_SCREENSHOTS = "pref_key_block_screenshots";
	private static volatile ScreenshotSecurityManager instance;

	private final SharedPreferences prefs;
	private final AtomicBoolean blockScreenshots = new AtomicBoolean(false);
	private final List<WeakReference<Activity>> liveActivities = new LinkedList<>();
	private final Handler mainHandler = new Handler(Looper.getMainLooper());

	@Inject
	public ScreenshotSecurityManager(Application application) {
		this.prefs = PreferenceManager.getDefaultSharedPreferences(application);
		this.blockScreenshots.set(prefs.getBoolean(PREF_BLOCK_SCREENSHOTS, false));
		instance = this;
	}

	public static void applyToActivity(Activity activity) {
		ScreenshotSecurityManager mgr = instance;
		boolean block;
		if (mgr != null) {
			block = mgr.isBlockScreenshotsEnabled();
		} else {
			Context appCtx = activity.getApplicationContext();
			block = PreferenceManager.getDefaultSharedPreferences(appCtx)
					.getBoolean(PREF_BLOCK_SCREENSHOTS, false);
		}
		applyFlagToWindow(activity.getWindow(), block);
	}

	public boolean isBlockScreenshotsEnabled() {
		return blockScreenshots.get();
	}

	public void setBlockScreenshots(boolean enabled) {
		blockScreenshots.set(enabled);
		prefs.edit().putBoolean(PREF_BLOCK_SCREENSHOTS, enabled).apply();
		mainHandler.post(() -> {
			synchronized (liveActivities) {
				Iterator<WeakReference<Activity>> it = liveActivities.iterator();
				while (it.hasNext()) {
					Activity a = it.next().get();
					if (a == null || a.isFinishing() || a.isDestroyed()) {
						it.remove();
					} else {
						applyFlagToWindow(a.getWindow(), enabled);
					}
				}
			}
		});
	}

	private static void applyFlagToWindow(@Nullable Window window, boolean block) {
		if (window == null) return;
		if (block) {
			window.addFlags(FLAG_SECURE);
		} else {
			window.clearFlags(FLAG_SECURE);
		}
	}

	private void track(Activity activity) {
		synchronized (liveActivities) {
			Iterator<WeakReference<Activity>> it = liveActivities.iterator();
			boolean alreadyTracked = false;
			while (it.hasNext()) {
				Activity existing = it.next().get();
				if (existing == null || existing.isFinishing() || existing.isDestroyed()) {
					it.remove();
				} else if (existing == activity) {
					alreadyTracked = true;
				}
			}
			if (!alreadyTracked) {
				liveActivities.add(new WeakReference<>(activity));
			}
		}
	}

	@Override
	public void onActivityCreated(Activity activity, @Nullable Bundle savedInstanceState) {
		track(activity);
		applyFlagToWindow(activity.getWindow(), blockScreenshots.get());
	}

	@Override
	public void onActivityStarted(Activity activity) {
		track(activity);
	}

	@Override
	public void onActivityResumed(Activity activity) {
		applyFlagToWindow(activity.getWindow(), blockScreenshots.get());
	}

	@Override
	public void onActivityPaused(Activity activity) {
	}

	@Override
	public void onActivityStopped(Activity activity) {
	}

	@Override
	public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
	}

	@Override
	public void onActivityDestroyed(Activity activity) {
		synchronized (liveActivities) {
			Iterator<WeakReference<Activity>> it = liveActivities.iterator();
			while (it.hasNext()) {
				Activity existing = it.next().get();
				if (existing == null || existing == activity) {
					it.remove();
				}
			}
		}
	}
}
