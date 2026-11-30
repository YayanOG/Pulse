package org.pulse.mesh.voice;

import android.app.Application;

import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.event.Event;
import org.briarproject.bramble.api.event.EventBus;
import org.briarproject.bramble.api.event.EventListener;
import org.briarproject.bramble.api.identity.IdentityManager;
import org.briarproject.bramble.api.sync.GroupId;
import org.briarproject.briar.api.pulse.PulseVoiceEvent;
import org.briarproject.briar.api.pulse.PulseVoiceSyncClient;
import org.pulse.mesh.net.PulseBatteryManager;
import org.pulse.mesh.net.PulseMeshCoordinator;
import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.net.PulsePeerNode;
import org.pulse.mesh.net.PulseTunnelProtocol;
import org.pulse.mesh.settings.PulsePreferences;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Coordinates 1:1 Opus Walkie-Talkie and Managed Group Voice Floor Control sessions.
 * Streams real-time 20ms Opus frames over direct Pulse Mesh links (Bluetooth Classic EDR,
 * BLE L2CAP, Wi-Fi Direct) AND falls back cleanly to Bramble {@link PulseVoiceSyncClient}
 * bursts over Bluetooth Bramble, LAN, or Tor when no direct mesh socket is open.
 */
@Singleton
public class PulseVoiceSessionManager implements EventListener, PulseMeshCoordinator.MeshFrameListener {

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

	private final CopyOnWriteArrayList<VoiceUiListener> listeners = new CopyOnWriteArrayList<>();
	private final Map<String, PulseGroupFloorController> groupControllers = new ConcurrentHashMap<>();
	private final ByteArrayOutputStream burstBuffer = new ByteArrayOutputStream(24_576);
	private volatile long burstStartMs = 0L;
	private volatile int burstFrames = 0;

