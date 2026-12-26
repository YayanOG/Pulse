package org.pulse.mesh.voice;

import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import org.briarproject.bramble.api.contact.Contact;
import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.contact.ContactManager;
import org.briarproject.bramble.api.event.Event;
import org.briarproject.bramble.api.event.EventBus;
import org.briarproject.bramble.api.event.EventListener;
import org.briarproject.bramble.api.identity.IdentityManager;
import org.briarproject.bramble.api.sync.GroupId;
import org.briarproject.briar.R;
import org.briarproject.briar.android.BriarService;
import org.briarproject.briar.api.messaging.MessagingManager;
import org.briarproject.briar.api.privategroup.GroupMember;
import org.briarproject.briar.api.privategroup.PrivateGroup;
import org.briarproject.briar.api.privategroup.PrivateGroupManager;
import org.briarproject.briar.api.pulse.PulseVoiceEvent;
import org.briarproject.briar.api.pulse.PulseVoiceSyncClient;
import org.pulse.mesh.diagnostics.PulseDiagnosticsStore;
import org.pulse.mesh.net.PulseBatteryManager;
import org.pulse.mesh.net.PulseMeshCoordinator;
import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.net.PulsePeerNode;
import org.pulse.mesh.net.PulseTunnelProtocol;
import org.pulse.mesh.settings.PulsePreferences;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

import androidx.core.app.NotificationCompat;

/**
 * Coordinates 1:1 & Group Walkie-Talkie (PTT) AND Full-Duplex Live Calls (1:1 & Group mixer).
 * Streams real-time 20ms Opus frames over direct Pulse Mesh links (Bluetooth Classic EDR,
 * BLE L2CAP, Wi-Fi LAN / Wi-Fi Direct) AND falls back cleanly to Bramble {@link PulseVoiceSyncClient}
 * micro-bursts over Bluetooth Bramble, LAN, or Tor with zero artificial network blocking.
 */
@Singleton
public class PulseVoiceSessionManager implements EventListener, PulseMeshCoordinator.MeshFrameListener {

	private static final String TAG = "PulseVoice";
	private static final String LIVE_CALL_CHANNEL_ID = "pulse_live_call_channel";
	private static final int LIVE_CALL_NOTIFICATION_ID = 9042;
	static final long STALE_BRAMBLE_EVENT_MS = 120_000L;
	private static final long CALL_RING_TIMEOUT_MS = 45_000L;
	private static final long PARTICIPANT_PRUNE_MS = 20_000L;
	private static final int MAX_DEDUP_CACHE_ENTRIES = 512;
	private static final long LIVE_DEDUP_WINDOW_MS = 5_000L;
	private static final int MAX_GROUP_SIGNAL_DEDUP_ENTRIES = 256;
	private static final long GROUP_SIGNAL_DEDUP_WINDOW_MS = 5_000L;
	private static final long IMMEDIATE_SIGNAL_COOLDOWN_MS = 500L;
	private static final int GROUP_STAR_RELAY_TTL = 1;

	public enum CallMode {
		NONE,
		WALKIE_TALKIE,
		LIVE_1TO1,
		LIVE_GROUP
	}

	public enum CallState {
		IDLE,
		RINGING_OUTGOING,
		RINGING_INCOMING,
		ACTIVE
	}

	public static final class LiveParticipant {
		public final String authorHex;
		public String displayName;
		public boolean muted;
		public boolean speaking;
		public long lastSeenMs;

		LiveParticipant(String authorHex, String displayName, long nowMs) {
			this.authorHex = authorHex;
			this.displayName = displayName;
			this.lastSeenMs = nowMs;
		}
	}

	public interface VoiceUiListener {
		void onVoiceStateChanged();
	}

	private final Application app;
	private final PulseVoiceAudioEngine audioEngine;
	private final PulseVoiceSyncClient voiceSyncClient;
	private final PulseMeshCoordinator meshCoordinator;
	private final PulseMultipathRouter router;
	private final PulseBatteryManager batteryManager;
	private final PulsePreferences pulsePreferences;
	private final IdentityManager identityManager;
	private final ContactManager contactManager;
	private final MessagingManager messagingManager;
	private final PrivateGroupManager privateGroupManager;

