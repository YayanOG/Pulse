package org.pulse.mesh;

import android.app.Application;

import org.briarproject.bramble.api.connection.ConnectionManager;
import org.briarproject.bramble.api.connection.ConnectionRegistry;
import org.briarproject.bramble.api.event.EventBus;
import org.briarproject.bramble.api.identity.IdentityManager;
import org.briarproject.bramble.api.lifecycle.LifecycleManager;
import org.briarproject.bramble.api.plugin.PluginManager;
import org.briarproject.bramble.api.contact.ContactManager;
import org.briarproject.bramble.api.crypto.CryptoComponent;
import org.briarproject.briar.api.pulse.PulseCapabilityManager;
import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.net.PulseBatteryManager;
import org.pulse.mesh.net.PulseDtnManager;
import org.pulse.mesh.net.PulseMeshCoordinator;
import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.settings.PulsePreferences;
import org.pulse.mesh.voice.PulseVoiceAudioEngine;

import javax.inject.Singleton;

import dagger.Module;
import dagger.Provides;

/**
 * Dagger module providing Pulse mesh services and registering {@link PulseMeshCoordinator}
 * with Bramble's {@link LifecycleManager} and {@link EventBus}.
 */
@Module
public class PulseMeshModule {

	@Provides
	@Singleton
	PulseVoiceAudioEngine providePulseVoiceAudioEngine(Application app) {
		return new PulseVoiceAudioEngine(app);
	}

	@Provides
	@Singleton
	PulseMeshCoordinator providePulseMeshCoordinator(
			Application app,
			EventBus eventBus,
			LifecycleManager lifecycleManager,
			PulseMultipathRouter router,
			CommunityServerManager communityServerManager,
			PulseDtnManager dtnManager,
			PulseCapabilityManager capabilityManager,
			PulsePreferences pulsePreferences,
			PulseBatteryManager batteryManager,
			PluginManager pluginManager,
			IdentityManager identityManager,
			CryptoComponent crypto,
			ContactManager contactManager,
			ConnectionManager connectionManager,
			ConnectionRegistry connectionRegistry) {
		PulseMeshCoordinator coordinator = new PulseMeshCoordinator(
				app, eventBus, router, communityServerManager, dtnManager,
				capabilityManager, pulsePreferences, batteryManager,
				pluginManager, identityManager, crypto, contactManager,
				connectionManager, connectionRegistry);
		lifecycleManager.registerService(coordinator);
		return coordinator;
	}
}