	@Nullable
	private volatile GroupId activeSessionGroupId;
	private volatile List<ContactId> activeRecipients = Collections.emptyList();
	private volatile boolean isGroupSession = false;
	private volatile String statusMessage = "";
	private volatile String activeSpeakerLabel = "";
	private volatile boolean remoteTalking = false;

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
			IdentityManager identityManager) {
		this.app = app;
		this.audioEngine = audioEngine;
		this.voiceSyncClient = voiceSyncClient;
		this.meshCoordinator = meshCoordinator;
		this.router = router;
		this.batteryManager = batteryManager;
		this.pulsePreferences = pulsePreferences;
		this.identityManager = identityManager;
		eventBus.addListener(this);
		meshCoordinator.addFrameListener(this);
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

	public void configureAudioFromPrefs() {
		audioEngine.configure(
				pulsePreferences.getOpusBitrateKbps(),
				pulsePreferences.isOpusDtxFecEnabled(),
				pulsePreferences.isWalkieSpeakerDefault()
		);
	}

	public String getLocalAuthorHex() {
		try {
			byte[] b = identityManager.getLocalAuthor().getId().getBytes();
			StringBuilder sb = new StringBuilder(b.length * 2);
			for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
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

	public void startOneToOneWalkieTalkie(ContactId contactId, GroupId conversationGroupId) {
		configureAudioFromPrefs();
		this.activeSessionGroupId = conversationGroupId;
		this.activeRecipients = Collections.singletonList(contactId);
		this.isGroupSession = false;
		this.batteryManager.setVoiceActive(true);
		notifyUi();
	}

	public void startGroupVoiceSession(GroupId groupId, List<ContactId> pulseMembers,
			String creatorAuthorHex, Map<String, String> memberNames) {
		configureAudioFromPrefs();
		PulseGroupFloorController ctrl = getOrCreateGroupController(groupId, creatorAuthorHex, memberNames);
		this.activeSessionGroupId = groupId;
		this.activeRecipients = pulseMembers;
		this.isGroupSession = true;
		this.batteryManager.setVoiceActive(true);
		sendSignal(groupId, pulseMembers, PulseVoiceSyncClient.SIGNAL_PARTICIPANT_JOIN,
				getLocalAuthorHex(), 0);
		notifyUi();
	}

	public void beginTalking() {
		GroupId gid = activeSessionGroupId;
		if (gid == null) return;
		configureAudioFromPrefs();
		if (isGroupSession) {
			PulseGroupFloorController ctrl = groupControllers.get(toHex(gid.getBytes()));
			if (ctrl != null) {
				boolean granted = ctrl.requestFloor(getLocalAuthorHex(), System.currentTimeMillis());
				sendSignal(gid, activeRecipients, PulseVoiceSyncClient.SIGNAL_FLOOR_REQUEST,
						getLocalAuthorHex(), granted ? 1 : 0);
				if (!granted) {
					statusMessage = "En cola para hablar";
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
			burstStartMs = System.currentTimeMillis();
			burstFrames = 0;
		}
		audioEngine.startTransmitting((framedPacket, codecId, bitrateKbps, sampleRate) -> {
			// 1. Live low-latency Opus frames over connected Pulse mesh peers
			byte[] wire = encodeMeshVoicePacket(gid.getBytes(), sampleRate, framedPacket);
			int liveDelivered = 0;
			for (PulsePeerNode peer : router.getConnectedPeers()) {
				if (peer.isConnected()) {
					peer.sendFrameSafe(PulseTunnelProtocol.FRAME_VOICE_OPUS, 0, wire);
					liveDelivered++;
				}
			}
			// 2. Only accumulate Bramble sync burst when NO live mesh socket is open (prevents echo/double playback)
			if (liveDelivered == 0) {
				synchronized (burstBuffer) {
					if (burstBuffer.size() + 2 + framedPacket.length > 20_480) {
						flushBurstLocked(gid, codecId, bitrateKbps, sampleRate);
					}
					burstBuffer.write((framedPacket.length >>> 8) & 0xFF);
					burstBuffer.write(framedPacket.length & 0xFF);
					burstBuffer.write(framedPacket, 0, framedPacket.length);
					burstFrames++;
				}
			}
		});
		notifyUi();
	}

	public void stopTalking() {
		audioEngine.stopTransmitting();
		GroupId gid = activeSessionGroupId;
		if (gid != null) {
			synchronized (burstBuffer) {
				if (burstBuffer.size() > 0) {
					int br = pulsePreferences.getOpusBitrateKbps();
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
		remoteTalking = false;
		activeSpeakerLabel = "";
		statusMessage = "";
		batteryManager.setVoiceActive(false);
		notifyUi();
	}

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
			return "Wi-Fi Direct + Opus";
		}
		if (snap.linkSummary == PulseMultipathRouter.ActiveLinkSummary.BLUETOOTH_ONLY) {
			return "Bluetooth Mesh + Opus";
		}
		return "Bramble Sync (BT/LAN/Tor)";
	}

	private void flushBurstLocked(GroupId gid, int codecId, int bitrateKbps, int sampleRate) {
		byte[] bytes = burstBuffer.toByteArray();
		burstBuffer.reset();
		int dur = Math.max(20, (int) (System.currentTimeMillis() - burstStartMs));
		burstStartMs = System.currentTimeMillis();
		burstFrames = 0;
		if (bytes.length > 0 && !activeRecipients.isEmpty()) {
			voiceSyncClient.sendVoiceBurst(activeRecipients, gid,
					codecId, bitrateKbps, sampleRate, dur, bytes);
		}
	}

	private void sendSignal(GroupId gid, Collection<ContactId> recipients,
			int signalType, String targetAuthorHex, int extraInt) {
		byte[] meshWire = encodeMeshSignalPacket(gid.getBytes(), signalType, targetAuthorHex, extraInt);
		for (PulsePeerNode peer : router.getConnectedPeers()) {
			peer.sendFrameSafe(PulseTunnelProtocol.FRAME_VOICE_SIGNAL, 0, meshWire);
		}
		if (!recipients.isEmpty()) {
			voiceSyncClient.sendSignal(recipients, gid, signalType, targetAuthorHex, extraInt);
		}
	}

	@Override
	public void onVoiceSignal(PulsePeerNode peer, int streamId, byte[] payload) {
		try {
			ByteBuffer buf = ByteBuffer.wrap(payload);
			byte[] gidBytes = new byte[32];
			buf.get(gidBytes);
			int signalType = buf.getInt();
			int tLen = buf.getShort() & 0xFFFF;
			byte[] tb = new byte[tLen];
			buf.get(tb);
			String targetHex = new String(tb, StandardCharsets.UTF_8);
			int extra = buf.getInt();
			handleVoiceSignal(new GroupId(gidBytes), signalType, targetHex, extra);
		} catch (Exception ignored) {
		}
	}

	@Override
	public void onVoiceOpus(PulsePeerNode peer, int streamId, byte[] payload) {
		try {
			ByteBuffer buf = ByteBuffer.wrap(payload);
			byte[] gidBytes = new byte[32];
			buf.get(gidBytes);
			int sampleRate = buf.getInt();
			byte[] framed = new byte[buf.remaining()];
			buf.get(framed);
			if (activeSessionGroupId != null && activeSessionGroupId.equals(new GroupId(gidBytes))) {
				audioEngine.feedIncomingPacket(framed, sampleRate);
			}
		} catch (Exception ignored) {
		}
	}

	@Override
	public void eventOccurred(Event e) {
		if (e instanceof PulseVoiceEvent) {
			PulseVoiceEvent ve = (PulseVoiceEvent) e;
			if (ve.getKind() == PulseVoiceEvent.KIND_SIGNAL) {
				handleVoiceSignal(ve.getSessionGroupId(), ve.getSignalType(),
						ve.getTargetAuthorIdHex(), ve.getExtraInt());
			} else if (ve.getKind() == PulseVoiceEvent.KIND_VOICE_BURST) {
				// Only play Bramble burst if not already streaming live or whenever in session
				if (activeSessionGroupId != null
						&& activeSessionGroupId.equals(ve.getSessionGroupId())) {
					playBurstPackets(ve.getOpusPayload(), ve.getSampleRate());
				}
			}
		}
	}

	private void playBurstPackets(byte[] packed, int sampleRate) {
		int pos = 0;
		while (pos + 2 <= packed.length) {
			int len = ((packed[pos] & 0xFF) << 8) | (packed[pos + 1] & 0xFF);
			pos += 2;
			if (len <= 0 || pos + len > packed.length) break;
			byte[] pkt = new byte[len];
			System.arraycopy(packed, pos, pkt, 0, len);
			pos += len;
			audioEngine.feedIncomingPacket(pkt, sampleRate);
		}
	}

	private void handleVoiceSignal(GroupId gid, int signalType, String targetHex, int extra) {
		long now = System.currentTimeMillis();
		PulseGroupFloorController ctrl = groupControllers.get(toHex(gid.getBytes()));
		if (signalType == PulseVoiceSyncClient.SIGNAL_PTT_START) {
			remoteTalking = true;
			activeSpeakerLabel = targetHex;
		} else if (signalType == PulseVoiceSyncClient.SIGNAL_PTT_STOP) {
			remoteTalking = false;
			activeSpeakerLabel = "";
		} else if (ctrl != null) {
			switch (signalType) {
				case PulseVoiceSyncClient.SIGNAL_PARTICIPANT_JOIN:
					ctrl.join(targetHex, targetHex.substring(0, Math.min(8, targetHex.length())), now);
					break;
				case PulseVoiceSyncClient.SIGNAL_PARTICIPANT_LEAVE:
					ctrl.leave(targetHex, now);
					break;
				case PulseVoiceSyncClient.SIGNAL_FLOOR_REQUEST:
					ctrl.requestFloor(targetHex, now);
					break;
				case PulseVoiceSyncClient.SIGNAL_FLOOR_RELEASE:
					ctrl.releaseFloor(targetHex, now);
					break;
				case PulseVoiceSyncClient.SIGNAL_FLOOR_REVOKE:
					ctrl.adminRevokeFloor(targetHex, now);
					if (audioEngine.isTransmitting()) audioEngine.stopTransmitting();
					break;
				case PulseVoiceSyncClient.SIGNAL_ADMIN_MUTE:
					if ("*".equals(targetHex)) {
						ctrl.adminMuteAll(getLocalAuthorHex(), now);
						if (!ctrl.isLocalAdmin()) audioEngine.setMuted(true);
					} else {
						ctrl.adminSetMuted(targetHex, targetHex, true, now);
						if (targetHex.equals(getLocalAuthorHex())) audioEngine.setMuted(true);
					}
					break;
				case PulseVoiceSyncClient.SIGNAL_ADMIN_UNMUTE:
					ctrl.adminSetMuted(targetHex, targetHex, false, now);
					if (targetHex.equals(getLocalAuthorHex())) audioEngine.setMuted(false);
					break;
			}
			String sp = ctrl.getCurrentSpeakerName();
			activeSpeakerLabel = sp == null ? "" : sp;
			remoteTalking = sp != null && !getLocalAuthorHex().equals(ctrl.getCurrentSpeakerId());
		}
		notifyUi();
	}

	private static byte[] encodeMeshVoicePacket(byte[] gidBytes, int sampleRate, byte[] framed) {
		ByteBuffer buf = ByteBuffer.allocate(32 + 4 + framed.length);
		buf.put(gidBytes, 0, 32);
		buf.putInt(sampleRate);
		buf.put(framed);
		return buf.array();
	}

	private static byte[] encodeMeshSignalPacket(byte[] gidBytes, int signalType,
			String targetHex, int extraInt) {
		byte[] tb = targetHex.getBytes(StandardCharsets.UTF_8);
		ByteBuffer buf = ByteBuffer.allocate(32 + 4 + 2 + tb.length + 4);
		buf.put(gidBytes, 0, 32);
		buf.putInt(signalType);
		buf.putShort((short) tb.length);
		buf.put(tb);
		buf.putInt(extraInt);
		return buf.array();
	}

	private static String toHex(byte[] bytes) {
		StringBuilder sb = new StringBuilder(bytes.length * 2);
		for (byte b : bytes) sb.append(String.format("%02x", b & 0xFF));
		return sb.toString();
	}

	private void notifyUi() {
		for (VoiceUiListener l : listeners) {
			l.onVoiceStateChanged();
		}
	}
}