	private final CopyOnWriteArrayList<VoiceUiListener> listeners = new CopyOnWriteArrayList<>();
	private final Map<String, PulseGroupFloorController> groupControllers = new ConcurrentHashMap<>();
	private final Map<String, LiveParticipant> liveParticipants = new ConcurrentHashMap<>();
	private final Map<String, Long> remoteActiveGroupCalls = new ConcurrentHashMap<>();
	private final Map<String, Long> endedCallSessionIds = Collections.synchronizedMap(
			new LinkedHashMap<String, Long>(64, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
					return size() > 128;
				}
			});
	private final Map<String, Long> livePacketDedupCache = Collections.synchronizedMap(
			new LinkedHashMap<String, Long>(MAX_DEDUP_CACHE_ENTRIES, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
					return size() > MAX_DEDUP_CACHE_ENTRIES;
				}
			});
	private final Map<String, Long> groupSignalDedupCache = Collections.synchronizedMap(
			new LinkedHashMap<String, Long>(MAX_GROUP_SIGNAL_DEDUP_ENTRIES, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
					return size() > MAX_GROUP_SIGNAL_DEDUP_ENTRIES;
				}
			});
	private final Object meshStatusLock = new Object();
	private final Set<String> lastConnectedPeerIds = new HashSet<>();
	private PulseMultipathRouter.ActiveLinkSummary lastLinkSummary =
			PulseMultipathRouter.ActiveLinkSummary.NONE;
	private long lastImmediateSignalMs = 0L;
	private final ByteArrayOutputStream burstBuffer = new ByteArrayOutputStream(24_576);
	private final Set<ContactId> burstFallbackRecipients = new LinkedHashSet<>();
	private final ByteArrayOutputStream liveBurstBuffer = new ByteArrayOutputStream(8_192);
	private final Set<ContactId> liveBurstFallbackRecipients = new LinkedHashSet<>();
	private volatile long burstStartMs = 0L;
	private volatile int burstFrames = 0;
	private volatile long liveBurstStartMs = 0L;

	private final ScheduledExecutorService callScheduler =
			Executors.newSingleThreadScheduledExecutor(r -> {
				Thread t = new Thread(r, "pulse-voice-call");
				t.setDaemon(true);
				return t;
			});

	@Nullable
	private volatile GroupId activeSessionGroupId;
	private volatile List<ContactId> activeRecipients = Collections.emptyList();
	private volatile String activeCallSessionId = "";
	private volatile boolean isGroupSession = false;
	private volatile CallMode callMode = CallMode.NONE;
	private volatile CallState callState = CallState.IDLE;
	private volatile String callTitle = "";
	private volatile String statusMessage = "";
	private volatile String activeSpeakerLabel = "";
	private volatile boolean remoteTalking = false;
	private volatile long callRingStartedMs = 0L;
	private volatile long callConnectedMs = 0L;
	private volatile int activeBitrateKbps = 12;
	private volatile long lastKeepaliveSentMs = 0L;
	private volatile long lastOfferResendMs = 0L;
	private volatile int answerResendTicksRemaining = 0;
	private int liveTxPacketCount = 0;
	private volatile int liveRxPacketCount = 0;

	private final PulseMultipathRouter.StatusListener meshStatusListener =
			this::onMeshStatusChanged;

	private void onMeshStatusChanged(PulseMultipathRouter.MeshStatusSnapshot snap) {
		try {
			Set<String> currentVerifiedIds = new HashSet<>();
			List<PulsePeerNode> peers = this.router.getConnectedPeers();
			if (peers != null) {
				for (PulsePeerNode p : peers) {
					if (p != null && p.isConnected() && p.isIdentityVerified()) {
						currentVerifiedIds.add(p.getPeerId());
					}
				}
			}
			boolean shouldResend = false;
			long now = System.currentTimeMillis();
			synchronized (meshStatusLock) {
				boolean newPeer = false;
				for (String id : currentVerifiedIds) {
					if (!lastConnectedPeerIds.contains(id)) {
						newPeer = true;
						break;
					}
				}
				PulseMultipathRouter.ActiveLinkSummary newSummary = snap != null
						? snap.linkSummary : PulseMultipathRouter.ActiveLinkSummary.NONE;
				boolean linkImproved = newSummary.ordinal() > lastLinkSummary.ordinal();
				lastConnectedPeerIds.clear();
				lastConnectedPeerIds.addAll(currentVerifiedIds);
				lastLinkSummary = newSummary;
				if ((newPeer || linkImproved) && callState != CallState.IDLE
						&& (callMode == CallMode.LIVE_1TO1 || callMode == CallMode.LIVE_GROUP)
						&& (now - lastImmediateSignalMs) >= IMMEDIATE_SIGNAL_COOLDOWN_MS) {
					lastImmediateSignalMs = now;
					shouldResend = true;
				}
			}
			if (shouldResend && !callScheduler.isShutdown()) {
				callScheduler.execute(this::resendActiveCallSignalImmediate);
			}
		} catch (Throwable ignored) {
		}
	}

	@Inject
	public PulseVoiceSessionManager(
			Application app,
			EventBus eventBus,
			PulseVoiceAudioEngine audioEngine,
			PulseVoiceSyncClient voiceSyncClient,
			PulseMeshCoordinator meshCoordinator,
			PulseMultipathRouter router,
			PulseBatteryManager batteryManager,
			PulsePreferences pulsePreferences,
			IdentityManager identityManager,
			ContactManager contactManager,
			MessagingManager messagingManager,
			PrivateGroupManager privateGroupManager) {
		this.app = app;
		this.audioEngine = audioEngine;
		this.voiceSyncClient = voiceSyncClient;
		this.meshCoordinator = meshCoordinator;
		this.router = router;
		this.batteryManager = batteryManager;
		this.pulsePreferences = pulsePreferences;
		this.identityManager = identityManager;
		this.contactManager = contactManager;
		this.messagingManager = messagingManager;
		this.privateGroupManager = privateGroupManager;
		eventBus.addListener(this);
		meshCoordinator.addFrameListener(this);
		router.addStatusListener(meshStatusListener);
		callScheduler.scheduleWithFixedDelay(this::onCallTick, 1, 1, TimeUnit.SECONDS);
	}

	public void shutdown() {
		router.removeStatusListener(meshStatusListener);
		callScheduler.shutdownNow();
	}

	public PulseVoiceAudioEngine getAudioEngine() {
		return audioEngine;
	}

	public void addUiListener(VoiceUiListener l) {
		listeners.addIfAbsent(l);
	}

	public void removeUiListener(VoiceUiListener l) {
		listeners.remove(l);
	}

	public int resolveAdaptiveBitrateKbps() {
		int pref = pulsePreferences.getOpusBitrateKbps();
		if (!pulsePreferences.isOpusAdaptiveBitrateEnabled()) {
			return pref;
		}
		PulseMultipathRouter.MeshStatusSnapshot snap = router.getStatusSnapshot();
		if (snap.linkSummary == PulseMultipathRouter.ActiveLinkSummary.WIFI_DIRECT_TURBO) {
			return Math.max(pref, 24);
		}
		if (snap.linkSummary == PulseMultipathRouter.ActiveLinkSummary.BLUETOOTH_ONLY) {
			return Math.min(pref, 12);
		}
		return Math.min(pref, 12);
	}

	public void configureAudioFromPrefs() {
		configureAudioFromPrefs(pulsePreferences.isWalkieSpeakerDefault());
	}

	public void configureAudioFromPrefs(boolean speakerDefault) {
		int br = resolveAdaptiveBitrateKbps();
		this.activeBitrateKbps = br;
		audioEngine.configure(
				br,
				pulsePreferences.isOpusDtxFecEnabled(),
				speakerDefault
		);
	}

	/**
	 * Resolves connected, cryptographically verified mesh peers for the given target contacts.
	 * Maps ContactId -> AuthorId -> verified PulsePeerNode; never returns unverified peers.
	 */
	public Map<ContactId, PulsePeerNode> resolveMeshPeersForRecipients(
			Collection<ContactId> recipients) {
		Map<ContactId, PulsePeerNode> resolved = new LinkedHashMap<>();
		if (recipients == null || recipients.isEmpty()) return resolved;
		Map<String, PulsePeerNode> verifiedByAuthor = new LinkedHashMap<>();
		for (PulsePeerNode peer : router.getConnectedPeers()) {
			if (peer != null && peer.isConnected() && peer.isIdentityVerified()) {
				String verifiedHex = peer.getVerifiedAuthorHex();
				if (verifiedHex != null && !verifiedHex.isEmpty()) {
					verifiedByAuthor.putIfAbsent(verifiedHex.toLowerCase(Locale.US), peer);
				}
			}
		}
		if (verifiedByAuthor.isEmpty()) return resolved;
		for (ContactId cid : recipients) {
			if (cid == null) continue;
			try {
				Contact c = contactManager.getContact(cid);
				if (c == null) continue;
				String authorHex = toHex(c.getAuthor().getId().getBytes()).toLowerCase(Locale.US);
				PulsePeerNode peer = verifiedByAuthor.get(authorHex);
				if (peer != null) {
					resolved.put(cid, peer);
				}
			} catch (Exception ignored) {
			}
		}
		return resolved;
	}

	public List<ContactId> getActiveRecipients() {
		return activeRecipients;
	}

	public String getLocalAuthorHex() {
		try {
			byte[] b = identityManager.getLocalAuthor().getId().getBytes();
			StringBuilder sb = new StringBuilder(b.length * 2);
			for (byte x : b) sb.append(String.format(Locale.US, "%02x", x & 0xFF));
			return sb.toString();
		} catch (Exception e) {
			return "local";
		}
	}

	public String getLocalDisplayName() {
		try {
			return identityManager.getLocalAuthor().getName();
		} catch (Exception e) {
			return "Yo";
		}
	}

	public PulseGroupFloorController getOrCreateGroupController(
			GroupId groupId, String creatorAuthorHex, Map<String, String> memberNames) {
		String gidHex = toHex(groupId.getBytes());
		PulseGroupFloorController ctrl = groupControllers.computeIfAbsent(gidHex,
				k -> new PulseGroupFloorController(gidHex, getLocalAuthorHex(), creatorAuthorHex));
		long now = System.currentTimeMillis();
		ctrl.join(getLocalAuthorHex(), getLocalDisplayName(), now);
		if (memberNames != null) {
			for (Map.Entry<String, String> e : memberNames.entrySet()) {
				ctrl.join(e.getKey(), e.getValue(), now);
			}
		}
		return ctrl;
	}

	// ==================== WALKIE-TALKIE (PTT) ====================

	public void startOneToOneWalkieTalkie(ContactId contactId, GroupId conversationGroupId) {
		if (callMode == CallMode.LIVE_1TO1 || callMode == CallMode.LIVE_GROUP) {
			endLiveCall();
		}
		configureAudioFromPrefs();
		meshCoordinator.wakeMeshAndBridgeForMessaging();
		this.activeSessionGroupId = conversationGroupId;
		this.activeRecipients = Collections.singletonList(contactId);
		this.isGroupSession = false;
		this.callMode = CallMode.WALKIE_TALKIE;
		this.callState = CallState.ACTIVE;
		this.batteryManager.setVoiceActive(true);
		notifyUi();
	}

	public void startGroupVoiceSession(GroupId groupId, List<ContactId> pulseMembers,
			String creatorAuthorHex, Map<String, String> memberNames) {
		if (callMode == CallMode.LIVE_1TO1 || callMode == CallMode.LIVE_GROUP) {
			endLiveCall();
		}
		configureAudioFromPrefs();
		meshCoordinator.wakeMeshAndBridgeForMessaging();
		getOrCreateGroupController(groupId, creatorAuthorHex, memberNames);
		this.activeSessionGroupId = groupId;
		this.activeRecipients = new ArrayList<>(pulseMembers);
		this.isGroupSession = true;
		this.callMode = CallMode.WALKIE_TALKIE;
		this.callState = CallState.ACTIVE;
		this.batteryManager.setVoiceActive(true);
		sendSignal(groupId, pulseMembers, PulseVoiceSyncClient.SIGNAL_PARTICIPANT_JOIN,
				getLocalAuthorHex(), 0);
		notifyUi();
	}

	public void beginTalking() {
		GroupId gid = activeSessionGroupId;
		if (gid == null) return;
		configureAudioFromPrefs();
		meshCoordinator.wakeMeshAndBridgeForMessaging();
		BriarService.updateMicrophoneForegroundType(true);
		if (isGroupSession) {
			PulseGroupFloorController ctrl = groupControllers.get(toHex(gid.getBytes()));
			if (ctrl != null) {
				long reqTs = System.currentTimeMillis();
				boolean granted = ctrl.requestFloor(getLocalAuthorHex(), reqTs, reqTs);
				sendSignal(gid, activeRecipients, PulseVoiceSyncClient.SIGNAL_FLOOR_REQUEST,
						getLocalAuthorHex() + "|" + safeLabel(getLocalDisplayName()) + "||" + reqTs,
						granted ? 1 : 0);
				if (!granted) {
					statusMessage = safeString(R.string.pulse_group_voice_in_queue, "En cola de turno");
					BriarService.updateMicrophoneForegroundType(false);
					notifyUi();
					return;
				}
			}
		} else {
			sendSignal(gid, activeRecipients, PulseVoiceSyncClient.SIGNAL_PTT_START,
					getLocalAuthorHex(), 0);
		}
		synchronized (burstBuffer) {
			burstBuffer.reset();
			burstFallbackRecipients.clear();
			burstStartMs = System.currentTimeMillis();
			burstFrames = 0;
		}
		audioEngine.startTransmitting((framedPacket, codecId, bitrateKbps, sampleRate) -> {
			List<ContactId> recipients = activeRecipients;
			Map<ContactId, PulsePeerNode> targetPeers = resolveMeshPeersForRecipients(recipients);
			Set<ContactId> deliveredDirect = new HashSet<>();
			for (Map.Entry<ContactId, PulsePeerNode> entry : targetPeers.entrySet()) {
				PulsePeerNode peer = entry.getValue();
				byte[] linkKey = peer.getLinkVoiceSessionKey();
				if (linkKey == null) continue;
				try {
					byte[] encryptedWire = encodeEncryptedMeshVoicePacket(
							gid.getBytes(), sampleRate, framedPacket, linkKey);
					if (peer.sendFrameSafe(PulseTunnelProtocol.FRAME_VOICE_OPUS, 0, encryptedWire)) {
						deliveredDirect.add(entry.getKey());
					}
				} catch (GeneralSecurityException e) {
					safeLogW("Failed to encrypt Walkie-Talkie voice frame: " + e.getMessage());
				}
			}
			List<ContactId> undelivered = new ArrayList<>();
			for (ContactId cid : recipients) {
				if (!deliveredDirect.contains(cid)) {
					undelivered.add(cid);
				}
			}
			if (!undelivered.isEmpty()) {
				synchronized (burstBuffer) {
					burstFallbackRecipients.addAll(undelivered);
					if (burstBuffer.size() + 2 + framedPacket.length > 16_384) {
						flushBurstLocked(gid, codecId, bitrateKbps, sampleRate);
						burstFallbackRecipients.addAll(undelivered);
					}
					burstBuffer.write((framedPacket.length >>> 8) & 0xFF);
					burstBuffer.write(framedPacket.length & 0xFF);
					burstBuffer.write(framedPacket, 0, framedPacket.length);
					burstFrames++;
				}
			}
		});
		safeRecordEvent("VOICE",
				"PTT TX started br=" + activeBitrateKbps + "k rcpts=" + activeRecipients.size());
		notifyUi();
	}

	public void stopTalking() {
		audioEngine.stopTransmitting();
		BriarService.updateMicrophoneForegroundType(false);
		GroupId gid = activeSessionGroupId;
		if (gid != null) {
			synchronized (burstBuffer) {
				if (burstBuffer.size() > 0) {
					int br = resolveAdaptiveBitrateKbps();
					int sr = PulseOpusCodec.sampleRateForBitrate(br);
					flushBurstLocked(gid, PulseOpusCodec.CODEC_OPUS, br, sr);
				}
			}
			if (isGroupSession) {
				PulseGroupFloorController ctrl = groupControllers.get(toHex(gid.getBytes()));
				if (ctrl != null) {
					ctrl.releaseFloor(getLocalAuthorHex(), System.currentTimeMillis());
				}
				sendSignal(gid, activeRecipients, PulseVoiceSyncClient.SIGNAL_FLOOR_RELEASE,
						getLocalAuthorHex(), 0);
			} else {
				sendSignal(gid, activeRecipients, PulseVoiceSyncClient.SIGNAL_PTT_STOP,
						getLocalAuthorHex(), 0);
			}
		}
		notifyUi();
	}

	public void adminRevokeGroupFloor(GroupId groupId) {
		PulseGroupFloorController ctrl = groupControllers.get(toHex(groupId.getBytes()));
		if (ctrl != null && ctrl.adminRevokeFloor(getLocalAuthorHex(), System.currentTimeMillis())) {
			sendSignal(groupId, activeRecipients, PulseVoiceSyncClient.SIGNAL_FLOOR_REVOKE,
					getLocalAuthorHex(), 0);
			notifyUi();
		}
	}

	public void adminMuteAllGroup(GroupId groupId) {
		PulseGroupFloorController ctrl = groupControllers.get(toHex(groupId.getBytes()));
		if (ctrl != null && ctrl.adminMuteAll(getLocalAuthorHex(), System.currentTimeMillis())) {
			sendSignal(groupId, activeRecipients, PulseVoiceSyncClient.SIGNAL_ADMIN_MUTE,
					"*", 1);
			notifyUi();
		}
	}

	public void adminToggleMuteParticipant(GroupId groupId, String targetAuthorHex, boolean mute) {
		PulseGroupFloorController ctrl = groupControllers.get(toHex(groupId.getBytes()));
		if (ctrl != null && ctrl.adminSetMuted(getLocalAuthorHex(), targetAuthorHex, mute,
				System.currentTimeMillis())) {
			sendSignal(groupId, activeRecipients,
					mute ? PulseVoiceSyncClient.SIGNAL_ADMIN_MUTE
							: PulseVoiceSyncClient.SIGNAL_ADMIN_UNMUTE,
					targetAuthorHex, mute ? 1 : 0);
			notifyUi();
		}
	}

	public void endSession() {
		if (callMode == CallMode.LIVE_1TO1 || callMode == CallMode.LIVE_GROUP) {
			endLiveCall();
			return;
		}
		stopTalking();
		GroupId gid = activeSessionGroupId;
		if (gid != null && isGroupSession) {
			PulseGroupFloorController ctrl = groupControllers.get(toHex(gid.getBytes()));
			if (ctrl != null) ctrl.leave(getLocalAuthorHex(), System.currentTimeMillis());
			sendSignal(gid, activeRecipients, PulseVoiceSyncClient.SIGNAL_PARTICIPANT_LEAVE,
					getLocalAuthorHex(), 0);
		}
		activeSessionGroupId = null;
		activeRecipients = Collections.emptyList();
		callMode = CallMode.NONE;
		callState = CallState.IDLE;
		remoteTalking = false;
		activeSpeakerLabel = "";
		statusMessage = "";
		batteryManager.setVoiceActive(false);
		notifyUi();
	}

	// ==================== FULL-DUPLEX LIVE CALLS (1:1 & GROUP) ====================

	public void startOneToOneLiveCall(ContactId contactId, GroupId conversationGroupId,
			String contactName) {
		if (callMode == CallMode.WALKIE_TALKIE) {
			endSession();
		} else if (callMode == CallMode.LIVE_1TO1 || callMode == CallMode.LIVE_GROUP) {
			endLiveCall();
		}
		meshCoordinator.wakeMeshAndBridgeForMessaging();
		this.activeSessionGroupId = conversationGroupId;
		this.activeRecipients = Collections.singletonList(contactId);
		this.activeCallSessionId = UUID.randomUUID().toString().substring(0, 12);
		this.isGroupSession = false;
		this.callMode = CallMode.LIVE_1TO1;
		this.callState = CallState.RINGING_OUTGOING;
		this.callTitle = contactName != null && !contactName.isEmpty() ? contactName : "Pulse";
		this.statusMessage = safeString(R.string.pulse_call_state_calling, "Llamando...");
		this.callRingStartedMs = System.currentTimeMillis();
		this.callConnectedMs = 0L;
		this.lastOfferResendMs = this.callRingStartedMs;
		this.answerResendTicksRemaining = 0;
		this.batteryManager.setVoiceActive(true);
		liveParticipants.clear();
		String selfHex = getLocalAuthorHex();
		String rcptHex = resolveAuthorHexFromContact(contactId);
		liveParticipants.put(selfHex, new LiveParticipant(selfHex, getLocalDisplayName(), callRingStartedMs));
		String payloadId = selfHex + "|" + safeLabel(getLocalDisplayName())
				+ "|" + rcptHex + "|" + activeCallSessionId;
		sendSignal(conversationGroupId, activeRecipients, PulseVoiceSyncClient.SIGNAL_CALL_OFFER,
				payloadId, 0, rcptHex, activeCallSessionId);
		safeRecordEvent("VOICE", "Started 1:1 live call offer");
		launchCallActivity();
		notifyUi();
	}

	public void startGroupLiveCall(GroupId groupId, List<ContactId> pulseMembers,
			String groupName, @Nullable Map<String, String> memberNames) {
		if (callMode == CallMode.WALKIE_TALKIE) {
			endSession();
		} else if (callMode == CallMode.LIVE_1TO1 || callMode == CallMode.LIVE_GROUP) {
			if (groupId.equals(activeSessionGroupId)) {
				launchCallActivity();
				return;
			}
			endLiveCall();
		}
		meshCoordinator.wakeMeshAndBridgeForMessaging();
		long now = System.currentTimeMillis();
		this.activeSessionGroupId = groupId;
		this.activeRecipients = new ArrayList<>(pulseMembers);
		this.activeCallSessionId = UUID.randomUUID().toString().substring(0, 12);
		this.isGroupSession = true;
		this.callMode = CallMode.LIVE_GROUP;
		this.callState = CallState.ACTIVE;
		this.callTitle = groupName != null && !groupName.isEmpty() ? groupName : "Grupo Pulse";
		this.statusMessage = safeString(R.string.pulse_call_state_connected, "Conectado");
		this.callConnectedMs = now;
		this.callRingStartedMs = now;
		this.lastKeepaliveSentMs = now;
		this.answerResendTicksRemaining = 0;
		this.batteryManager.setVoiceActive(true);
		liveParticipants.clear();
		String selfHex = getLocalAuthorHex();
		liveParticipants.put(selfHex, new LiveParticipant(selfHex, getLocalDisplayName(), now));
		String payloadId = selfHex + "|" + safeLabel(getLocalDisplayName())
				+ "||" + activeCallSessionId;
		sendSignal(groupId, activeRecipients, PulseVoiceSyncClient.SIGNAL_GROUP_CALL_JOIN,
				payloadId, 1, "", activeCallSessionId);
		startLiveAudioLoop(groupId);
		safeRecordEvent("VOICE", "Joined group live call room");
		launchCallActivity();
		notifyUi();
	}

	public void acceptIncomingCall() {
		GroupId gid = activeSessionGroupId;
		if (gid == null || callState != CallState.RINGING_INCOMING) return;
		cancelIncomingNotification();
		long now = System.currentTimeMillis();
		this.callState = CallState.ACTIVE;
		this.callConnectedMs = now;
		this.lastKeepaliveSentMs = now;
		this.statusMessage = safeString(R.string.pulse_call_state_connected, "Conectado");
		this.batteryManager.setVoiceActive(true);
		meshCoordinator.wakeMeshAndBridgeForMessaging();
		String selfHex = getLocalAuthorHex();
		liveParticipants.putIfAbsent(selfHex,
				new LiveParticipant(selfHex, getLocalDisplayName(), now));
		if (callMode == CallMode.LIVE_GROUP) {
			this.answerResendTicksRemaining = 0;
			String payloadId = selfHex + "|" + safeLabel(getLocalDisplayName())
					+ "||" + activeCallSessionId;
			sendSignal(gid, activeRecipients, PulseVoiceSyncClient.SIGNAL_GROUP_CALL_JOIN,
					payloadId, 1, "", activeCallSessionId);
		} else {
			this.answerResendTicksRemaining = 2;
			String rcptHex = resolveSingleRecipientHex(activeRecipients);
			String payloadId = selfHex + "|" + safeLabel(getLocalDisplayName())
					+ "|" + rcptHex + "|" + activeCallSessionId;
			sendSignal(gid, activeRecipients, PulseVoiceSyncClient.SIGNAL_CALL_ANSWER,
					payloadId, 0, rcptHex, activeCallSessionId);
		}
		startLiveAudioLoop(gid);
		safeRecordEvent("VOICE", "Accepted incoming call mode=" + callMode);
		notifyUi();
	}

	public void rejectIncomingCall() {
		GroupId gid = activeSessionGroupId;
		String sessionId = activeCallSessionId;
		if (!sessionId.isEmpty()) {
			endedCallSessionIds.put(sessionId, System.currentTimeMillis());
		}
		cancelIncomingNotification();
		if (gid != null) {
			if (callMode == CallMode.LIVE_1TO1) {
				String rcptHex = resolveSingleRecipientHex(activeRecipients);
				String payloadId = getLocalAuthorHex() + "||" + rcptHex + "|" + sessionId;
				sendSignal(gid, activeRecipients, PulseVoiceSyncClient.SIGNAL_CALL_REJECT,
						payloadId, 0, rcptHex, sessionId);
			} else if (callMode == CallMode.LIVE_GROUP) {
				sendSignal(gid, activeRecipients, PulseVoiceSyncClient.SIGNAL_GROUP_CALL_LEAVE,
						getLocalAuthorHex() + "|||" + sessionId, 1, "", sessionId);
			}
		}
		resetLiveCallState();
		notifyUi();
	}

	public void endLiveCall() {
		cancelIncomingNotification();
		audioEngine.stopTransmitting();
		audioEngine.stopLivePlayout();
		BriarService.updateMicrophoneForegroundType(false);
		GroupId gid = activeSessionGroupId;
		String sessionId = activeCallSessionId;
		if (!sessionId.isEmpty()) {
			endedCallSessionIds.put(sessionId, System.currentTimeMillis());
		}
		if (gid != null) {
			synchronized (liveBurstBuffer) {
				if (liveBurstBuffer.size() > 0) {
					int br = resolveAdaptiveBitrateKbps();
					int sr = PulseOpusCodec.sampleRateForBitrate(br);
					flushLiveBurstLocked(gid, PulseOpusCodec.CODEC_OPUS, br, sr);
				}
			}
			if (callMode == CallMode.LIVE_1TO1) {
				String rcptHex = resolveSingleRecipientHex(activeRecipients);
				String payloadId = getLocalAuthorHex() + "||" + rcptHex + "|" + sessionId;
				sendSignal(gid, activeRecipients, PulseVoiceSyncClient.SIGNAL_CALL_END,
						payloadId, 0, rcptHex, sessionId);
			} else if (callMode == CallMode.LIVE_GROUP) {
				sendSignal(gid, activeRecipients, PulseVoiceSyncClient.SIGNAL_GROUP_CALL_LEAVE,
						getLocalAuthorHex() + "|||" + sessionId, 1, "", sessionId);
			}
		}
		resetLiveCallState();
		safeRecordEvent("VOICE", "Live call ended");
		notifyUi();
	}

	private void resetLiveCallState() {
		activeSessionGroupId = null;
		activeRecipients = Collections.emptyList();
		activeCallSessionId = "";
		isGroupSession = false;
		callMode = CallMode.NONE;
		callState = CallState.IDLE;
		callTitle = "";
		statusMessage = "";
		activeSpeakerLabel = "";
		remoteTalking = false;
		callConnectedMs = 0L;
		callRingStartedMs = 0L;
		answerResendTicksRemaining = 0;
		liveParticipants.clear();
		synchronized (liveBurstBuffer) {
			liveBurstBuffer.reset();
			liveBurstFallbackRecipients.clear();
		}
		batteryManager.setVoiceActive(false);
	}

	private void startLiveAudioLoop(GroupId gid) {
		// [P2-04] 1:1 calls default to earpiece (speakerDefault=false); group/walkie respect user pref
		boolean speakerDefault = callMode != CallMode.LIVE_1TO1
				&& pulsePreferences.isWalkieSpeakerDefault();
		configureAudioFromPrefs(speakerDefault);
		BriarService.updateMicrophoneForegroundType(true);
		liveTxPacketCount = 0;
		liveRxPacketCount = 0;
		safeLogI("Starting full-duplex live audio loop br=" + activeBitrateKbps
				+ "k rcpts=" + activeRecipients.size());
		audioEngine.startLivePlayout();
		synchronized (liveBurstBuffer) {
			liveBurstBuffer.reset();
			liveBurstFallbackRecipients.clear();
			liveBurstStartMs = System.currentTimeMillis();
		}
		String selfHex = getLocalAuthorHex();
		final int ttl = isGroupSession ? GROUP_STAR_RELAY_TTL : 0;
		audioEngine.startTransmitting((framedPacket, codecId, bitrateKbps, sampleRate) -> {
			List<ContactId> recipients = activeRecipients;
			Map<ContactId, PulsePeerNode> targetPeers = resolveMeshPeersForRecipients(recipients);
			Set<ContactId> deliveredDirect = new HashSet<>();
			for (Map.Entry<ContactId, PulsePeerNode> entry : targetPeers.entrySet()) {
				PulsePeerNode peer = entry.getValue();
				byte[] linkKey = peer.getLinkVoiceSessionKey();
				if (linkKey == null) continue;
				try {
					byte[] encryptedWire = encodeEncryptedMeshLiveVoicePacket(
							gid.getBytes(), sampleRate, selfHex, ttl, framedPacket, linkKey);
					if (peer.sendFrameSafe(PulseTunnelProtocol.FRAME_VOICE_OPUS_LIVE, 0, encryptedWire)) {
						deliveredDirect.add(entry.getKey());
					}
				} catch (GeneralSecurityException e) {
					safeLogW("Failed to encrypt live voice frame: " + e.getMessage());
				}
			}
			if (!deliveredDirect.isEmpty()) {
				liveTxPacketCount++;
				if (liveTxPacketCount == 1 || (liveTxPacketCount % 50) == 0) {
					safeLogI("TX FRAME_VOICE_OPUS_LIVE #" + liveTxPacketCount
							+ " directRcpts=" + deliveredDirect.size()
							+ " bytes=" + framedPacket.length);
				}
			}
			List<ContactId> undelivered = new ArrayList<>();
			for (ContactId cid : recipients) {
				if (!deliveredDirect.contains(cid)) {
					undelivered.add(cid);
				}
			}
			// [P1-03] Per-recipient Bramble/Tor fallback for every target not reached directly via mesh
			if (!undelivered.isEmpty()) {
				synchronized (liveBurstBuffer) {
					liveBurstFallbackRecipients.addAll(undelivered);
					if (liveBurstBuffer.size() + 2 + framedPacket.length > 6_144
							|| System.currentTimeMillis() - liveBurstStartMs >= 850L) {
						flushLiveBurstLocked(gid, codecId, bitrateKbps, sampleRate);
						liveBurstFallbackRecipients.addAll(undelivered);
					}
					liveBurstBuffer.write((framedPacket.length >>> 8) & 0xFF);
					liveBurstBuffer.write(framedPacket.length & 0xFF);
					liveBurstBuffer.write(framedPacket, 0, framedPacket.length);
				}
			}
		});
	}

	public void toggleMute() {
		boolean next = !audioEngine.isMuted();
		audioEngine.setMuted(next);
		LiveParticipant self = liveParticipants.get(getLocalAuthorHex());
		if (self != null) self.muted = next;
		notifyUi();
	}

	public void toggleSpeakerphone() {
		audioEngine.setSpeakerphone(!audioEngine.isSpeakerphone());
		notifyUi();
	}

	public CallMode getCallMode() {
		return callMode;
	}

	public CallState getCallState() {
		return callState;
	}

	public String getCallTitle() {
		return callTitle;
	}

	@Nullable
	public GroupId getActiveCallGroupId() {
		return activeSessionGroupId;
	}

	public boolean isLiveCallInProgress() {
		return (callMode == CallMode.LIVE_1TO1 || callMode == CallMode.LIVE_GROUP)
				&& callState != CallState.IDLE;
	}

	public boolean hasGroupActiveCall(@Nullable GroupId gid) {
		if (gid == null) return false;
		if (callMode == CallMode.LIVE_GROUP && gid.equals(activeSessionGroupId)) return true;
		Long ts = remoteActiveGroupCalls.get(toHex(gid.getBytes()));
		return ts != null && (System.currentTimeMillis() - ts) < PARTICIPANT_PRUNE_MS;
	}

	public int getCallElapsedSec() {
		if (callState != CallState.ACTIVE || callConnectedMs <= 0L) return 0;
		return (int) Math.max(0L, (System.currentTimeMillis() - callConnectedMs) / 1000L);
	}

	public int getActiveBitrateKbps() {
		return activeBitrateKbps;
	}

	public List<LiveParticipant> getLiveParticipants() {
		Set<String> activeSpeakers = audioEngine.getActiveSpeakerIds(500L);
		String selfHex = getLocalAuthorHex();
		boolean selfSpeaking = !audioEngine.isMuted() && audioEngine.isTransmitting();
		List<LiveParticipant> list = new ArrayList<>(liveParticipants.values());
		for (LiveParticipant p : list) {
			if (selfHex.equals(p.authorHex)) {
				p.muted = audioEngine.isMuted();
				p.speaking = selfSpeaking;
			} else {
				p.speaking = activeSpeakers.contains(p.authorHex);
			}
		}
		return list;
	}

	// ==================== QUERIES ====================

	public boolean isRemoteTalking() {
		return remoteTalking;
	}

	public String getActiveSpeakerLabel() {
		return activeSpeakerLabel;
	}

	public String getStatusMessage() {
		return statusMessage;
	}

	public String getActiveTransportLabel() {
		PulseMultipathRouter.MeshStatusSnapshot snap = router.getStatusSnapshot();
		if (snap.linkSummary == PulseMultipathRouter.ActiveLinkSummary.WIFI_DIRECT_TURBO) {
			return "Wi-Fi Local / Direct · Opus " + activeBitrateKbps + " kbps";
		}
		if (snap.linkSummary == PulseMultipathRouter.ActiveLinkSummary.BLUETOOTH_ONLY) {
			return "Bluetooth Mesh · Opus " + activeBitrateKbps + " kbps";
		}
		return "Bramble (BT / Red / Tor) · Opus " + activeBitrateKbps + " kbps";
	}

	// ==================== INTERNALS ====================

	private void onCallTick() {
		try {
			if (callState == CallState.IDLE) return;
			long now = System.currentTimeMillis();
			GroupId gid = activeSessionGroupId;

			if ((callState == CallState.RINGING_OUTGOING || callState == CallState.RINGING_INCOMING)
					&& callRingStartedMs > 0L && (now - callRingStartedMs) > CALL_RING_TIMEOUT_MS) {
				statusMessage = safeString(R.string.pulse_call_state_no_answer, "Sin respuesta");
				endLiveCall();
				return;
			}

			if (callState == CallState.RINGING_OUTGOING && gid != null
					&& (now - lastOfferResendMs) >= 3_000L) {
				lastOfferResendMs = now;
				String rcptHex = resolveSingleRecipientHex(activeRecipients);
				String payloadId = getLocalAuthorHex() + "|" + safeLabel(getLocalDisplayName())
						+ "|" + rcptHex + "|" + activeCallSessionId;
				byte[] wire = encodeMeshSignalPacket(gid.getBytes(),
						PulseVoiceSyncClient.SIGNAL_CALL_OFFER, payloadId, 0,
						rcptHex, activeCallSessionId);
				sendMeshSignalToResolvedPeers(activeRecipients, wire);
			}

			if (callState == CallState.ACTIVE && gid != null
					&& (callMode == CallMode.LIVE_1TO1 || callMode == CallMode.LIVE_GROUP)) {
				if (callMode == CallMode.LIVE_1TO1 && liveRxPacketCount == 0
						&& answerResendTicksRemaining > 0) {
					answerResendTicksRemaining--;
					String rcptHex = resolveSingleRecipientHex(activeRecipients);
					String payloadId = getLocalAuthorHex() + "|" + safeLabel(getLocalDisplayName())
							+ "|" + rcptHex + "|" + activeCallSessionId;
					byte[] answerWire = encodeMeshSignalPacket(gid.getBytes(),
							PulseVoiceSyncClient.SIGNAL_CALL_ANSWER, payloadId, 0,
							rcptHex, activeCallSessionId);
					sendMeshSignalToResolvedPeers(activeRecipients, answerWire);
				}
				if (now - lastKeepaliveSentMs >= 4_000L) {
					lastKeepaliveSentMs = now;
					String rcptHex = isGroupSession ? "" : resolveSingleRecipientHex(activeRecipients);
					String payloadId = getLocalAuthorHex() + "|" + safeLabel(getLocalDisplayName())
							+ "|" + rcptHex + "|" + activeCallSessionId;
					byte[] wire = encodeMeshSignalPacket(gid.getBytes(),
							PulseVoiceSyncClient.SIGNAL_CALL_KEEPALIVE,
							payloadId, isGroupSession ? 1 : 0,
							rcptHex, activeCallSessionId);
					sendMeshSignalToResolvedPeers(activeRecipients, wire);
				}
				if (callMode == CallMode.LIVE_GROUP) {
					String selfHex = getLocalAuthorHex();
					liveParticipants.entrySet().removeIf(e ->
							!selfHex.equals(e.getKey()) && (now - e.getValue().lastSeenMs) > PARTICIPANT_PRUNE_MS);
				}
				int adaptive = resolveAdaptiveBitrateKbps();
				if (adaptive != activeBitrateKbps) {
					activeBitrateKbps = adaptive;
					// [P1-06] Adjust bitrate without releasing active MediaCodec or desyncing AudioRecord
					audioEngine.updateBitrateAdaptive(adaptive);
				}
				notifyUi();
			}
		} catch (Throwable ignored) {
		}
	}

	private void resendActiveCallSignalImmediate() {
		try {
			CallState state = callState;
			CallMode mode = callMode;
			GroupId gid = activeSessionGroupId;
			if (gid == null || state == CallState.IDLE) return;
			List<ContactId> recipients = activeRecipients;
			if (recipients.isEmpty()) return;
			long now = System.currentTimeMillis();
			if (state == CallState.RINGING_OUTGOING) {
				if (mode == CallMode.LIVE_1TO1) {
					lastOfferResendMs = now;
					String rcptHex = resolveSingleRecipientHex(recipients);
					String payloadId = getLocalAuthorHex() + "|" + safeLabel(getLocalDisplayName())
							+ "|" + rcptHex + "|" + activeCallSessionId;
					byte[] wire = encodeMeshSignalPacket(gid.getBytes(),
							PulseVoiceSyncClient.SIGNAL_CALL_OFFER, payloadId, 0,
							rcptHex, activeCallSessionId);
					sendMeshSignalToResolvedPeers(recipients, wire);
				} else if (mode == CallMode.LIVE_GROUP) {
					String payloadId = getLocalAuthorHex() + "|" + safeLabel(getLocalDisplayName())
							+ "||" + activeCallSessionId;
					byte[] wire = encodeMeshSignalPacket(gid.getBytes(),
							PulseVoiceSyncClient.SIGNAL_GROUP_CALL_JOIN, payloadId, 1,
							"", activeCallSessionId);
					sendMeshSignalToResolvedPeers(recipients, wire);
				}
			} else if (state == CallState.ACTIVE) {
				if (mode == CallMode.LIVE_GROUP) {
					lastKeepaliveSentMs = now;
					String payloadId = getLocalAuthorHex() + "|" + safeLabel(getLocalDisplayName())
							+ "||" + activeCallSessionId;
					byte[] wire = encodeMeshSignalPacket(gid.getBytes(),
							PulseVoiceSyncClient.SIGNAL_GROUP_CALL_JOIN, payloadId, 1,
							"", activeCallSessionId);
					sendMeshSignalToResolvedPeers(recipients, wire);
				} else if (mode == CallMode.LIVE_1TO1) {
					lastKeepaliveSentMs = now;
					String rcptHex = resolveSingleRecipientHex(recipients);
					String payloadId = getLocalAuthorHex() + "|" + safeLabel(getLocalDisplayName())
							+ "|" + rcptHex + "|" + activeCallSessionId;
					if (liveRxPacketCount == 0 && answerResendTicksRemaining > 0) {
						byte[] answerWire = encodeMeshSignalPacket(gid.getBytes(),
								PulseVoiceSyncClient.SIGNAL_CALL_ANSWER, payloadId, 0,
								rcptHex, activeCallSessionId);
						sendMeshSignalToResolvedPeers(recipients, answerWire);
					} else {
						byte[] keepaliveWire = encodeMeshSignalPacket(gid.getBytes(),
								PulseVoiceSyncClient.SIGNAL_CALL_KEEPALIVE, payloadId, 0,
								rcptHex, activeCallSessionId);
						sendMeshSignalToResolvedPeers(recipients, keepaliveWire);
					}
				}
			}
		} catch (Throwable ignored) {
		}
	}

	private void flushBurstLocked(GroupId gid, int codecId, int bitrateKbps, int sampleRate) {
		byte[] bytes = burstBuffer.toByteArray();
		burstBuffer.reset();
		List<ContactId> targets = burstFallbackRecipients.isEmpty()
				? activeRecipients : new ArrayList<>(burstFallbackRecipients);
		burstFallbackRecipients.clear();
		int dur = Math.max(20, (int) (System.currentTimeMillis() - burstStartMs));
		burstStartMs = System.currentTimeMillis();
		burstFrames = 0;
		if (bytes.length > 0 && !targets.isEmpty()) {
			voiceSyncClient.sendVoiceBurst(targets, gid,
					codecId, bitrateKbps, sampleRate, dur, bytes);
		}
	}

	private void flushLiveBurstLocked(GroupId gid, int codecId, int bitrateKbps, int sampleRate) {
		byte[] bytes = liveBurstBuffer.toByteArray();
		liveBurstBuffer.reset();
		List<ContactId> targets = liveBurstFallbackRecipients.isEmpty()
				? activeRecipients : new ArrayList<>(liveBurstFallbackRecipients);
		liveBurstFallbackRecipients.clear();
		int dur = Math.max(20, (int) (System.currentTimeMillis() - liveBurstStartMs));
		liveBurstStartMs = System.currentTimeMillis();
		if (bytes.length > 0 && !targets.isEmpty()) {
			voiceSyncClient.sendVoiceBurst(targets, gid,
					codecId, bitrateKbps, sampleRate, dur, bytes);
		}
	}

	private void sendSignal(GroupId gid, Collection<ContactId> recipients,
			int signalType, String targetAuthorHex, int extraInt) {
		String rcptHex = (!isGroupSession && recipients != null && recipients.size() == 1)
				? resolveSingleRecipientHex(recipients) : "";
		sendSignal(gid, recipients, signalType, targetAuthorHex, extraInt,
				rcptHex, activeCallSessionId);
	}

	private void sendSignal(GroupId gid, Collection<ContactId> recipients,
			int signalType, String targetAuthorHex, int extraInt,
			String recipientAuthorHex, String callSessionId) {
		byte[] meshWire = encodeMeshSignalPacket(gid.getBytes(), signalType,
				targetAuthorHex, extraInt, recipientAuthorHex, callSessionId);
		int sentPeers = sendMeshSignalToResolvedPeers(recipients, meshWire);
		if (signalType >= PulseVoiceSyncClient.SIGNAL_CALL_OFFER) {
			safeLogI("TX SIGNAL type=" + signalType + " meshPeers=" + sentPeers
					+ " brambleRcpts=" + recipients.size());
		}
		if (!recipients.isEmpty()) {
			voiceSyncClient.sendSignal(recipients, gid, signalType, targetAuthorHex, extraInt);
		}
	}

	private int sendMeshSignalToResolvedPeers(Collection<ContactId> recipients, byte[] meshWire) {
		Map<ContactId, PulsePeerNode> targetPeers = resolveMeshPeersForRecipients(recipients);
		Set<String> sentPeerIds = new HashSet<>();
		int sentPeers = 0;
		for (PulsePeerNode peer : targetPeers.values()) {
			if (peer.isConnected() && sentPeerIds.add(peer.getPeerId())) {
				if (peer.sendFrameSafe(PulseTunnelProtocol.FRAME_VOICE_SIGNAL, 0, meshWire)) {
					sentPeers++;
				}
			}
		}
		return sentPeers;
	}

	@Override
	public void onVoiceSignal(PulsePeerNode peer, int streamId, byte[] payload) {
		if (peer == null || !peer.isIdentityVerified() || peer.getVerifiedAuthorHex().isEmpty()) {
			return;
		}
		try {
			ByteBuffer buf = ByteBuffer.wrap(payload);
			if (buf.remaining() < 38) return;
			byte[] gidBytes = new byte[32];
			buf.get(gidBytes);
			int signalType = buf.getInt();
			int tLen = buf.getShort() & 0xFFFF;
			if (tLen > buf.remaining()) return;
			byte[] tb = new byte[tLen];
			buf.get(tb);
			String targetHex = new String(tb, StandardCharsets.UTF_8);
			if (buf.remaining() < 4) return;
			int extra = buf.getInt();
			String explicitRecipientHex = "";
			String explicitSessionId = "";
			if (buf.remaining() >= 2) {
				int rLen = buf.getShort() & 0xFFFF;
				if (rLen <= buf.remaining()) {
					byte[] rb = new byte[rLen];
					if (rLen > 0) buf.get(rb);
					explicitRecipientHex = new String(rb, StandardCharsets.UTF_8);
					if (buf.remaining() >= 2) {
						int sLen = buf.getShort() & 0xFFFF;
						if (sLen <= buf.remaining()) {
							byte[] sb = new byte[sLen];
							if (sLen > 0) buf.get(sb);
							explicitSessionId = new String(sb, StandardCharsets.UTF_8);
						}
					}
				}
			}
			if (signalType >= PulseVoiceSyncClient.SIGNAL_CALL_OFFER) {
				safeLogI("RX SIGNAL via mesh peer=" + peer.getPeerId() + " type=" + signalType);
			}
			handleVoiceSignal(new GroupId(gidBytes), signalType, targetHex, extra, null,
					peer.getVerifiedAuthorHex(), peer.getPeerId(),
					explicitRecipientHex, explicitSessionId);
		} catch (Exception e) {
			safeLogW("Malformed FRAME_VOICE_SIGNAL: " + e.getMessage());
		}
	}

	@Override
	public void onVoiceOpus(PulsePeerNode peer, int streamId, byte[] payload) {
		if (peer == null || !peer.isIdentityVerified()) return;
		byte[] linkKey = peer.getLinkVoiceSessionKey();
		String verifiedSenderHex = peer.getVerifiedAuthorHex();
		if (linkKey == null || verifiedSenderHex.isEmpty()) return;
		try {
			ByteBuffer buf = ByteBuffer.wrap(payload);
			if (buf.remaining() < 36) return;
			byte[] gidBytes = new byte[32];
			buf.get(gidBytes);
			int sampleRate = buf.getInt();
			byte[] encrypted = new byte[buf.remaining()];
			buf.get(encrypted);
			GroupId incomingGid = new GroupId(gidBytes);

			Contact senderContact = findContactByAuthorHex(verifiedSenderHex);
			boolean authorized1to1 = senderContact != null
					&& isAuthorizedOneToOneSession(senderContact.getId(), incomingGid);
			boolean authorizedGroup = isAuthorizedGroupSession(incomingGid, verifiedSenderHex);
			if (!authorized1to1 && !authorizedGroup) {
				return;
			}

			byte[] sessionKey = PulseTunnelProtocol.VoiceCrypto.deriveSessionVoiceKey(linkKey, gidBytes);
			byte[] aad = buildVoiceAad(gidBytes, sampleRate, "", 0,
					PulseTunnelProtocol.FRAME_VOICE_OPUS);
			byte[] framed = PulseTunnelProtocol.VoiceCrypto.decryptVoicePayload(
					sessionKey, aad, encrypted);

			if (callMode == CallMode.NONE || callMode == CallMode.WALKIE_TALKIE) {
				if (activeSessionGroupId == null || activeSessionGroupId.equals(incomingGid)) {
					audioEngine.feedIncomingPacket(verifiedSenderHex, framed, sampleRate);
				}
			}
		} catch (GeneralSecurityException e) {
			safeLogW("Rejected unauthenticated/tampered FRAME_VOICE_OPUS: " + e.getMessage());
		} catch (Exception e) {
			safeLogW("Malformed FRAME_VOICE_OPUS: " + e.getMessage());
		}
	}

	@Override
	public void onVoiceOpusLive(PulsePeerNode peer, int streamId, byte[] payload) {
		if (peer == null || !peer.isIdentityVerified()) return;
		byte[] linkKey = peer.getLinkVoiceSessionKey();
		String verifiedPeerHex = peer.getVerifiedAuthorHex();
		if (linkKey == null || verifiedPeerHex.isEmpty()) return;
		try {
			ByteBuffer buf = ByteBuffer.wrap(payload);
			if (buf.remaining() < 39) return;
			byte[] gidBytes = new byte[32];
			buf.get(gidBytes);
			int sampleRate = buf.getInt();
			int aLen = buf.getShort() & 0xFFFF;
			if (aLen > buf.remaining()) return;
			String senderAuthorHex = "";
			if (aLen > 0) {
				byte[] ab = new byte[aLen];
				buf.get(ab);
				senderAuthorHex = new String(ab, StandardCharsets.UTF_8);
			}
			if (buf.remaining() < 2) return;
			int ttl = buf.get() & 0xFF;
			byte[] encrypted = new byte[buf.remaining()];
			buf.get(encrypted);
			GroupId incomingGid = new GroupId(gidBytes);
			if (!incomingGid.equals(activeSessionGroupId)) return;

			if (senderAuthorHex.isEmpty()) {
				senderAuthorHex = verifiedPeerHex;
			}
			if (senderAuthorHex.equalsIgnoreCase(getLocalAuthorHex())) {
				return;
			}

			// Verify sender & peer authorization for this active session before decrypting
			if (callMode == CallMode.LIVE_1TO1) {
				if (!senderAuthorHex.equalsIgnoreCase(verifiedPeerHex)) return;
				Contact senderContact = findContactByAuthorHex(verifiedPeerHex);
				if (senderContact == null
						|| !isAuthorizedOneToOneSession(senderContact.getId(), incomingGid)) {
					return;
				}
			} else if (callMode == CallMode.LIVE_GROUP) {
				if (!isAuthorizedGroupSession(incomingGid, verifiedPeerHex)
						|| !isAuthorizedGroupSession(incomingGid, senderAuthorHex)) {
					return;
				}
			} else {
				return;
			}

			byte[] sessionKey = PulseTunnelProtocol.VoiceCrypto.deriveSessionVoiceKey(linkKey, gidBytes);
			byte[] aad = buildVoiceAad(gidBytes, sampleRate, senderAuthorHex, ttl,
					PulseTunnelProtocol.FRAME_VOICE_OPUS_LIVE);
			byte[] framed = PulseTunnelProtocol.VoiceCrypto.decryptVoicePayload(
					sessionKey, aad, encrypted);

			PulseOpusCodec.VoicePacket voicePkt = PulseOpusCodec.VoicePacket.decode(framed);
			long now = System.currentTimeMillis();
			String dedupKey = senderAuthorHex.toLowerCase(Locale.US) + ":" + voicePkt.seq;
			synchronized (livePacketDedupCache) {
				Long prev = livePacketDedupCache.get(dedupKey);
				if (prev != null && (now - prev) < LIVE_DEDUP_WINDOW_MS) {
					return;
				}
				livePacketDedupCache.put(dedupKey, now);
			}

			if (callState == CallState.RINGING_OUTGOING && callMode == CallMode.LIVE_1TO1) {
				callState = CallState.ACTIVE;
				callConnectedMs = now;
				statusMessage = safeString(R.string.pulse_call_state_connected, "Conectado");
				startLiveAudioLoop(incomingGid);
				notifyUi();
			}
			if (callMode == CallMode.LIVE_1TO1 || callMode == CallMode.LIVE_GROUP) {
				liveRxPacketCount++;
				answerResendTicksRemaining = 0;
				if (liveRxPacketCount == 1 || (liveRxPacketCount % 50) == 0) {
					safeLogI("RX FRAME_VOICE_OPUS_LIVE #" + liveRxPacketCount
							+ " from=" + senderAuthorHex.substring(0, Math.min(8, senderAuthorHex.length()))
							+ " sr=" + sampleRate);
				}
				LiveParticipant p = liveParticipants.get(senderAuthorHex);
				if (p != null) {
					p.lastSeenMs = now;
				} else {
					liveParticipants.put(senderAuthorHex,
							new LiveParticipant(senderAuthorHex, resolveContactName(senderAuthorHex), now));
				}
				audioEngine.feedLivePacket(senderAuthorHex, framed, sampleRate);

				// [P1-05] Controlled star-topology relay (TTL = 1 -> 0) to bridge 3+ node group rooms
				if (callMode == CallMode.LIVE_GROUP && ttl > 0) {
					int nextTtl = ttl - 1;
					Map<ContactId, PulsePeerNode> targetPeers =
							resolveMeshPeersForRecipients(activeRecipients);
					Set<String> relayedPeerIds = new HashSet<>();
					relayedPeerIds.add(peer.getPeerId());
					for (PulsePeerNode targetPeer : targetPeers.values()) {
						if (targetPeer == null || !targetPeer.isConnected()) continue;
						if (!relayedPeerIds.add(targetPeer.getPeerId())) continue;
						if (targetPeer.getVerifiedAuthorHex().equalsIgnoreCase(senderAuthorHex)) continue;
						byte[] targetKey = targetPeer.getLinkVoiceSessionKey();
						if (targetKey == null) continue;
						try {
							byte[] relayedWire = encodeEncryptedMeshLiveVoicePacket(
									gidBytes, sampleRate, senderAuthorHex, nextTtl,
									framed, targetKey);
							targetPeer.sendFrameSafe(
									PulseTunnelProtocol.FRAME_VOICE_OPUS_LIVE, 0, relayedWire);
						} catch (GeneralSecurityException ignored) {
						}
					}
				}
			}
		} catch (GeneralSecurityException e) {
			safeLogW("Rejected unauthenticated/tampered FRAME_VOICE_OPUS_LIVE: " + e.getMessage());
		} catch (Exception e) {
			safeLogW("Malformed FRAME_VOICE_OPUS_LIVE: " + e.getMessage());
		}
	}

	@Override
	public void eventOccurred(Event e) {
		if (e instanceof PulseVoiceEvent) {
			PulseVoiceEvent ve = (PulseVoiceEvent) e;
			long ageMs = System.currentTimeMillis() - ve.getTimestamp();
			if (Math.abs(ageMs) > STALE_BRAMBLE_EVENT_MS) {
				// Ignore stale persisted voice events replayed upon DB reconnect while tolerating offline clock skew
				return;
			}
			if (ve.getKind() == PulseVoiceEvent.KIND_SIGNAL) {
				handleVoiceSignal(ve.getSessionGroupId(), ve.getSignalType(),
						ve.getTargetAuthorIdHex(), ve.getExtraInt(),
						ve.getSenderContactId(), null, null, "", "");
			} else if (ve.getKind() == PulseVoiceEvent.KIND_VOICE_BURST) {
				String senderHex = resolveAuthorHexFromContact(ve.getSenderContactId());
				boolean authorized = isAuthorizedOneToOneSession(ve.getSenderContactId(), ve.getSessionGroupId())
						|| isAuthorizedGroupSession(ve.getSessionGroupId(), senderHex);
				if (!authorized) {
					return;
				}
				if (callMode == CallMode.LIVE_1TO1 || callMode == CallMode.LIVE_GROUP) {
					if (ve.getSessionGroupId().equals(activeSessionGroupId)) {
						playBurstPacketsLive(senderHex, ve.getOpusPayload(), ve.getSampleRate());
					}
				} else if (activeSessionGroupId == null
						|| activeSessionGroupId.equals(ve.getSessionGroupId())) {
					playBurstPackets(senderHex, ve.getOpusPayload(), ve.getSampleRate());
				}
			}
		}
	}

	private void playBurstPackets(String senderHex, byte[] packed, int sampleRate) {
		int pos = 0;
		while (pos + 2 <= packed.length) {
			int len = ((packed[pos] & 0xFF) << 8) | (packed[pos + 1] & 0xFF);
			pos += 2;
			if (len <= 0 || pos + len > packed.length) break;
			byte[] pkt = new byte[len];
			System.arraycopy(packed, pos, pkt, 0, len);
			pos += len;
			audioEngine.feedIncomingPacket(senderHex, pkt, sampleRate);
		}
	}

	private void playBurstPacketsLive(String senderHex, byte[] packed, int sampleRate) {
		int pos = 0;
		while (pos + 2 <= packed.length) {
			int len = ((packed[pos] & 0xFF) << 8) | (packed[pos + 1] & 0xFF);
			pos += 2;
			if (len <= 0 || pos + len > packed.length) break;
			byte[] pkt = new byte[len];
			System.arraycopy(packed, pos, pkt, 0, len);
			pos += len;
			audioEngine.feedLivePacket(senderHex, pkt, sampleRate);
		}
	}

	private void handleVoiceSignal(GroupId gid, int signalType, String rawTarget, int extra,
			@Nullable ContactId senderContactId, @Nullable String verifiedPeerAuthorHex,
			@Nullable String senderPeerId,
			String explicitRecipientHex, String explicitCallSessionId) {
		long now = System.currentTimeMillis();
		String[] parts = splitSignalFields(rawTarget);
		String targetField = parts[0];
		String senderName = parts[1];
		String embeddedRecipientHex = parts[2];
		String embeddedMeta = parts[3];

		String verifiedActorHex;
		if (senderContactId != null) {
			verifiedActorHex = resolveAuthorHexFromContactStrict(senderContactId);
		} else {
			verifiedActorHex = verifiedPeerAuthorHex == null ? "" : verifiedPeerAuthorHex;
		}
		if (verifiedActorHex.isEmpty() || verifiedActorHex.equalsIgnoreCase(getLocalAuthorHex())) {
			return;
		}

		boolean groupSignal = isGroupSignalType(signalType, extra);
		Contact senderContact = senderContactId != null
				? getContactOrNull(senderContactId)
				: findContactByAuthorHex(verifiedActorHex);

		String effectiveRecipientHex = !explicitRecipientHex.isEmpty()
				? explicitRecipientHex : embeddedRecipientHex;
		String callSessionId = !explicitCallSessionId.isEmpty()
				? explicitCallSessionId : embeddedMeta;

		if (groupSignal) {
			if (!isAuthorizedGroupSession(gid, verifiedActorHex)) {
				return;
			}
		} else {
			if (senderContact == null || !isAuthorizedOneToOneSession(senderContact.getId(), gid)) {
				return;
			}
			if (senderContactId == null) {
				// Mesh 1:1 signals MUST explicitly address the local user
				if (effectiveRecipientHex.isEmpty()
						|| !effectiveRecipientHex.equalsIgnoreCase(getLocalAuthorHex())) {
					return;
				}
			} else if (!effectiveRecipientHex.isEmpty()
					&& !effectiveRecipientHex.equalsIgnoreCase(getLocalAuthorHex())) {
				return;
			}
		}

		// ---- Live 1:1 & Group Full-Duplex Call Signals ----
		if (signalType == PulseVoiceSyncClient.SIGNAL_CALL_OFFER) {
			if (!callSessionId.isEmpty() && endedCallSessionIds.containsKey(callSessionId)) {
				return;
			}
			if (gid.equals(activeSessionGroupId) && callMode == CallMode.LIVE_1TO1
					&& (callState == CallState.RINGING_INCOMING || callState == CallState.ACTIVE)) {
				if (callState == CallState.RINGING_INCOMING) {
					String payloadId = getLocalAuthorHex() + "|" + safeLabel(getLocalDisplayName())
							+ "|" + verifiedActorHex + "|" + activeCallSessionId;
					byte[] ringWire = encodeMeshSignalPacket(gid.getBytes(),
							PulseVoiceSyncClient.SIGNAL_CALL_RINGING,
							payloadId, 0, verifiedActorHex, activeCallSessionId);
					sendMeshSignalToResolvedPeers(
							Collections.singletonList(senderContact.getId()), ringWire);
				}
				return;
			}
			if (isLiveCallInProgress() && !gid.equals(activeSessionGroupId)) {
				String payloadId = getLocalAuthorHex() + "||" + verifiedActorHex + "|" + callSessionId;
				sendSignal(gid, Collections.singletonList(senderContact.getId()),
						PulseVoiceSyncClient.SIGNAL_CALL_REJECT,
						payloadId, 1, verifiedActorHex, callSessionId);
				return;
			}
			if (callMode == CallMode.WALKIE_TALKIE) {
				endSession();
			}
			this.activeSessionGroupId = gid;
			this.activeCallSessionId = callSessionId;
			this.isGroupSession = false;
			this.callMode = CallMode.LIVE_1TO1;
			this.callState = CallState.RINGING_INCOMING;
			String resolvedName = !senderName.isEmpty()
					? senderName : resolveContactName(verifiedActorHex);
			this.callTitle = resolvedName;
			this.statusMessage = safeString(R.string.pulse_call_state_incoming, "Llamada entrante");
			this.callRingStartedMs = now;
			this.callConnectedMs = 0L;
			List<ContactId> rcpts = Collections.singletonList(senderContact.getId());
			this.activeRecipients = rcpts;
			liveParticipants.clear();
			String selfHex = getLocalAuthorHex();
			liveParticipants.put(selfHex, new LiveParticipant(selfHex, getLocalDisplayName(), now));
			liveParticipants.put(verifiedActorHex,
					new LiveParticipant(verifiedActorHex, resolvedName, now));
			String ringPayload = selfHex + "|" + safeLabel(getLocalDisplayName())
					+ "|" + verifiedActorHex + "|" + callSessionId;
			sendSignal(gid, rcpts, PulseVoiceSyncClient.SIGNAL_CALL_RINGING,
					ringPayload, 0, verifiedActorHex, callSessionId);
			showIncomingCallNotification(resolvedName, false);
			launchCallActivity();
			safeRecordEvent("VOICE", "Incoming 1:1 live call");
			notifyUi();
			return;
		} else if (signalType == PulseVoiceSyncClient.SIGNAL_CALL_RINGING) {
			if (gid.equals(activeSessionGroupId) && callState == CallState.RINGING_OUTGOING) {
				statusMessage = safeString(R.string.pulse_call_state_ringing, "Sonando...");
				notifyUi();
			}
			return;
		} else if (signalType == PulseVoiceSyncClient.SIGNAL_CALL_ANSWER) {
			if (gid.equals(activeSessionGroupId) && callMode == CallMode.LIVE_1TO1
					&& callState != CallState.ACTIVE) {
				callState = CallState.ACTIVE;
				callConnectedMs = now;
				statusMessage = safeString(R.string.pulse_call_state_connected, "Conectado");
				liveParticipants.putIfAbsent(verifiedActorHex,
						new LiveParticipant(verifiedActorHex, callTitle, now));
				startLiveAudioLoop(gid);
				safeRecordEvent("VOICE", "1:1 live call answered");
				notifyUi();
			}
			return;
		} else if (signalType == PulseVoiceSyncClient.SIGNAL_CALL_REJECT
				|| signalType == PulseVoiceSyncClient.SIGNAL_CALL_END) {
			if (gid.equals(activeSessionGroupId)
					&& (callMode == CallMode.LIVE_1TO1 || callMode == CallMode.LIVE_GROUP)) {
				statusMessage = signalType == PulseVoiceSyncClient.SIGNAL_CALL_REJECT
						? safeString(R.string.pulse_call_state_rejected, "Rechazada")
						: safeString(R.string.pulse_call_state_ended, "Finalizada");
				endLiveCall();
			}
			return;
		} else if (signalType == PulseVoiceSyncClient.SIGNAL_GROUP_CALL_JOIN) {
			String originActorHex = verifiedActorHex;
			if (verifiedPeerAuthorHex != null && !targetField.isEmpty()
					&& !targetField.equalsIgnoreCase(verifiedPeerAuthorHex)) {
				// Relayed group join: only accept when extra == 0 AND both relayer & origin are members
				if (extra != 0 || !isAuthorizedGroupSession(gid, targetField)) {
					return;
				}
				originActorHex = targetField;
			}
			if (originActorHex.equalsIgnoreCase(getLocalAuthorHex())) {
				return;
			}
			if (!callSessionId.isEmpty() && endedCallSessionIds.containsKey(callSessionId)) {
				return;
			}
			remoteActiveGroupCalls.put(toHex(gid.getBytes()), now);
			String name = !senderName.isEmpty()
					? senderName : resolveContactName(originActorHex);
			List<ContactId> allMembers = resolveGroupMemberRecipients(gid);
			if (senderContact != null && !allMembers.contains(senderContact.getId())) {
				allMembers.add(senderContact.getId());
			}
			// 3-node star-topology signaling relay (TTL: extra == 1 -> 0)
			if (verifiedPeerAuthorHex != null && extra == 1) {
				relayGroupSignalOneHop(gid, signalType, originActorHex, name,
						callSessionId, verifiedPeerAuthorHex, senderPeerId, allMembers, now);
			}
			if (gid.equals(activeSessionGroupId) && callMode == CallMode.LIVE_GROUP) {
				Set<ContactId> merged = new LinkedHashSet<>(activeRecipients);
				merged.addAll(allMembers);
				this.activeRecipients = new ArrayList<>(merged);
				liveParticipants.put(originActorHex,
						new LiveParticipant(originActorHex, name, now));
				notifyUi();
			} else if (!isLiveCallInProgress()) {
				if (callMode == CallMode.WALKIE_TALKIE) {
					endSession();
				}
				this.activeSessionGroupId = gid;
				this.activeCallSessionId = callSessionId;
				this.isGroupSession = true;
				this.callMode = CallMode.LIVE_GROUP;
				this.callState = CallState.RINGING_INCOMING;
				this.callTitle = safeString(R.string.pulse_group_call_title_incoming,
						"Llamada grupal de " + name, name);
				this.statusMessage = safeString(R.string.pulse_call_state_incoming, "Llamada entrante");
				this.callRingStartedMs = now;
				this.activeRecipients = allMembers;
				liveParticipants.clear();
				String selfHex = getLocalAuthorHex();
				liveParticipants.put(selfHex, new LiveParticipant(selfHex, getLocalDisplayName(), now));
				liveParticipants.put(originActorHex,
						new LiveParticipant(originActorHex, name, now));
				showIncomingCallNotification(name, true);
				launchCallActivity();
				notifyUi();
			}
			return;
		} else if (signalType == PulseVoiceSyncClient.SIGNAL_GROUP_CALL_LEAVE) {
			String originActorHex = verifiedActorHex;
			if (verifiedPeerAuthorHex != null && !targetField.isEmpty()
					&& !targetField.equalsIgnoreCase(verifiedPeerAuthorHex)) {
				// Relayed group leave: only accept when extra == 0 AND both relayer & origin are members
				if (extra != 0 || !isAuthorizedGroupSession(gid, targetField)) {
					return;
				}
				originActorHex = targetField;
			}
			if (originActorHex.equalsIgnoreCase(getLocalAuthorHex())) {
				return;
			}
			// 3-node star-topology signaling relay (TTL: extra == 1 -> 0)
			if (verifiedPeerAuthorHex != null && extra == 1) {
				List<ContactId> allMembers = resolveGroupMemberRecipients(gid);
				relayGroupSignalOneHop(gid, signalType, originActorHex, senderName,
						callSessionId, verifiedPeerAuthorHex, senderPeerId, allMembers, now);
			}
			if (gid.equals(activeSessionGroupId) && callMode == CallMode.LIVE_GROUP) {
				liveParticipants.remove(originActorHex);
				notifyUi();
			}
			return;
		} else if (signalType == PulseVoiceSyncClient.SIGNAL_CALL_KEEPALIVE) {
			if (extra == 1) {
				remoteActiveGroupCalls.put(toHex(gid.getBytes()), now);
			}
			if (gid.equals(activeSessionGroupId)
					&& (callMode == CallMode.LIVE_1TO1 || callMode == CallMode.LIVE_GROUP)) {
				LiveParticipant p = liveParticipants.get(verifiedActorHex);
				if (p != null) {
					p.lastSeenMs = now;
				} else {
					String name = !senderName.isEmpty()
							? senderName : resolveContactName(verifiedActorHex);
					liveParticipants.put(verifiedActorHex,
							new LiveParticipant(verifiedActorHex, name, now));
				}
			}
			return;
		}

		// ---- Walkie-Talkie & Group Floor Control Signals ----
		PulseGroupFloorController ctrl = groupControllers.get(toHex(gid.getBytes()));
		if (ctrl == null && groupSignal) {
			ctrl = ensureGroupControllerFromManager(gid);
		}
		if (signalType == PulseVoiceSyncClient.SIGNAL_PTT_START) {
			remoteTalking = true;
			activeSpeakerLabel = !senderName.isEmpty()
					? senderName : resolveContactName(verifiedActorHex);
		} else if (signalType == PulseVoiceSyncClient.SIGNAL_PTT_STOP) {
			remoteTalking = false;
			activeSpeakerLabel = "";
		} else if (ctrl != null) {
			switch (signalType) {
				case PulseVoiceSyncClient.SIGNAL_PARTICIPANT_JOIN:
					ctrl.join(verifiedActorHex, resolveContactName(verifiedActorHex), now);
					break;
				case PulseVoiceSyncClient.SIGNAL_PARTICIPANT_LEAVE:
					ctrl.leave(verifiedActorHex, now);
					break;
				case PulseVoiceSyncClient.SIGNAL_FLOOR_REQUEST: {
					long reqTs = parseLongOrDefault(embeddedMeta, now);
					ctrl.requestFloor(verifiedActorHex, reqTs, now);
					if (audioEngine.isTransmitting()
							&& !getLocalAuthorHex().equalsIgnoreCase(ctrl.getCurrentSpeakerId())) {
						audioEngine.stopTransmitting();
					}
					break;
				}
				case PulseVoiceSyncClient.SIGNAL_FLOOR_RELEASE:
					ctrl.releaseFloor(verifiedActorHex, now);
					break;
				case PulseVoiceSyncClient.SIGNAL_FLOOR_REVOKE:
					if (!ctrl.isAdmin(verifiedActorHex)) {
						return;
					}
					ctrl.adminRevokeFloor(verifiedActorHex, now);
					if (audioEngine.isTransmitting()) audioEngine.stopTransmitting();
					break;
				case PulseVoiceSyncClient.SIGNAL_ADMIN_MUTE:
					if (!ctrl.isAdmin(verifiedActorHex)) {
						return;
					}
					if ("*".equals(targetField)) {
						ctrl.adminMuteAll(verifiedActorHex, now);
						if (!ctrl.isLocalAdmin()) audioEngine.setMuted(true);
					} else {
						ctrl.adminSetMuted(verifiedActorHex, targetField, true, now);
						if (targetField.equalsIgnoreCase(getLocalAuthorHex())) {
							audioEngine.setMuted(true);
						}
					}
					break;
				case PulseVoiceSyncClient.SIGNAL_ADMIN_UNMUTE:
					if (!ctrl.isAdmin(verifiedActorHex)) {
						return;
					}
					ctrl.adminSetMuted(verifiedActorHex, targetField, false, now);
					if (targetField.equalsIgnoreCase(getLocalAuthorHex())) {
						audioEngine.setMuted(false);
					}
					break;
			}
			String sp = ctrl.getCurrentSpeakerName();
			activeSpeakerLabel = sp == null ? "" : sp;
			remoteTalking = sp != null && !getLocalAuthorHex().equalsIgnoreCase(ctrl.getCurrentSpeakerId());
		}
		notifyUi();
	}

	private void relayGroupSignalOneHop(GroupId gid, int signalType,
			String originActorHex, String senderName, String callSessionId,
			String relayingPeerAuthorHex, @Nullable String senderPeerId,
			Collection<ContactId> allMembers, long now) {
		String gidHex = toHex(gid.getBytes());
		String dedupKey = gidHex + ":" + signalType + ":"
				+ originActorHex.toLowerCase(Locale.US) + ":" + callSessionId;
		synchronized (groupSignalDedupCache) {
			Long prev = groupSignalDedupCache.get(dedupKey);
			if (prev != null && (now - prev) < GROUP_SIGNAL_DEDUP_WINDOW_MS) {
				return;
			}
			groupSignalDedupCache.put(dedupKey, now);
		}
		String relayTarget = originActorHex + "|" + safeLabel(senderName)
				+ "||" + callSessionId;
		byte[] relayWire = encodeMeshSignalPacket(
				gid.getBytes(), signalType, relayTarget, 0, "", callSessionId);
		Map<ContactId, PulsePeerNode> targetPeers = resolveMeshPeersForRecipients(allMembers);
		Set<String> relayedPeerIds = new HashSet<>();
		if (senderPeerId != null && !senderPeerId.isEmpty()) {
			relayedPeerIds.add(senderPeerId);
		}
		int relayedCount = 0;
		for (PulsePeerNode targetPeer : targetPeers.values()) {
			if (targetPeer == null || !targetPeer.isConnected()) continue;
			if (!relayedPeerIds.add(targetPeer.getPeerId())) continue;
			String targetHex = targetPeer.getVerifiedAuthorHex();
			if (targetHex.equalsIgnoreCase(relayingPeerAuthorHex)
					|| targetHex.equalsIgnoreCase(originActorHex)) {
				continue;
			}
			if (targetPeer.sendFrameSafe(PulseTunnelProtocol.FRAME_VOICE_SIGNAL, 0, relayWire)) {
				relayedCount++;
			}
		}
		if (relayedCount > 0) {
			safeLogI("Relayed group signal type=" + signalType
					+ " origin=" + originActorHex.substring(0, Math.min(8, originActorHex.length()))
					+ " toPeers=" + relayedCount);
		}
	}

	private void launchCallActivity() {
		try {
			Intent i = new Intent(app, PulseCallActivity.class);
			i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
					| Intent.FLAG_ACTIVITY_SINGLE_TOP
					| Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
			app.startActivity(i);
		} catch (Throwable e) {
			safeLogW("Direct PulseCallActivity launch deferred to notification: " + e.getMessage());
		}
	}

	private void showIncomingCallNotification(String callerName, boolean isGroup) {
		try {
			NotificationManager nm = (NotificationManager) app.getSystemService(Application.NOTIFICATION_SERVICE);
			if (nm == null) return;
			if (Build.VERSION.SDK_INT >= 26) {
				NotificationChannel ch = new NotificationChannel(
						LIVE_CALL_CHANNEL_ID,
						app.getString(R.string.pulse_live_call_title),
						NotificationManager.IMPORTANCE_HIGH);
				ch.setDescription(app.getString(R.string.pulse_live_call_channel_desc));
				nm.createNotificationChannel(ch);
			}
			Intent callIntent = new Intent(app, PulseCallActivity.class);
			callIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
			int flags = Build.VERSION.SDK_INT >= 23
					? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
					: PendingIntent.FLAG_UPDATE_CURRENT;
			PendingIntent fullScreenPi = PendingIntent.getActivity(app, 9042, callIntent, flags);

			Intent answerIntent = new Intent(app, PulseCallActivity.class);
			answerIntent.setAction(PulseCallActivity.ACTION_ANSWER_CALL);
			answerIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
					| Intent.FLAG_ACTIVITY_SINGLE_TOP
					| Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
			PendingIntent answerPi = PendingIntent.getActivity(app, 9043, answerIntent, flags);

			Intent declineIntent = new Intent(app, BriarService.class);
			declineIntent.setAction(BriarService.ACTION_DECLINE_CALL);
			PendingIntent declinePi = PendingIntent.getService(app, 9044, declineIntent, flags);

			String displayCaller = (callerName == null || callerName.isEmpty())
					? app.getString(R.string.pulse_live_call_title)
					: callerName;
			String text = isGroup
					? app.getString(R.string.pulse_call_notif_group, displayCaller)
					: app.getString(R.string.pulse_call_notif_1to1, displayCaller);

			boolean canUseFullScreen = Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent();
			if (!canUseFullScreen) {
				safeRecordEvent("VOICE", "Full-screen call intent not permitted; using CallStyle heads-up");
			}

			Notification notification;
			if (Build.VERSION.SDK_INT >= 31) {
				android.app.Person caller = new android.app.Person.Builder()
						.setName(displayCaller)
						.setImportant(true)
						.build();
				Notification.Builder nb = new Notification.Builder(app, LIVE_CALL_CHANNEL_ID)
						.setSmallIcon(R.drawable.ic_pulse_call)
						.setContentTitle(app.getString(R.string.pulse_live_call_title))
						.setContentText(text)
						.setCategory(Notification.CATEGORY_CALL)
						.setOngoing(true)
						.setAutoCancel(false)
						.setContentIntent(fullScreenPi)
						.setStyle(Notification.CallStyle.forIncomingCall(
								caller, declinePi, answerPi));
				if (canUseFullScreen) {
					nb.setFullScreenIntent(fullScreenPi, true);
				}
				notification = nb.build();
			} else {
				NotificationCompat.Builder b = new NotificationCompat.Builder(app, LIVE_CALL_CHANNEL_ID)
						.setSmallIcon(R.drawable.ic_pulse_call)
						.setContentTitle(app.getString(R.string.pulse_live_call_title))
						.setContentText(text)
						.setPriority(NotificationCompat.PRIORITY_HIGH)
						.setCategory(NotificationCompat.CATEGORY_CALL)
						.setOngoing(true)
						.setAutoCancel(false)
						.setContentIntent(fullScreenPi)
						.setFullScreenIntent(fullScreenPi, true)
						.addAction(R.drawable.ic_pulse_call,
								app.getString(R.string.pulse_call_accept), answerPi)
						.addAction(R.drawable.ic_pulse_call_end,
								app.getString(R.string.pulse_call_reject), declinePi);
				notification = b.build();
			}
			nm.notify(LIVE_CALL_NOTIFICATION_ID, notification);
		} catch (Throwable ignored) {
		}
	}

	private void cancelIncomingNotification() {
		try {
			NotificationManager nm = (NotificationManager) app.getSystemService(Application.NOTIFICATION_SERVICE);
			if (nm != null) nm.cancel(LIVE_CALL_NOTIFICATION_ID);
		} catch (Throwable ignored) {
		}
	}

	private static boolean isGroupSignalType(int signalType, int extra) {
		return signalType == PulseVoiceSyncClient.SIGNAL_GROUP_CALL_JOIN
				|| signalType == PulseVoiceSyncClient.SIGNAL_GROUP_CALL_LEAVE
				|| signalType == PulseVoiceSyncClient.SIGNAL_PARTICIPANT_JOIN
				|| signalType == PulseVoiceSyncClient.SIGNAL_PARTICIPANT_LEAVE
				|| signalType == PulseVoiceSyncClient.SIGNAL_FLOOR_REQUEST
				|| signalType == PulseVoiceSyncClient.SIGNAL_FLOOR_GRANT
				|| signalType == PulseVoiceSyncClient.SIGNAL_FLOOR_RELEASE
				|| signalType == PulseVoiceSyncClient.SIGNAL_FLOOR_REVOKE
				|| signalType == PulseVoiceSyncClient.SIGNAL_ADMIN_MUTE
				|| signalType == PulseVoiceSyncClient.SIGNAL_ADMIN_UNMUTE
				|| (signalType == PulseVoiceSyncClient.SIGNAL_CALL_KEEPALIVE && extra == 1);
	}

	private boolean isAuthorizedOneToOneSession(@Nullable ContactId senderContactId, GroupId gid) {
		if (senderContactId == null) return false;
		try {
			GroupId convId = messagingManager.getConversationId(senderContactId);
			return gid.equals(convId);
		} catch (Exception e) {
			return false;
		}
	}

	private boolean isAuthorizedGroupSession(GroupId gid, String authorHex) {
		if (authorHex == null || authorHex.isEmpty()) return false;
		try {
			PrivateGroup pg = privateGroupManager.getPrivateGroup(gid);
			if (pg == null || privateGroupManager.isDissolved(gid)) return false;
			Collection<GroupMember> members = privateGroupManager.getMembers(gid);
			if (members == null) return false;
			for (GroupMember m : members) {
				String mHex = toHex(m.getAuthor().getId().getBytes());
				if (authorHex.equalsIgnoreCase(mHex)) {
					return true;
				}
			}
		} catch (Exception ignored) {
		}
		return false;
	}

	private List<ContactId> resolveGroupMemberRecipients(GroupId gid) {
		List<ContactId> result = new ArrayList<>();
		String selfHex = getLocalAuthorHex();
		try {
			Collection<GroupMember> members = privateGroupManager.getMembers(gid);
			if (members == null) return result;
			for (GroupMember m : members) {
				String mHex = toHex(m.getAuthor().getId().getBytes());
				if (selfHex.equalsIgnoreCase(mHex)) continue;
				ContactId cid = m.getContactId();
				if (cid == null) {
					Contact c = findContactByAuthorHex(mHex);
					if (c != null) cid = c.getId();
				}
				if (cid != null && !result.contains(cid)) {
					result.add(cid);
				}
			}
		} catch (Exception ignored) {
		}
		return result;
	}

	@Nullable
	private PulseGroupFloorController ensureGroupControllerFromManager(GroupId gid) {
		try {
			PrivateGroup pg = privateGroupManager.getPrivateGroup(gid);
			if (pg == null) return null;
			String creatorHex = toHex(pg.getCreator().getId().getBytes());
			Map<String, String> memberNames = new LinkedHashMap<>();
			Collection<GroupMember> members = privateGroupManager.getMembers(gid);
			if (members != null) {
				for (GroupMember m : members) {
					memberNames.put(
							toHex(m.getAuthor().getId().getBytes()),
							m.getAuthor().getName());
				}
			}
			return getOrCreateGroupController(gid, creatorHex, memberNames);
		} catch (Exception e) {
			return null;
		}
	}

	@Nullable
	private Contact getContactOrNull(ContactId contactId) {
		try {
			return contactManager.getContact(contactId);
		} catch (Exception e) {
			return null;
		}
	}

	@Nullable
	private Contact findContactByAuthorHex(@Nullable String authorHex) {
		if (authorHex == null || authorHex.isEmpty()) return null;
		try {
			for (Contact c : contactManager.getContacts()) {
				String hex = toHex(c.getAuthor().getId().getBytes());
				if (authorHex.equalsIgnoreCase(hex)) {
					return c;
				}
			}
		} catch (Exception ignored) {
		}
		return null;
	}

	private String resolveSingleRecipientHex(@Nullable Collection<ContactId> recipients) {
		if (recipients == null || recipients.isEmpty()) return "";
		for (ContactId cid : recipients) {
			if (cid != null) {
				return resolveAuthorHexFromContactStrict(cid);
			}
		}
		return "";
	}

	private String resolveContactName(@Nullable String authorHex) {
		if (authorHex == null || authorHex.isEmpty()) return "Pulse";
		try {
			for (Contact c : contactManager.getContacts()) {
				String hex = toHex(c.getAuthor().getId().getBytes());
				if (authorHex.equalsIgnoreCase(hex)) {
					return c.getAlias() != null ? c.getAlias() : c.getAuthor().getName();
				}
			}
		} catch (Exception ignored) {
		}
		return authorHex.length() > 8 ? authorHex.substring(0, 8) : authorHex;
	}

	private String resolveAuthorHexFromContact(ContactId contactId) {
		String strict = resolveAuthorHexFromContactStrict(contactId);
		return strict.isEmpty() ? ("contact_" + contactId.getInt()) : strict;
	}

	private String resolveAuthorHexFromContactStrict(ContactId contactId) {
		try {
			Contact c = contactManager.getContact(contactId);
			if (c == null) return "";
			return toHex(c.getAuthor().getId().getBytes());
		} catch (Exception e) {
			return "";
		}
	}

	private static String[] splitSignalFields(String raw) {
		String[] out = new String[] { "", "", "", "" };
		if (raw == null || raw.isEmpty()) return out;
		String[] split = raw.split("\\|", -1);
		for (int i = 0; i < Math.min(split.length, out.length); i++) {
			out[i] = split[i];
		}
		return out;
	}

	private static long parseLongOrDefault(String s, long def) {
		if (s == null || s.isEmpty()) return def;
		try {
			return Long.parseLong(s);
		} catch (NumberFormatException e) {
			return def;
		}
	}

	private static String safeLabel(@Nullable String name) {
		if (name == null) return "";
		String clean = name.replace('|', ' ').trim();
		return clean.length() > 40 ? clean.substring(0, 40) : clean;
	}

	private String safeString(int resId, String fallback, Object... args) {
		try {
			String s = args.length > 0 ? app.getString(resId, args) : app.getString(resId);
			return s != null ? s : fallback;
		} catch (Throwable ignored) {
			return fallback;
		}
	}

	private void safeLogI(String msg) {
		try {
			Log.i(TAG, msg);
		} catch (Throwable ignored) {
		}
	}

	private void safeLogW(String msg) {
		try {
			Log.w(TAG, msg);
		} catch (Throwable ignored) {
		}
	}

	private void safeRecordEvent(String cat, String msg) {
		try {
			PulseDiagnosticsStore.recordEvent(app, cat, msg);
		} catch (Throwable ignored) {
		}
	}

	private static byte[] buildVoiceAad(byte[] gidBytes, int sampleRate,
			String authorHex, int ttl, byte frameType) {
		if (frameType == PulseTunnelProtocol.FRAME_VOICE_OPUS) {
			ByteBuffer buf = ByteBuffer.allocate(32 + 4 + 1);
			buf.put(gidBytes, 0, 32);
			buf.putInt(sampleRate);
			buf.put(frameType);
			return buf.array();
		}
		byte[] ab = (authorHex == null ? "" : authorHex).getBytes(StandardCharsets.UTF_8);
		ByteBuffer buf = ByteBuffer.allocate(32 + 4 + 2 + ab.length + 1 + 1);
		buf.put(gidBytes, 0, 32);
		buf.putInt(sampleRate);
		buf.putShort((short) ab.length);
		if (ab.length > 0) buf.put(ab);
		buf.put((byte) (ttl & 0xFF));
		buf.put(frameType);
		return buf.array();
	}

	static byte[] encodeEncryptedMeshVoicePacket(byte[] gidBytes, int sampleRate,
			byte[] framed, byte[] linkKey) throws GeneralSecurityException {
		byte[] sessionKey = PulseTunnelProtocol.VoiceCrypto.deriveSessionVoiceKey(linkKey, gidBytes);
		byte[] aad = buildVoiceAad(gidBytes, sampleRate, "", 0,
				PulseTunnelProtocol.FRAME_VOICE_OPUS);
		byte[] encrypted = PulseTunnelProtocol.VoiceCrypto.encryptVoicePayload(
				sessionKey, aad, framed);
		ByteBuffer buf = ByteBuffer.allocate(32 + 4 + encrypted.length);
		buf.put(gidBytes, 0, 32);
		buf.putInt(sampleRate);
		buf.put(encrypted);
		return buf.array();
	}

	static byte[] encodeEncryptedMeshLiveVoicePacket(byte[] gidBytes, int sampleRate,
			String authorHex, int ttl, byte[] framed, byte[] linkKey)
			throws GeneralSecurityException {
		byte[] sessionKey = PulseTunnelProtocol.VoiceCrypto.deriveSessionVoiceKey(linkKey, gidBytes);
		byte[] ab = (authorHex == null ? "" : authorHex).getBytes(StandardCharsets.UTF_8);
		byte[] aad = buildVoiceAad(gidBytes, sampleRate, authorHex, ttl,
				PulseTunnelProtocol.FRAME_VOICE_OPUS_LIVE);
		byte[] encrypted = PulseTunnelProtocol.VoiceCrypto.encryptVoicePayload(
				sessionKey, aad, framed);
		ByteBuffer buf = ByteBuffer.allocate(32 + 4 + 2 + ab.length + 1 + encrypted.length);
		buf.put(gidBytes, 0, 32);
		buf.putInt(sampleRate);
		buf.putShort((short) ab.length);
		if (ab.length > 0) buf.put(ab);
		buf.put((byte) (ttl & 0xFF));
		buf.put(encrypted);
		return buf.array();
	}

	static byte[] encodeMeshSignalPacket(byte[] gidBytes, int signalType,
			String targetHex, int extraInt,
			String recipientAuthorHex, String callSessionId) {
		byte[] tb = (targetHex == null ? "" : targetHex).getBytes(StandardCharsets.UTF_8);
		byte[] rb = (recipientAuthorHex == null ? "" : recipientAuthorHex)
				.getBytes(StandardCharsets.UTF_8);
		byte[] sb = (callSessionId == null ? "" : callSessionId)
				.getBytes(StandardCharsets.UTF_8);
		ByteBuffer buf = ByteBuffer.allocate(
				32 + 4 + 2 + tb.length + 4 + 2 + rb.length + 2 + sb.length);
		buf.put(gidBytes, 0, 32);
		buf.putInt(signalType);
		buf.putShort((short) tb.length);
		if (tb.length > 0) buf.put(tb);
		buf.putInt(extraInt);
		buf.putShort((short) rb.length);
		if (rb.length > 0) buf.put(rb);
		buf.putShort((short) sb.length);
		if (sb.length > 0) buf.put(sb);
		return buf.array();
	}

	private static String toHex(byte[] bytes) {
		StringBuilder sb = new StringBuilder(bytes.length * 2);
		for (byte b : bytes) sb.append(String.format(Locale.US, "%02x", b & 0xFF));
		return sb.toString();
	}

	private void notifyUi() {
		for (VoiceUiListener l : listeners) {
			l.onVoiceStateChanged();
		}
	}
}
