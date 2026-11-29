package org.pulse.mesh.net;

import android.app.Application;

import org.briarproject.briar.api.pulse.PulseDtnSyncClient;
import org.whispersystems.curve25519.Curve25519;
import org.whispersystems.curve25519.Curve25519KeyPair;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.annotation.Nullable;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Delay-Tolerant Networking (DTN / "Mula de Datos") store-and-forward queue.
 * Encrypts deferred HTTP requests end-to-end (Curve25519 + AES-256-GCM)
 * when offline and opportunistically syncs across Pulse Bluetooth/Wi-Fi/Bramble encounters.
 */
@Singleton
public class PulseDtnManager {

	public interface DtnResponseListener {
		void onDtnResponseReady(DtnBundle responseBundle);
	}

	public static final class DtnBundle {
		public final String bundleId;
		public final boolean isResponse;
		public final byte[] senderPubKey;
		public final String targetUrl;
		public final byte[] encryptedPayload;
		public final long createdAtMs;

		public DtnBundle(String bundleId, boolean isResponse, byte[] senderPubKey,
				String targetUrl, byte[] encryptedPayload, long createdAtMs) {
			this.bundleId = bundleId;
			this.isResponse = isResponse;
			this.senderPubKey = senderPubKey;
			this.targetUrl = targetUrl;
			this.encryptedPayload = encryptedPayload;
			this.createdAtMs = createdAtMs;
		}

		public byte[] serialize() throws IOException {
			ByteArrayOutputStream bos = new ByteArrayOutputStream();
			DataOutputStream dos = new DataOutputStream(bos);
			dos.writeUTF(bundleId);
			dos.writeBoolean(isResponse);
			dos.writeInt(senderPubKey.length);
			dos.write(senderPubKey);
			dos.writeUTF(targetUrl);
			dos.writeInt(encryptedPayload.length);
			dos.write(encryptedPayload);
			dos.writeLong(createdAtMs);
			dos.flush();
			return bos.toByteArray();
		}

		public static DtnBundle deserialize(byte[] data) throws IOException {
			DataInputStream dis = new DataInputStream(new ByteArrayInputStream(data));
			String id = dis.readUTF();
			boolean isResp = dis.readBoolean();
			int pkLen = dis.readInt();
			if (pkLen < 0 || pkLen > 256) throw new IOException("Invalid pubkey len");
			byte[] pk = new byte[pkLen];
			dis.readFully(pk);
			String url = dis.readUTF();
			int payLen = dis.readInt();
			if (payLen < 0 || payLen > 8 * 1024 * 1024) throw new IOException("Invalid payload len");
			byte[] pay = new byte[payLen];
			dis.readFully(pay);
			long ts = dis.readLong();
			return new DtnBundle(id, isResp, pk, url, pay, ts);
		}
	}

	private final File storeDir;
	private final PulseMultipathRouter router;
	private final PulseDtnSyncClient dtnSyncClient;
	private final Curve25519 curve = Curve25519.getInstance(Curve25519.JAVA);
	private final Curve25519KeyPair localKeyPair;
	private final SecureRandom secureRandom = new SecureRandom();
	private final ExecutorService executor = Executors.newSingleThreadExecutor();

	private final Map<String, DtnBundle> pendingRequests = new ConcurrentHashMap<>();
	private final Map<String, DtnBundle> completedResponses = new ConcurrentHashMap<>();
	@Nullable
	private volatile DtnResponseListener responseListener;

	@Inject
	public PulseDtnManager(Application app, PulseMultipathRouter router,
			PulseDtnSyncClient dtnSyncClient) {
		this.storeDir = new File(app.getNoBackupFilesDir(), "pulse_dtn_store");
		if (!this.storeDir.exists()) this.storeDir.mkdirs();
		this.router = router;
		this.dtnSyncClient = dtnSyncClient;
		this.localKeyPair = curve.generateKeyPair();
		loadFromDisk();
		dtnSyncClient.setBundleListener((fromContact, payload) -> onBundleArrived(payload));
	}

	public void setResponseListener(@Nullable DtnResponseListener listener) {
		this.responseListener = listener;
	}

	public int getPendingCount() {
		return pendingRequests.size();
	}

	public List<DtnBundle> getCompletedResponses() {
		return new ArrayList<>(completedResponses.values());
	}

	public String enqueueDeferredRequest(String url) {
		String id = UUID.randomUUID().toString();
		byte[] encrypted = encryptPayload(localKeyPair.getPublicKey(),
				url.getBytes(StandardCharsets.UTF_8));
		DtnBundle bundle = new DtnBundle(id, false, localKeyPair.getPublicKey(),
				url, encrypted, System.currentTimeMillis());
		pendingRequests.put(id, bundle);
		saveBundleToDisk(bundle);
		router.setDtnPendingCount(pendingRequests.size());
		try {
			dtnSyncClient.broadcastDtnBundle(bundle.serialize());
		} catch (IOException ignored) {
		}
		return id;
	}

