package org.briarproject.briar.pulse;

import org.briarproject.bramble.api.cleanup.CleanupManager;
import org.briarproject.bramble.api.contact.ContactManager;
import org.briarproject.bramble.api.lifecycle.LifecycleManager;
import org.briarproject.bramble.api.sync.validation.ValidationManager;
import org.briarproject.bramble.api.versioning.ClientVersioningManager;
import org.briarproject.briar.api.pulse.PulseCapabilityManager;
import org.briarproject.briar.api.pulse.PulseDtnSyncClient;
import org.briarproject.briar.api.pulse.PulseMediaManager;
import org.briarproject.briar.api.pulse.PulseVoiceSyncClient;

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
		@Inject
		PulseMediaManager pulseMediaManager;
		@Inject
		PulseVoiceSyncClient pulseVoiceSyncClient;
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
			CleanupManager cleanupManager,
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
		cleanupManager.registerCleanupHook(
				PulseDtnSyncClient.CLIENT_ID,
				PulseDtnSyncClient.MAJOR_VERSION, impl);
		return impl;
	}

	@Provides
	@Singleton
	PulseMediaManager providePulseMediaManager(
			LifecycleManager lifecycleManager,
			ContactManager contactManager,
			ValidationManager validationManager,
			ClientVersioningManager clientVersioningManager,
			CleanupManager cleanupManager,
			PulseMediaManagerImpl impl) {
		lifecycleManager.registerOpenDatabaseHook(impl);
		contactManager.registerContactHook(impl);
		validationManager.registerMessageValidator(
				PulseMediaManager.CLIENT_ID,
				PulseMediaManager.MAJOR_VERSION, impl);
		validationManager.registerIncomingMessageHook(
				PulseMediaManager.CLIENT_ID,
				PulseMediaManager.MAJOR_VERSION, impl);
		clientVersioningManager.registerClient(
				PulseMediaManager.CLIENT_ID,
				PulseMediaManager.MAJOR_VERSION,
				PulseMediaManager.MINOR_VERSION, impl);
		cleanupManager.registerCleanupHook(
				PulseMediaManager.CLIENT_ID,
				PulseMediaManager.MAJOR_VERSION, impl);
		return impl;
	}

	@Provides
	@Singleton
	PulseVoiceSyncClient providePulseVoiceSyncClient(
			LifecycleManager lifecycleManager,
			ContactManager contactManager,
			ValidationManager validationManager,
			ClientVersioningManager clientVersioningManager,
			PulseVoiceSyncClientImpl impl) {
		lifecycleManager.registerOpenDatabaseHook(impl);
		contactManager.registerContactHook(impl);
		validationManager.registerMessageValidator(
				PulseVoiceSyncClient.CLIENT_ID,
				PulseVoiceSyncClient.MAJOR_VERSION, impl);
		validationManager.registerIncomingMessageHook(
				PulseVoiceSyncClient.CLIENT_ID,
				PulseVoiceSyncClient.MAJOR_VERSION, impl);
		clientVersioningManager.registerClient(
				PulseVoiceSyncClient.CLIENT_ID,
				PulseVoiceSyncClient.MAJOR_VERSION,
				PulseVoiceSyncClient.MINOR_VERSION, impl);
		return impl;
	}
}
