package org.pulse.mesh.voice;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.annotation.Nullable;

/**
 * Deterministic, thread-safe Floor Control state machine for Pulse Managed Group Voice Calls.
 * Ensures only a single speaker transmits at a time so half-duplex Bluetooth is never saturated,
 * maintains a fair FIFO speaker queue, auto-expires stalled leases (45s), and supports group
 * creator moderation (revoke turn, mute participant, mute all).
 */
public class PulseGroupFloorController {

	public static final long MAX_TURN_LEASE_MS = 45_000L;

	public static final class Participant {
		public final String authorId;
		public final String displayName;
		public boolean muted;
		public boolean adminMuted;
		public long joinedAtMs;
		public long lastHeartbeatMs;

		public Participant(String authorId, String displayName, long nowMs) {
			this.authorId = authorId;
			this.displayName = displayName;
			this.joinedAtMs = nowMs;
			this.lastHeartbeatMs = nowMs;
		}
	}

	private final String groupIdHex;
	private final String localAuthorId;
	private final String creatorAuthorId;
	private final Map<String, Participant> participants = new LinkedHashMap<>();
	private final Deque<String> floorQueue = new ArrayDeque<>();
	@Nullable
	private String currentSpeakerId = null;
	private long floorLeaseExpiresAtMs = 0L;

	public PulseGroupFloorController(String groupIdHex, String localAuthorId, String creatorAuthorId) {
		this.groupIdHex = groupIdHex;
		this.localAuthorId = localAuthorId;
		this.creatorAuthorId = creatorAuthorId;
	}

	public synchronized boolean isAdmin(String authorId) {
		return creatorAuthorId.equals(authorId);
	}

	public synchronized boolean isLocalAdmin() {
		return isAdmin(localAuthorId);
	}

	public synchronized void join(String authorId, String displayName, long nowMs) {
		Participant p = participants.get(authorId);
		if (p == null) {
			participants.put(authorId, new Participant(authorId, displayName, nowMs));
		} else {
			p.lastHeartbeatMs = nowMs;
		}
	}

	public synchronized void leave(String authorId, long nowMs) {
		participants.remove(authorId);
		floorQueue.remove(authorId);
		if (authorId.equals(currentSpeakerId)) {
			currentSpeakerId = null;
			floorLeaseExpiresAtMs = 0L;
			advanceQueueLocked(nowMs);
		}
	}

	/**
	 * Requests the speaking floor. Returns true if immediately granted, false if queued or denied.
	 */
	public synchronized boolean requestFloor(String authorId, long nowMs) {
		tick(nowMs);
		Participant p = participants.get(authorId);
		if (p == null) {
			join(authorId, authorId, nowMs);
			p = participants.get(authorId);
		}
		if (p.adminMuted) {
			return false;
		}
		if (currentSpeakerId == null) {
			currentSpeakerId = authorId;
			floorLeaseExpiresAtMs = nowMs + MAX_TURN_LEASE_MS;
			floorQueue.remove(authorId);
			return true;
		}
		if (currentSpeakerId.equals(authorId)) {
			floorLeaseExpiresAtMs = nowMs + MAX_TURN_LEASE_MS;
			return true;
		}
		if (!floorQueue.contains(authorId)) {
			floorQueue.addLast(authorId);
		}
		return false;
	}

	public synchronized void releaseFloor(String authorId, long nowMs) {
		floorQueue.remove(authorId);
		if (authorId.equals(currentSpeakerId)) {
			currentSpeakerId = null;
			floorLeaseExpiresAtMs = 0L;
			advanceQueueLocked(nowMs);
		}
	}

	public synchronized boolean adminRevokeFloor(String actorId, long nowMs) {
		if (!isAdmin(actorId)) return false;
		currentSpeakerId = null;
		floorLeaseExpiresAtMs = 0L;
		advanceQueueLocked(nowMs);
		return true;
	}

	public synchronized boolean adminSetMuted(String actorId, String targetId, boolean muted, long nowMs) {
		if (!isAdmin(actorId)) return false;
		Participant p = participants.get(targetId);
		if (p == null) return false;
		p.adminMuted = muted;
		p.muted = muted;
		if (muted) {
			floorQueue.remove(targetId);
			if (targetId.equals(currentSpeakerId)) {
				currentSpeakerId = null;
				floorLeaseExpiresAtMs = 0L;
				advanceQueueLocked(nowMs);
			}
		}
		return true;
	}

	public synchronized boolean adminMuteAll(String actorId, long nowMs) {
		if (!isAdmin(actorId)) return false;
		for (Participant p : participants.values()) {
			if (!p.authorId.equals(actorId)) {
				p.adminMuted = true;
				p.muted = true;
			}
		}
		floorQueue.clear();
		if (currentSpeakerId != null && !currentSpeakerId.equals(actorId)) {
			currentSpeakerId = null;
			floorLeaseExpiresAtMs = 0L;
		}
		return true;
	}

	public synchronized void setSelfMuted(String authorId, boolean muted, long nowMs) {
		Participant p = participants.get(authorId);
		if (p != null) {
			p.muted = muted || p.adminMuted;
			if (p.muted && authorId.equals(currentSpeakerId)) {
				releaseFloor(authorId, nowMs);
			}
		}
	}

	public synchronized void tick(long nowMs) {
		if (currentSpeakerId != null && nowMs >= floorLeaseExpiresAtMs) {
			currentSpeakerId = null;
			floorLeaseExpiresAtMs = 0L;
			advanceQueueLocked(nowMs);
		}
	}

	private void advanceQueueLocked(long nowMs) {
		while (!floorQueue.isEmpty()) {
			String next = floorQueue.pollFirst();
			Participant p = participants.get(next);
			if (p != null && !p.adminMuted && !p.muted) {
				currentSpeakerId = next;
				floorLeaseExpiresAtMs = nowMs + MAX_TURN_LEASE_MS;
				return;
			}
		}
	}

	@Nullable
	public synchronized String getCurrentSpeakerId() {
		return currentSpeakerId;
	}

	@Nullable
	public synchronized String getCurrentSpeakerName() {
		if (currentSpeakerId == null) return null;
		Participant p = participants.get(currentSpeakerId);
		return p != null ? p.displayName : currentSpeakerId;
	}

	public synchronized int getQueueSize() {
		return floorQueue.size();
	}

	public synchronized boolean isQueued(String authorId) {
		return floorQueue.contains(authorId);
	}

	public synchronized List<Participant> getParticipants() {
		return Collections.unmodifiableList(new ArrayList<>(participants.values()));
	}

	public String getGroupIdHex() {
		return groupIdHex;
	}
}
