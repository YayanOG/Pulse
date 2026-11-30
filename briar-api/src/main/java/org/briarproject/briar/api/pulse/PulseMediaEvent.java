package org.briarproject.briar.api.pulse;

import org.briarproject.bramble.api.event.Event;
import org.briarproject.nullsafety.NotNullByDefault;

import javax.annotation.concurrent.Immutable;

@Immutable
@NotNullByDefault
public class PulseMediaEvent extends Event {

	private final PulseMediaItem item;

	public PulseMediaEvent(PulseMediaItem item) {
		this.item = item;
	}

	public PulseMediaItem getItem() {
		return item;
	}
}
