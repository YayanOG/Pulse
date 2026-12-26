package org.briarproject.briar.api.pulse;

import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.sync.ClientId;
import org.briarproject.bramble.api.sync.GroupId;
import org.briarproject.nullsafety.NotNullByDefault;

import java.util.Collection;

@NotNullByDefault
public interface PulseVoiceSyncClient {

	ClientId CLIENT_ID = new ClientId("org.pulse.mesh.voice");
	int MAJOR_VERSION = 1;
	int MINOR_VERSION = 0;

	int MAX_BURST_BYTES = 24 * 1024;

	int SIGNAL_PTT_START = 1;
	int SIGNAL_PTT_STOP = 2;
	int SIGNAL_FLOOR_REQUEST = 3;
	int SIGNAL_FLOOR_GRANT = 4;
	int SIGNAL_FLOOR_RELEASE = 5;
	int SIGNAL_FLOOR_REVOKE = 6;
	int SIGNAL_PARTICIPANT_JOIN = 7;
	int SIGNAL_PARTICIPANT_LEAVE = 8;
	int SIGNAL_ADMIN_MUTE = 9;
	int SIGNAL_ADMIN_UNMUTE = 10;
	int SIGNAL_HEARTBEAT = 11;

	// Full-duplex live call signaling (1:1 & group)
	int SIGNAL_CALL_OFFER = 20;
	int SIGNAL_CALL_RINGING = 21;
	int SIGNAL_CALL_ANSWER = 22;
	int SIGNAL_CALL_REJECT = 23;
	int SIGNAL_CALL_END = 24;
	int SIGNAL_GROUP_CALL_JOIN = 25;
	int SIGNAL_GROUP_CALL_LEAVE = 26;
	int SIGNAL_GROUP_CALL_BURST = 27;
	int SIGNAL_CALL_KEEPALIVE = 28;

	boolean isVoiceSupportedForContact(ContactId contactId);

	void sendSignal(
			Collection<ContactId> recipients,
			GroupId sessionGroupId,
			int signalType,
			String targetAuthorIdHex,
			int extraInt);

	void sendVoiceBurst(
			Collection<ContactId> recipients,
			GroupId sessionGroupId,
			int codecId,
			int bitrateKbps,
			int sampleRate,
			int durationMs,
			byte[] opusFramedBytes);
}
