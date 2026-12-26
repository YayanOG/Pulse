package org.briarproject.bramble.api.plugin.event;

import org.briarproject.bramble.api.event.Event;
import org.briarproject.bramble.api.plugin.TransportId;
import org.briarproject.nullsafety.NotNullByDefault;

import javax.annotation.concurrent.Immutable;

/**
 * Event requesting {@code Poller} to poll the specified transport immediately
 * (e.g., when a PulseMesh peer connects or an offline message is queued).
 */
@Immutable
@NotNullByDefault
public class TransportPollRequestedEvent extends Event {

	private final TransportId transportId;

	public TransportPollRequestedEvent(TransportId transportId) {
		this.transportId = transportId;
	}

	public TransportId getTransportId() {
		return transportId;
	}
}
