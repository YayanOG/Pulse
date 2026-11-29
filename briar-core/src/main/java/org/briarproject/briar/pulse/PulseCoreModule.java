package org.briarproject.briar.pulse;

import org.briarproject.bramble.api.contact.ContactManager;
import org.briarproject.bramble.api.lifecycle.LifecycleManager;
import org.briarproject.bramble.api.sync.validation.ValidationManager;
import org.briarproject.bramble.api.versioning.ClientVersioningManager;
import org.briarproject.briar.api.pulse.PulseCapabilityManager;
import org.briarproject.briar.api.pulse.PulseDtnSyncClient;

import javax.inject.Inject;
import javax.inject.Singleton;

import dagger.Module;
import dagger.Provides;

@Module
public class PulseCoreModule {

	public static class EagerSingletons {
		@Inject
		PulseCapabilityManager pulseCapabilityManager;
		@Inject
		PulseDtnSyncClient pulseDtnSyncClient;
	}

	@Provides
	@Singleton
	PulseCapabilityManager providePulseCapabilityManager(
			LifecycleManager lifecycleManager,
			ContactManager contactManager,
			ValidationManager validationManager,
			ClientVersioningManager clientVersioningManager,
			PulseCapabilityManagerImpl impl) {
		lifecycleManager.registerOpenDatabaseHook(impl);
		contactManager.registerContactHook(impl);
		validationManager.registerMessageValidator(
				PulseCapabilityManager.CLIENT_ID,
				PulseCapabilityManager.MAJOR_VERSION, impl);
		validationManager.registerIncomingMessageHook(
				PulseCapabilityManager.CLIENT_ID,
				PulseCapabilityManager.MAJOR_VERSION, impl);
		clientVersioningManager.registerClient(
				PulseCapabilityManager.CLIENT_ID,
				PulseCapabilityManager.MAJOR_VERSION,
				PulseCapabilityManager.MINOR_VERSION, impl);
		return impl;
	}

	@Provides
	@Singleton
	PulseDtnSyncClient providePulseDtnSyncClient(
			LifecycleManager lifecycleManager,
			ContactManager contactManager,
			ValidationManager validationManager,
			ClientVersioningManager clientVersioningManager,
			PulseDtnSyncClientImpl impl) {
		lifecycleManager.registerOpenDatabaseHook(impl);
		contactManager.registerContactHook(impl);
		validationManager.registerMessageValidator(
				PulseDtnSyncClient.CLIENT_ID,
				PulseDtnSyncClient.MAJOR_VERSION, impl);
		validationManager.registerIncomingMessageHook(
				PulseDtnSyncClient.CLIENT_ID,
				PulseDtnSyncClient.MAJOR_VERSION, impl);
		clientVersioningManager.registerClient(
				PulseDtnSyncClient.CLIENT_ID,
				PulseDtnSyncClient.MAJOR_VERSION,
				PulseDtnSyncClient.MINOR_VERSION, impl);
		return impl;
	}
}
