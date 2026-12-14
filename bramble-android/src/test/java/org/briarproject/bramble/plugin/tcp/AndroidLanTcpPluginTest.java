package org.briarproject.bramble.plugin.tcp;

import android.app.Application;
import android.net.ConnectivityManager;
import android.net.wifi.WifiManager;

import org.briarproject.bramble.api.plugin.Backoff;
import org.briarproject.bramble.api.plugin.Plugin;
import org.briarproject.bramble.api.plugin.PluginCallback;
import org.briarproject.bramble.api.properties.TransportProperties;
import org.briarproject.bramble.api.settings.Settings;
import org.briarproject.bramble.test.BrambleMockTestCase;
import org.jmock.Expectations;
import org.jmock.imposters.ByteBuddyClassImposteriser;
import org.junit.Test;

import java.util.concurrent.Executor;

import static android.content.Context.CONNECTIVITY_SERVICE;
import static android.content.Context.WIFI_SERVICE;
import static org.briarproject.bramble.api.plugin.Plugin.PREF_PLUGIN_ENABLE;
import static org.briarproject.bramble.api.plugin.Plugin.State.DISABLED;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class AndroidLanTcpPluginTest extends BrambleMockTestCase {

	public AndroidLanTcpPluginTest() {
		context.setImposteriser(ByteBuddyClassImposteriser.INSTANCE);
	}

	@Test
	public void testStartWithoutPermissionDoesNotDisablePersistentPref() {
		Application app = context.mock(Application.class);
		ConnectivityManager cm = context.mock(ConnectivityManager.class);
		WifiManager wifi = context.mock(WifiManager.class);
		Backoff backoff = context.mock(Backoff.class);
		PluginCallback callback = context.mock(PluginCallback.class);

		Settings existing = new Settings();
		existing.putBoolean(PREF_PLUGIN_ENABLE, true);
		TransportProperties localProps = new TransportProperties();

		Executor noopExecutor = r -> {
			// Do not trigger network interface enumeration during this unit test
		};

		context.checking(new Expectations() {{
			oneOf(app).getSystemService(CONNECTIVITY_SERVICE);
			will(returnValue(cm));
			oneOf(app).getSystemService(WIFI_SERVICE);
			will(returnValue(wifi));
			oneOf(callback).getLocalProperties();
			will(returnValue(localProps));
			oneOf(callback).mergeLocalProperties(with(any(TransportProperties.class)));
			oneOf(callback).getSettings();
			will(returnValue(existing));
			// Crucial [P2-05] assertion: mergeSettings must NOT be called to overwrite PREF_PLUGIN_ENABLE
			never(callback).mergeSettings(with(any(Settings.class)));
			allowing(callback).pluginStateChanged(with(any(Plugin.State.class)));
		}});

		AndroidLanTcpPlugin plugin = new AndroidLanTcpPlugin(
				noopExecutor, noopExecutor, app, backoff, callback,
				1000L, 1000, 1000) {
			@Override
			protected boolean isNetworkAccessible() {
				return false;
			}
		};

		plugin.start();

		assertTrue("PREF_PLUGIN_ENABLE must remain true in settings",
				existing.getBoolean(PREF_PLUGIN_ENABLE, false));
		assertEquals("Runtime state must be DISABLED until permission is granted",
				DISABLED, plugin.getState());
	}
}
