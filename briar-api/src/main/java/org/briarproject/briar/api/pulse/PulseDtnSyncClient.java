package org.briarproject.briar.api.pulse;

import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.sync.ClientId;
import org.briarproject.nullsafety.NotNullByDefault;

@NotNullByDefault
public interface PulseDtnSyncClient {

	ClientId CLIENT_ID = new ClientId("org.pulse.mesh.dtn");
	int MAJOR_VERSION = 1;
	int MINOR_VERSION = 0;

	interface DtnBundleListener {
		void onDtnBundleReceived(ContactId fromContact, byte[] bundlePayload);
	}

	void setBundleListener(DtnBundleListener listener);

	void broadcastDtnBundle(byte[] bundlePayload);
}
