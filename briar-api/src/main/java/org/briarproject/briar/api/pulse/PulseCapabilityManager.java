package org.briarproject.briar.api.pulse;

import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.sync.ClientId;
import org.briarproject.nullsafety.NotNullByDefault;

import java.util.Map;

import javax.annotation.Nullable;

@NotNullByDefault
public interface PulseCapabilityManager {

	ClientId CLIENT_ID = new ClientId("org.pulse.mesh.capabilities");
	int MAJOR_VERSION = 1;
	int MINOR_VERSION = 0;

	void updateLocalCapabilities(PulsePeerCapabilities capabilities);

	PulsePeerCapabilities getLocalCapabilities();

	@Nullable
	PulsePeerCapabilities getContactCapabilities(ContactId contactId);

	Map<ContactId, PulsePeerCapabilities> getAllContactCapabilities();

	boolean isPulseContact(ContactId contactId);
}
