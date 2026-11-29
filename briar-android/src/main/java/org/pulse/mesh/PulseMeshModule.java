package org.pulse.mesh;

import android.app.Application;

import org.briarproject.bramble.api.lifecycle.LifecycleManager;
import org.briarproject.briar.api.pulse.PulseCapabilityManager;
import org.pulse.mesh.community.CommunityServerManager;
import org.pulse.mesh.net.PulseDtnManager;
import org.pulse.mesh.net.PulseMeshCoordinator;
import org.pulse.mesh.net.PulseMultipathRouter;

import javax.inject.Singleton;

import dagger.Module;
import dagger.Provides;

/**
 * Dagger module providing Pulse mesh services and registering {@link PulseMeshCoordinator}
 * with Bramble's {@link LifecycleManager}.
 */
@Module
public class PulseMeshModule {

	@Provides
	@Singleton
	PulseMeshCoordinator providePulseMeshCoordinator(
			Application app,
			LifecycleManager lifecycleManager,
			PulseMultipathRouter router,
			CommunityServerManager communityServerManager,
			PulseDtnManager dtnManager,
			PulseCapabilityManager capabilityManager) {
		PulseMeshCoordinator coordinator = new PulseMeshCoordinator(
				app, router, communityServerManager, dtnManager, capabilityManager);
		lifecycleManager.registerService(coordinator);
		return coordinator;
	}
}
