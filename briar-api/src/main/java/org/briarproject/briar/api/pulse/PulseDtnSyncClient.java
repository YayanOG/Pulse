package org.briarproject.briar.api.pulse;

import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.sync.ClientId;
import org.briarproject.nullsafety.NotNullByDefault;

import javax.annotation.Nullable;

@NotNullByDefault
public interface PulseDtnSyncClient {

	ClientId CLIENT_ID = new ClientId("org.pulse.mesh.dtn");
	int MAJOR_VERSION = 1;
	int MINOR_VERSION = 0;

	int MAX_SINGLE_BRAMBLE_DTN_BYTES = 24 * 1024;
	int MAX_TOTAL_DTN_PAYLOAD_BYTES = 512 * 1024;

	interface DtnBundleListener {
		void onDtnBundleReceived(ContactId fromContact, byte[] bundlePayload);
	}

	interface DtnDiagnosticListener {
		void onDtnDiagnosticEvent(String category, String message);
	}

	void setBundleListener(DtnBundleListener listener);

	void setDiagnosticListener(@Nullable DtnDiagnosticListener listener);

	void broadcastDtnBundle(@Nullable byte[] bundlePayload);
}
