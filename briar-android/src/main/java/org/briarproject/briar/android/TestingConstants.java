package org.briarproject.briar.android;

import org.briarproject.briar.BuildConfig;

import static java.util.concurrent.TimeUnit.DAYS;
import static org.briarproject.briar.BuildConfig.BuildTimestamp;

public interface TestingConstants {

	/**
	 * Whether this is a debug build.
	 */
	boolean IS_DEBUG_BUILD = BuildConfig.DEBUG;

	/**
	 * Screenshots are controlled dynamically by {@link org.pulse.mesh.security.ScreenshotSecurityManager}
	 * and default to false in Pulse.
	 */
	boolean PREVENT_SCREENSHOTS = false;

	/**
	 * Debug builds expire after 90 days.
	 */
	long EXPIRY_DATE = IS_DEBUG_BUILD ?
			BuildTimestamp + DAYS.toMillis(90) : Long.MAX_VALUE;
}