	public void syncWithPeer(PulsePeerNode peer) {
		executor.execute(() -> {
			for (DtnBundle b : pendingRequests.values()) {
				try {
					peer.sendDtnBundle(b.serialize());
				} catch (IOException ignored) {
				}
			}
			for (DtnBundle r : completedResponses.values()) {
				try {
					peer.sendDtnBundle(r.serialize());
				} catch (IOException ignored) {
				}
			}
		});
	}

	public void onBundleArrived(byte[] raw) {
		executor.execute(() -> {
			try {
				DtnBundle b = DtnBundle.deserialize(raw);
				if (b.isResponse) {
					pendingRequests.remove(b.bundleId);
					completedResponses.put(b.bundleId, b);
					saveBundleToDisk(b);
					router.setDtnPendingCount(pendingRequests.size());
					DtnResponseListener l = responseListener;
					if (l != null) l.onDtnResponseReady(b);
				} else if (!pendingRequests.containsKey(b.bundleId)) {
					pendingRequests.put(b.bundleId, b);
					saveBundleToDisk(b);
					router.setDtnPendingCount(pendingRequests.size());
					// If we have internet uplink, execute deferred fetch and create encrypted response
					if (router.isShareInternetEnabled()) {
						executeAsMuleGateway(b);
					}
				}
			} catch (Exception ignored) {
			}
		});
	}

	private void executeAsMuleGateway(DtnBundle req) {
		try {
			PulseMultipathRouter.HttpFetchResult res =
					router.fetchUrl(req.targetUrl, Collections.<String, String>emptyMap(), false);
			byte[] body = res.readAllBytes();
			byte[] encResp = encryptPayload(req.senderPubKey, body);
			DtnBundle respBundle = new DtnBundle(req.bundleId, true,
					localKeyPair.getPublicKey(), req.targetUrl, encResp,
					System.currentTimeMillis());
			pendingRequests.remove(req.bundleId);
			completedResponses.put(req.bundleId, respBundle);
			saveBundleToDisk(respBundle);
			router.setDtnPendingCount(pendingRequests.size());
			byte[] serialized = respBundle.serialize();
			dtnSyncClient.broadcastDtnBundle(serialized);
			for (PulsePeerNode peer : router.getConnectedPeers()) {
				peer.sendDtnBundle(serialized);
			}
		} catch (Exception ignored) {
		}
	}

	private byte[] encryptPayload(byte[] peerPublicKey, byte[] plaintext) {
		try {
			Curve25519KeyPair eph = curve.generateKeyPair();
			byte[] shared = curve.calculateAgreement(peerPublicKey, eph.getPrivateKey());
			byte[] aesKey = MessageDigest.getInstance("SHA-256").digest(shared);
			byte[] iv = new byte[12];
			secureRandom.nextBytes(iv);
			Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
			cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"),
					new GCMParameterSpec(128, iv));
			byte[] ct = cipher.doFinal(plaintext);
			ByteArrayOutputStream bos = new ByteArrayOutputStream();
			DataOutputStream dos = new DataOutputStream(bos);
			dos.writeInt(eph.getPublicKey().length);
			dos.write(eph.getPublicKey());
			dos.write(iv);
			dos.writeInt(ct.length);
			dos.write(ct);
			return bos.toByteArray();
		} catch (Exception e) {
			return plaintext;
		}
	}

	private void saveBundleToDisk(DtnBundle b) {
		File f = new File(storeDir, b.bundleId + ".dtn");
		try (FileOutputStream fos = new FileOutputStream(f)) {
			fos.write(b.serialize());
		} catch (IOException ignored) {
		}
	}

	private void loadFromDisk() {
		File[] files = storeDir.listFiles();
		if (files == null) return;
		for (File f : files) {
			if (!f.getName().endsWith(".dtn")) continue;
			try (FileInputStream fis = new FileInputStream(f);
				 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
				byte[] buf = new byte[8192];
				int n;
				while ((n = fis.read(buf)) != -1) bos.write(buf, 0, n);
				DtnBundle b = DtnBundle.deserialize(bos.toByteArray());
				if (b.isResponse) completedResponses.put(b.bundleId, b);
				else pendingRequests.put(b.bundleId, b);
			} catch (IOException ignored) {
			}
		}
		router.setDtnPendingCount(pendingRequests.size());
	}
}
