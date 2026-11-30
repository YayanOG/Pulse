package org.briarproject.briar.api.pulse;

import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.event.Event;
import org.briarproject.bramble.api.sync.GroupId;
import org.briarproject.nullsafety.NotNullByDefault;

import javax.annotation.Nullable;
import javax.annotation.concurrent.Immutable;

@Immutable
@NotNullByDefault
public class PulseVoiceEvent extends Event {

	public static final int KIND_SIGNAL = 1;
	public static final int KIND_VOICE_BURST = 2;

	private final int kind;
	private final ContactId senderContactId;
	private final GroupId sessionGroupId;
	private final int signalType;
	private final String targetAuthorIdHex;
	private final int extraInt;
	private final long timestamp;
	private final int codecId;
	private final int bitrateKbps;
	private final int sampleRate;
	private final int durationMs;
	private final byte[] opusPayload;

	public static PulseVoiceEvent signal(
			ContactId senderContactId,
			GroupId sessionGroupId,
			int signalType,
			String targetAuthorIdHex,
			int extraInt,
			long timestamp) {
		return new PulseVoiceEvent(KIND_SIGNAL, senderContactId, sessionGroupId,
				signalType, targetAuthorIdHex, extraInt, timestamp,
				0, 0, 0, 0, new byte[0]);
	}

	public static PulseVoiceEvent burst(
			ContactId senderContactId,
			GroupId sessionGroupId,
			int codecId,
			int bitrateKbps,
			int sampleRate,
			int durationMs,
			byte[] opusPayload,
			long timestamp) {
		return new PulseVoiceEvent(KIND_VOICE_BURST, senderContactId, sessionGroupId,
				0, "", 0, timestamp,
				codecId, bitrateKbps, sampleRate, durationMs, opusPayload);
	}

	private PulseVoiceEvent(
			int kind,
			ContactId senderContactId,
			GroupId sessionGroupId,
			int signalType,
			@Nullable String targetAuthorIdHex,
			int extraInt,
			long timestamp,
			int codecId,
			int bitrateKbps,
			int sampleRate,
			int durationMs,
			byte[] opusPayload) {
		this.kind = kind;
		this.senderContactId = senderContactId;
		this.sessionGroupId = sessionGroupId;
		this.signalType = signalType;
		this.targetAuthorIdHex = targetAuthorIdHex == null ? "" : targetAuthorIdHex;
		this.extraInt = extraInt;
		this.timestamp = timestamp;
		this.codecId = codecId;
		this.bitrateKbps = bitrateKbps;
		this.sampleRate = sampleRate;
		this.durationMs = durationMs;
		this.opusPayload = opusPayload;
	}

	public int getKind() {
		return kind;
	}

	public ContactId getSenderContactId() {
		return senderContactId;
	}

	public GroupId getSessionGroupId() {
		return sessionGroupId;
	}

	public int getSignalType() {
		return signalType;
	}

	public String getTargetAuthorIdHex() {
		return targetAuthorIdHex;
	}

	public int getExtraInt() {
		return extraInt;
	}

	public long getTimestamp() {
		return timestamp;
	}

	public int getCodecId() {
		return codecId;
	}

	public int getBitrateKbps() {
		return bitrateKbps;
	}

	public int getSampleRate() {
		return sampleRate;
	}

	public int getDurationMs() {
		return durationMs;
	}

	public byte[] getOpusPayload() {
		return opusPayload;
	}
}
