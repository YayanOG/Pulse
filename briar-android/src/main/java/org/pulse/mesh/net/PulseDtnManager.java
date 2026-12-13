package org.pulse.mesh.net;

import android.app.Application;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Log;

import org.briarproject.briar.api.pulse.PulseDtnSyncClient;
import org.pulse.mesh.community.PrivateNetworkFirewall;
import org.pulse.mesh.diagnostics.PulseDiagnosticsStore;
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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import javax.annotation.Nullable;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.net.SocketFactory;

import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Delay-Tolerant Networking (DTN / "Mula de Datos") store-and-forward queue.
 * Encrypts deferred HTTP requests end-to-end (Curve25519 + AES-256-GCM)
 * when offline and opportunistically syncs across Pulse Bluetooth/Wi-Fi/Bramble encounters.
 */
@Singleton
public class PulseDtnManager {

	private static final String TAG = "PulseDTN";

	public static final long DEFAULT_TTL_MS = 48L * 60L * 60L * 1000L;
	public static final long MAX_TTL_MS = 72L * 60L * 60L * 1000L;
	public static final int DEFAULT_MAX_HOPS = 6;
	public static final int MAX_HOPS_LIMIT = 12;
	public static final long DEFAULT_MAX_STORE_BYTES = 20L * 1024L * 1024L;
	public static final int DEFAULT_MAX_STORED_BUNDLES = 100;
	public static final int MAX_MULE_RESPONSE_BYTES = 384 * 1024;
	private static final int MAX_REDIRECTS = 5;

	private static final String IDENTITY_KEY_FILE = "dtn_identity.key";
	private static final byte KEY_FORMAT_RAW = 0x01;
	private static final byte KEY_FORMAT_KEYSTORE_GCM = 0x02;
	private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
	private static final String DTN_KEY_ALIAS = "pulse_dtn_identity_wrap_v1";
	private static final String AES_GCM = "AES/GCM/NoPadding";
	private static final int GCM_TAG_BITS = 128;

	private static final Pattern STRICT_UUID_PATTERN = Pattern.compile(
			"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

	public interface DtnResponseListener {
		void onDtnResponseReady(DtnBundle responseBundle);
	}

	public static boolean isValidBundleId(@Nullable String bundleId) {
		return bundleId != null && STRICT_UUID_PATTERN.matcher(bundleId).matches();
	}

	public static final class DtnBundle {
		public final String bundleId;
		public final boolean isResponse;
		public final byte[] senderPubKey;
		public final String targetUrl;
		public final byte[] encryptedPayload;
		public final long createdAtMs;
		public final long ttlExpiresAtMs;
		public final int maxHops;

		public DtnBundle(String bundleId, boolean isResponse, byte[] senderPubKey,
				String targetUrl, byte[] encryptedPayload, long createdAtMs) {
			this(bundleId, isResponse, senderPubKey, targetUrl, encryptedPayload,
					createdAtMs, createdAtMs + DEFAULT_TTL_MS, DEFAULT_MAX_HOPS);
		}

		public DtnBundle(String bundleId, boolean isResponse, byte[] senderPubKey,
				String targetUrl, byte[] encryptedPayload, long createdAtMs,
				long ttlExpiresAtMs, int maxHops) {
			if (!isValidBundleId(bundleId)) {
				throw new IllegalArgumentException("Invalid DTN bundleId");
			}
			this.bundleId = bundleId;
			this.isResponse = isResponse;
			this.senderPubKey = senderPubKey;
			this.targetUrl = targetUrl;
			this.encryptedPayload = encryptedPayload;
			this.createdAtMs = createdAtMs;
			long maxExpiry = createdAtMs + MAX_TTL_MS;
			this.ttlExpiresAtMs = Math.min(ttlExpiresAtMs, maxExpiry);
			this.maxHops = Math.max(0, Math.min(maxHops, MAX_HOPS_LIMIT));
		}

		public boolean isExpired(long nowMs) {
			return nowMs >= ttlExpiresAtMs;
		}

		public DtnBundle withDecrementedHops() {
			return new DtnBundle(bundleId, isResponse, senderPubKey, targetUrl,
					encryptedPayload, createdAtMs, ttlExpiresAtMs,
					Math.max(0, maxHops - 1));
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
			dos.writeLong(ttlExpiresAtMs);
			dos.writeInt(maxHops);
			dos.flush();
			return bos.toByteArray();
		}

		public static DtnBundle deserialize(byte[] data) throws IOException {
			if (data == null || data.length == 0) {
				throw new IOException("Empty DTN bundle bytes");
			}
			DataInputStream dis = new DataInputStream(new ByteArrayInputStream(data));
			String id = dis.readUTF();
			if (!isValidBundleId(id)) {
				throw new IOException("Invalid DTN bundleId");
			}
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
			long ttl = ts + DEFAULT_TTL_MS;
			int hops = DEFAULT_MAX_HOPS;
			if (dis.available() >= 12) {
				ttl = dis.readLong();
				hops = dis.readInt();
			}
			return new DtnBundle(id, isResp, pk, url, pay, ts, ttl, hops);
		}
	}

	@Nullable
	private final Application app;
	private final File storeDir;
	private final PulseMultipathRouter router;
	private final PulseDtnSyncClient dtnSyncClient;
	private final PrivateNetworkFirewall firewall;
	private final OkHttpClient muleHttpClient;
	private final int maxStoredBundles;
	private final long maxStoreBytes;
	private final Curve25519 curve = Curve25519.getInstance(Curve25519.JAVA);
	private final byte[] localPublicKey;
	private final byte[] localPrivateKey;
	private final SecureRandom secureRandom = new SecureRandom();
	private final ExecutorService executor = Executors.newSingleThreadExecutor();
	private final Object diskLock = new Object();

	private final Map<String, DtnBundle> pendingRequests = new ConcurrentHashMap<>();
	private final Map<String, DtnBundle> completedResponses = new ConcurrentHashMap<>();
	private final Map<String, Set<String>> syncedBundlesByPeer = new ConcurrentHashMap<>();
	private final Set<PulsePeerNode> disconnectHookedPeers =
			Collections.newSetFromMap(new WeakHashMap<>());
	@Nullable
	private volatile DtnResponseListener responseListener;

	@Inject
	public PulseDtnManager(Application app, PulseMultipathRouter router,
			PulseDtnSyncClient dtnSyncClient) {
		this(app, new File(app.getNoBackupFilesDir(), "pulse_dtn_store"),
				router, dtnSyncClient, new PrivateNetworkFirewall(),
				DEFAULT_MAX_STORED_BUNDLES, DEFAULT_MAX_STORE_BYTES);
	}

	PulseDtnManager(File storeDir, PulseMultipathRouter router,
			PulseDtnSyncClient dtnSyncClient, PrivateNetworkFirewall firewall,
			int maxStoredBundles, long maxStoreBytes) {
		this(null, storeDir, router, dtnSyncClient, firewall,
				maxStoredBundles, maxStoreBytes);
	}

	private PulseDtnManager(@Nullable Application app, File storeDir,
			PulseMultipathRouter router, PulseDtnSyncClient dtnSyncClient,
			PrivateNetworkFirewall firewall, int maxStoredBundles,
			long maxStoreBytes) {
		this.app = app;
		this.storeDir = storeDir;
		if (!this.storeDir.exists()) {
			//noinspection ResultOfMethodCallIgnored
			this.storeDir.mkdirs();
		}
		this.router = router;
		this.dtnSyncClient = dtnSyncClient;
		this.firewall = firewall;
		this.maxStoredBundles = Math.max(1, maxStoredBundles);
		this.maxStoreBytes = Math.max(4096L, maxStoreBytes);
		this.muleHttpClient = buildMuleHttpClient(firewall);

		byte[][] identity = loadOrCreateIdentityKeyPair(this.storeDir);
		this.localPublicKey = identity[0];
		this.localPrivateKey = identity[1];

		loadFromDisk();
		dtnSyncClient.setBundleListener((fromContact, payload) -> onBundleArrived(payload));
		if (app != null) {
			dtnSyncClient.setDiagnosticListener((category, message) ->
					PulseDiagnosticsStore.recordEvent(app, category, message));
		}
	}

	private static OkHttpClient buildMuleHttpClient(PrivateNetworkFirewall firewall) {
		Dns safeDns = hostname -> {
			try {
				firewall.validateHostAndPort(hostname, 443);
				InetAddress[] addrs = InetAddress.getAllByName(hostname);
				if (addrs == null || addrs.length == 0) {
					throw new UnknownHostException("No addresses for " + hostname);
				}
				for (InetAddress addr : addrs) {
					firewall.validateAddress(addr);
				}
				return Arrays.asList(addrs);
			} catch (SecurityException se) {
				UnknownHostException uhe = new UnknownHostException(se.getMessage());
				uhe.initCause(se);
				throw uhe;
			}
		};
		return new OkHttpClient.Builder()
				.dns(safeDns)
				.socketFactory(new FirewallSocketFactory(firewall))
				.followRedirects(false)
				.followSslRedirects(false)
				.connectTimeout(15, TimeUnit.SECONDS)
				.readTimeout(30, TimeUnit.SECONDS)
				.build();
	}

	private static final class FirewallSocketFactory extends SocketFactory {
		private final PrivateNetworkFirewall firewall;

		FirewallSocketFactory(PrivateNetworkFirewall firewall) {
			this.firewall = firewall;
		}

		@Override
		public Socket createSocket() {
			return new FirewallSocket(firewall);
		}

		@Override
		public Socket createSocket(String host, int port) throws IOException {
			firewall.validateHostAndPort(host, port);
			InetAddress[] addrs = InetAddress.getAllByName(host);
			if (addrs.length == 0) throw new UnknownHostException(host);
			for (InetAddress a : addrs) firewall.validateAddress(a);
			Socket s = new FirewallSocket(firewall);
			s.connect(new InetSocketAddress(addrs[0], port));
			return s;
		}

		@Override
		public Socket createSocket(String host, int port, InetAddress localHost,
				int localPort) throws IOException {
			firewall.validateHostAndPort(host, port);
			InetAddress[] addrs = InetAddress.getAllByName(host);
			if (addrs.length == 0) throw new UnknownHostException(host);
			for (InetAddress a : addrs) firewall.validateAddress(a);
			Socket s = new FirewallSocket(firewall);
			s.bind(new InetSocketAddress(localHost, localPort));
			s.connect(new InetSocketAddress(addrs[0], port));
			return s;
		}

		@Override
		public Socket createSocket(InetAddress host, int port) throws IOException {
			firewall.validateAddress(host);
			Socket s = new FirewallSocket(firewall);
			s.connect(new InetSocketAddress(host, port));
			return s;
		}

		@Override
		public Socket createSocket(InetAddress address, int port,
				InetAddress localAddress, int localPort) throws IOException {
			firewall.validateAddress(address);
			Socket s = new FirewallSocket(firewall);
			s.bind(new InetSocketAddress(localAddress, localPort));
			s.connect(new InetSocketAddress(address, port));
			return s;
		}
	}

	private static final class FirewallSocket extends Socket {
		private final PrivateNetworkFirewall firewall;

		FirewallSocket(PrivateNetworkFirewall firewall) {
			this.firewall = firewall;
		}

		@Override
		public void connect(SocketAddress endpoint) throws IOException {
			validateEndpoint(endpoint);
			super.connect(endpoint);
		}

		@Override
		public void connect(SocketAddress endpoint, int timeout) throws IOException {
			validateEndpoint(endpoint);
			super.connect(endpoint, timeout);
		}

		private void validateEndpoint(SocketAddress endpoint) {
			if (endpoint instanceof InetSocketAddress) {
				InetSocketAddress isa = (InetSocketAddress) endpoint;
				InetAddress addr = isa.getAddress();
				if (addr != null) {
					firewall.validateAddress(addr);
				} else {
					firewall.validateHostAndPort(isa.getHostString(), isa.getPort());
				}
			}
		}
	}

	private byte[][] loadOrCreateIdentityKeyPair(File dir) {
		File keyFile = new File(dir, IDENTITY_KEY_FILE);
		synchronized (diskLock) {
			if (keyFile.exists() && keyFile.length() > 1) {
				try {
					byte[] data = readAllFileBytes(keyFile, 4096);
					byte[][] loaded = decodeStoredIdentity(data);
					if (loaded != null) {
						return loaded;
					}
				} catch (Exception e) {
					Log.w(TAG, "Regenerating unreadable DTN identity key: " + e.getMessage());
				}
			}
			Curve25519KeyPair generated = curve.generateKeyPair();
			byte[] pub = generated.getPublicKey();
			byte[] priv = generated.getPrivateKey();
			persistIdentityKeyPair(keyFile, pub, priv);
			return new byte[][]{pub, priv};
		}
	}

	@Nullable
	private static byte[][] decodeStoredIdentity(byte[] data) throws GeneralSecurityException {
		if (data.length == 65 && data[0] == KEY_FORMAT_RAW) {
			byte[] pub = Arrays.copyOfRange(data, 1, 33);
			byte[] priv = Arrays.copyOfRange(data, 33, 65);
			return new byte[][]{pub, priv};
		}
		if (data.length > 13 && data[0] == KEY_FORMAT_KEYSTORE_GCM) {
			SecretKey key = getOrCreateAndroidKeystoreKey(false);
			if (key == null) return null;
			byte[] iv = Arrays.copyOfRange(data, 1, 13);
			byte[] ct = Arrays.copyOfRange(data, 13, data.length);
			Cipher cipher = Cipher.getInstance(AES_GCM);
			cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
			byte[] plain = cipher.doFinal(ct);
			if (plain.length != 64) return null;
			byte[] pub = Arrays.copyOfRange(plain, 0, 32);
			byte[] priv = Arrays.copyOfRange(plain, 32, 64);
			Arrays.fill(plain, (byte) 0);
			return new byte[][]{pub, priv};
		}
		return null;
	}

	private void persistIdentityKeyPair(File keyFile, byte[] pub, byte[] priv) {
		byte[] encoded = null;
		byte[] plain = new byte[64];
		System.arraycopy(pub, 0, plain, 0, 32);
		System.arraycopy(priv, 0, plain, 32, 32);
		try {
			SecretKey ksKey = getOrCreateAndroidKeystoreKey(true);
			if (ksKey != null) {
				Cipher cipher = Cipher.getInstance(AES_GCM);
				cipher.init(Cipher.ENCRYPT_MODE, ksKey);
				byte[] iv = cipher.getIV();
				byte[] ct = cipher.doFinal(plain);
				if (iv != null && iv.length == 12) {
					encoded = new byte[1 + 12 + ct.length];
					encoded[0] = KEY_FORMAT_KEYSTORE_GCM;
					System.arraycopy(iv, 0, encoded, 1, 12);
					System.arraycopy(ct, 0, encoded, 13, ct.length);
				}
			}
		} catch (Throwable ignored) {
		}
		if (encoded == null) {
			encoded = new byte[65];
			encoded[0] = KEY_FORMAT_RAW;
			System.arraycopy(plain, 0, encoded, 1, 64);
		}
		Arrays.fill(plain, (byte) 0);
		try {
			File tmp = new File(keyFile.getParentFile(), IDENTITY_KEY_FILE + ".tmp");
			try (FileOutputStream fos = new FileOutputStream(tmp, false)) {
				fos.write(encoded);
			}
			//noinspection ResultOfMethodCallIgnored
			tmp.setReadable(false, false);
			//noinspection ResultOfMethodCallIgnored
			tmp.setReadable(true, true);
			//noinspection ResultOfMethodCallIgnored
			tmp.setWritable(false, false);
			//noinspection ResultOfMethodCallIgnored
			tmp.setWritable(true, true);
			if (keyFile.exists()) {
				//noinspection ResultOfMethodCallIgnored
				keyFile.delete();
			}
			if (!tmp.renameTo(keyFile)) {
				try (FileOutputStream fos = new FileOutputStream(keyFile, false)) {
					fos.write(encoded);
				}
				//noinspection ResultOfMethodCallIgnored
				tmp.delete();
			}
		} catch (IOException e) {
			Log.w(TAG, "Failed persisting DTN identity key: " + e.getMessage());
		} finally {
			Arrays.fill(encoded, (byte) 0);
		}
	}

	@Nullable
	private static SecretKey getOrCreateAndroidKeystoreKey(boolean createIfMissing) {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
			return null;
		}
		try {
			KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
			ks.load(null);
			if (ks.containsAlias(DTN_KEY_ALIAS)) {
				return (SecretKey) ks.getKey(DTN_KEY_ALIAS, null);
			}
			if (!createIfMissing) return null;
			KeyGenerator kg = KeyGenerator.getInstance(
					KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
			kg.init(new KeyGenParameterSpec.Builder(
					DTN_KEY_ALIAS,
					KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
					.setBlockModes(KeyProperties.BLOCK_MODE_GCM)
					.setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
					.setKeySize(256)
					.setRandomizedEncryptionRequired(true)
					.build());
			return kg.generateKey();
		} catch (Throwable t) {
			return null;
		}
	}

	public byte[] getLocalPublicKey() {
		return localPublicKey.clone();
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
		try {
			byte[] encrypted = encryptPayload(localPublicKey,
					url.getBytes(StandardCharsets.UTF_8));
			long now = System.currentTimeMillis();
			DtnBundle bundle = new DtnBundle(id, false, localPublicKey.clone(),
					url, encrypted, now, now + DEFAULT_TTL_MS, DEFAULT_MAX_HOPS);
			pendingRequests.put(id, bundle);
			saveBundleToDisk(bundle);
			router.setDtnPendingCount(pendingRequests.size());
			dtnSyncClient.broadcastDtnBundle(bundle.serialize());
			return id;
		} catch (Exception e) {
			pendingRequests.remove(id);
			Log.w(TAG, "Aborted DTN enqueue due to encryption/IO error: " + e.getMessage());
			if (app != null) {
				PulseDiagnosticsStore.recordEvent(app, "DTN",
						"DTN enqueue aborted: " + e.getClass().getSimpleName());
			}
			return "";
		}
	}

	public void syncWithPeer(PulsePeerNode peer) {
		if (peer == null) return;
		final String peerId = peer.getPeerId();
		synchronized (disconnectHookedPeers) {
			if (disconnectHookedPeers.add(peer)) {
				peer.addDisconnectListener(p -> syncedBundlesByPeer.remove(p.getPeerId()));
			}
		}
		executor.execute(() -> syncWithPeerInternal(peer, peerId));
	}

	void syncWithPeerInternal(PulsePeerNode peer, String peerId) {
		long now = System.currentTimeMillis();
		purgeExpiredAndEnforceQuota(now);
		Set<String> synced = syncedBundlesByPeer.computeIfAbsent(
				peerId, k -> Collections.newSetFromMap(new ConcurrentHashMap<>()));
		for (DtnBundle b : pendingRequests.values()) {
			if (b.isExpired(now) || b.maxHops <= 0 || synced.contains(b.bundleId)) continue;
			try {
				if (peer.sendDtnBundle(b.serialize())) {
					synced.add(b.bundleId);
				}
			} catch (IOException ignored) {
			}
		}
		for (DtnBundle r : completedResponses.values()) {
			if (r.isExpired(now) || r.maxHops <= 0 || synced.contains(r.bundleId)) continue;
			try {
				if (peer.sendDtnBundle(r.serialize())) {
					synced.add(r.bundleId);
				}
			} catch (IOException ignored) {
			}
		}
	}

	public void onPeerDisconnected(String peerId) {
		if (peerId != null) {
			syncedBundlesByPeer.remove(peerId);
		}
	}

	public void onBundleArrived(byte[] raw) {
		executor.execute(() -> handleArrivedBundle(raw));
	}

	void handleArrivedBundle(byte[] raw) {
		try {
			DtnBundle b = DtnBundle.deserialize(raw);
			long now = System.currentTimeMillis();
			if (b.isExpired(now)) {
				return;
			}
			if (b.isResponse) {
				pendingRequests.remove(b.bundleId);
				DtnBundle existing = completedResponses.get(b.bundleId);
				if (existing != null) {
					return;
				}
				DtnBundle stored = b.withDecrementedHops();
				completedResponses.put(stored.bundleId, stored);
				saveBundleToDisk(stored);
				router.setDtnPendingCount(pendingRequests.size());
				DtnResponseListener l = responseListener;
				if (l != null) l.onDtnResponseReady(stored);
			} else if (!pendingRequests.containsKey(b.bundleId)
					&& !completedResponses.containsKey(b.bundleId)) {
				DtnBundle stored = b.withDecrementedHops();
				pendingRequests.put(stored.bundleId, stored);
				saveBundleToDisk(stored);
				router.setDtnPendingCount(pendingRequests.size());
				// If we have internet uplink, execute deferred fetch and create encrypted response
				if (router.isShareInternetEnabled()) {
					executeAsMuleGateway(b);
				}
			}
		} catch (Exception e) {
			if (app != null) {
				PulseDiagnosticsStore.recordEvent(app, "DTN",
						"Rejected DTN bundle: " + e.getClass().getSimpleName());
			}
		}
	}

	private void executeAsMuleGateway(DtnBundle req) {
		try {
			byte[] body = fetchForMuleGateway(req.targetUrl);
			byte[] encResp = encryptPayload(req.senderPubKey, body);
			long now = System.currentTimeMillis();
			DtnBundle respBundle = new DtnBundle(req.bundleId, true,
					localPublicKey.clone(), req.targetUrl, encResp,
					now, now + DEFAULT_TTL_MS, DEFAULT_MAX_HOPS);
			pendingRequests.remove(req.bundleId);
			completedResponses.put(req.bundleId, respBundle);
			saveBundleToDisk(respBundle);
			router.setDtnPendingCount(pendingRequests.size());
			byte[] serialized = respBundle.serialize();
			dtnSyncClient.broadcastDtnBundle(serialized);
			for (PulsePeerNode peer : router.getConnectedPeers()) {
				peer.sendDtnBundle(serialized);
			}
		} catch (Exception e) {
			Log.w(TAG, "Mule gateway blocked/failed DTN fetch: " + e.getMessage());
			if (app != null) {
				PulseDiagnosticsStore.recordEvent(app, "DTN",
						"Mule fetch rejected: " + e.getClass().getSimpleName());
			}
		}
	}

	public byte[] fetchForMuleGateway(String targetUrl) throws IOException, SecurityException {
		if (targetUrl == null || targetUrl.trim().isEmpty()) {
			throw new SecurityException("Empty DTN targetUrl blocked");
		}
		HttpUrl current = HttpUrl.parse(targetUrl.trim());
		if (current == null || !isAllowedHttpScheme(current.scheme())) {
			throw new SecurityException("Blocked non-HTTP(S) DTN URL scheme");
		}
		for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
			if (!isAllowedHttpScheme(current.scheme())) {
				throw new SecurityException("Blocked redirect to non-HTTP(S) scheme");
			}
			firewall.validateHostAndPort(current.host(), current.port());
			Request request = new Request.Builder()
					.url(current)
					.get()
					.build();
			Response resp = muleHttpClient.newCall(request).execute();
			int code = resp.code();
			if (isRedirectStatus(code)) {
				String location = resp.header("Location");
				resp.close();
				if (location == null || location.trim().isEmpty()) {
					throw new IOException("Redirect without Location header");
				}
				HttpUrl next = current.resolve(location.trim());
				if (next == null) {
					throw new SecurityException("Invalid redirect target");
				}
				current = next;
				continue;
			}
			try {
				if (code < 200 || code >= 300) {
					throw new IOException("Mule upstream HTTP " + code);
				}
				ResponseBody body = resp.body();
				if (body == null) {
					throw new IOException("Empty mule HTTP response");
				}
				return readBoundedStream(body, MAX_MULE_RESPONSE_BYTES);
			} finally {
				resp.close();
			}
		}
		throw new IOException("Too many HTTP redirects in DTN mule fetch");
	}

	private static boolean isAllowedHttpScheme(@Nullable String scheme) {
		return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
	}

	private static boolean isRedirectStatus(int code) {
		return code == 300 || code == 301 || code == 302
				|| code == 303 || code == 307 || code == 308;
	}

	private static byte[] readBoundedStream(ResponseBody body, int maxBytes) throws IOException {
		try (ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
			byte[] buf = new byte[8192];
			int total = 0;
			int n;
			while ((n = body.byteStream().read(buf)) != -1) {
				if (total + n > maxBytes) {
					throw new IOException("Mule response exceeds DTN size limit");
				}
				bos.write(buf, 0, n);
				total += n;
			}
			return bos.toByteArray();
		}
	}

	public byte[] encryptPayload(byte[] peerPublicKey, byte[] plaintext)
			throws GeneralSecurityException, IOException {
		if (peerPublicKey == null || peerPublicKey.length != 32 || isAllZero(peerPublicKey)) {
			throw new GeneralSecurityException("Invalid Curve25519 peer public key");
		}
		if (plaintext == null) {
			throw new GeneralSecurityException("Plaintext cannot be null");
		}
		Curve25519KeyPair eph = curve.generateKeyPair();
		byte[] shared = curve.calculateAgreement(peerPublicKey, eph.getPrivateKey());
		if (shared == null || shared.length != 32 || isAllZero(shared)) {
			throw new GeneralSecurityException("Invalid Curve25519 shared secret");
		}
		byte[] aesKey = MessageDigest.getInstance("SHA-256").digest(shared);
		Arrays.fill(shared, (byte) 0);
		byte[] iv = new byte[12];
		secureRandom.nextBytes(iv);
		Cipher cipher = Cipher.getInstance(AES_GCM);
		cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"),
				new GCMParameterSpec(GCM_TAG_BITS, iv));
		byte[] ct = cipher.doFinal(plaintext);
		Arrays.fill(aesKey, (byte) 0);
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		DataOutputStream dos = new DataOutputStream(bos);
		dos.writeInt(eph.getPublicKey().length);
		dos.write(eph.getPublicKey());
		dos.write(iv);
		dos.writeInt(ct.length);
		dos.write(ct);
		dos.flush();
		return bos.toByteArray();
	}

	public byte[] decryptPayload(byte[] encrypted)
			throws GeneralSecurityException, IOException {
		if (encrypted == null || encrypted.length < 4 + 32 + 12 + 4 + 16) {
			throw new GeneralSecurityException("Truncated DTN ciphertext");
		}
		DataInputStream dis = new DataInputStream(new ByteArrayInputStream(encrypted));
		int ephPubLen = dis.readInt();
		if (ephPubLen != 32) {
			throw new GeneralSecurityException("Invalid ephemeral public key length");
		}
		byte[] ephPub = new byte[32];
		dis.readFully(ephPub);
		if (isAllZero(ephPub)) {
			throw new GeneralSecurityException("Invalid zero ephemeral public key");
		}
		byte[] iv = new byte[12];
		dis.readFully(iv);
		int ctLen = dis.readInt();
		if (ctLen < 16 || ctLen > 8 * 1024 * 1024) {
			throw new GeneralSecurityException("Invalid ciphertext length");
		}
		byte[] ct = new byte[ctLen];
		dis.readFully(ct);
		if (dis.available() != 0) {
			throw new GeneralSecurityException("Trailing bytes in DTN ciphertext");
		}
		byte[] shared = curve.calculateAgreement(ephPub, localPrivateKey);
		if (shared == null || shared.length != 32 || isAllZero(shared)) {
			throw new GeneralSecurityException("Invalid Curve25519 shared secret");
		}
		byte[] aesKey = MessageDigest.getInstance("SHA-256").digest(shared);
		Arrays.fill(shared, (byte) 0);
		try {
			Cipher cipher = Cipher.getInstance(AES_GCM);
			cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(aesKey, "AES"),
					new GCMParameterSpec(GCM_TAG_BITS, iv));
			return cipher.doFinal(ct);
		} finally {
			Arrays.fill(aesKey, (byte) 0);
		}
	}

	private static boolean isAllZero(byte[] bytes) {
		int acc = 0;
		for (byte b : bytes) {
			acc |= b;
		}
		return acc == 0;
	}

	private File resolveBundleFile(String bundleId) throws IOException {
		if (!isValidBundleId(bundleId)) {
			throw new SecurityException("Blocked invalid DTN bundleId");
		}
		File target = new File(storeDir, bundleId + ".dtn");
		String storeCanon = storeDir.getCanonicalPath();
		if (!storeCanon.endsWith(File.separator)) {
			storeCanon = storeCanon + File.separator;
		}
		String targetCanon = target.getCanonicalPath();
		if (!targetCanon.startsWith(storeCanon)) {
			throw new SecurityException("Path traversal blocked in DTN store");
		}
		return target;
	}

	void saveBundleToDisk(DtnBundle b) {
		synchronized (diskLock) {
			try {
				File f = resolveBundleFile(b.bundleId);
				try (FileOutputStream fos = new FileOutputStream(f)) {
					fos.write(b.serialize());
				}
				purgeExpiredAndEnforceQuotaLocked(System.currentTimeMillis());
			} catch (IOException | SecurityException ignored) {
			}
		}
	}

	private void deleteBundleFileLocked(String bundleId) {
		try {
			File f = resolveBundleFile(bundleId);
			if (f.exists()) {
				//noinspection ResultOfMethodCallIgnored
				f.delete();
			}
		} catch (IOException | SecurityException ignored) {
		}
	}

	void purgeExpiredAndEnforceQuota(long nowMs) {
		synchronized (diskLock) {
			purgeExpiredAndEnforceQuotaLocked(nowMs);
		}
	}

	private void purgeExpiredAndEnforceQuotaLocked(long nowMs) {
		List<DtnBundle> active = new ArrayList<>();
		for (DtnBundle b : new ArrayList<>(pendingRequests.values())) {
			if (b.isExpired(nowMs)) {
				pendingRequests.remove(b.bundleId);
				deleteBundleFileLocked(b.bundleId);
			} else {
				active.add(b);
			}
		}
		for (DtnBundle b : new ArrayList<>(completedResponses.values())) {
			if (b.isExpired(nowMs)) {
				completedResponses.remove(b.bundleId);
				deleteBundleFileLocked(b.bundleId);
			} else {
				active.add(b);
			}
		}

		active.sort(Comparator.comparingLong(b -> b.createdAtMs));

		long totalBytes = 0L;
		for (DtnBundle b : active) {
			try {
				File f = resolveBundleFile(b.bundleId);
				if (f.exists()) totalBytes += f.length();
			} catch (IOException | SecurityException ignored) {
			}
		}

		int idx = 0;
		while (idx < active.size() && (active.size() - idx > maxStoredBundles || totalBytes > maxStoreBytes)) {
			DtnBundle oldest = active.get(idx++);
			pendingRequests.remove(oldest.bundleId);
			completedResponses.remove(oldest.bundleId);
			try {
				File f = resolveBundleFile(oldest.bundleId);
				if (f.exists()) {
					totalBytes -= f.length();
					//noinspection ResultOfMethodCallIgnored
					f.delete();
				}
			} catch (IOException | SecurityException ignored) {
			}
		}
		File[] onDisk = storeDir.listFiles();
		if (onDisk != null) {
			for (File f : onDisk) {
				String name = f.getName();
				if (!name.endsWith(".dtn")) continue;
				String stem = name.substring(0, name.length() - 4);
				if (!pendingRequests.containsKey(stem)
						&& !completedResponses.containsKey(stem)) {
					//noinspection ResultOfMethodCallIgnored
					f.delete();
				}
			}
		}
		router.setDtnPendingCount(pendingRequests.size());
	}

	private void loadFromDisk() {
		synchronized (diskLock) {
			File[] files = storeDir.listFiles();
			if (files == null) return;
			long now = System.currentTimeMillis();
			String storeCanon;
			try {
				storeCanon = storeDir.getCanonicalPath();
				if (!storeCanon.endsWith(File.separator)) {
					storeCanon = storeCanon + File.separator;
				}
			} catch (IOException e) {
				return;
			}
			for (File f : files) {
				String name = f.getName();
				if (!name.endsWith(".dtn")) continue;
				String stem = name.substring(0, name.length() - 4);
				if (!isValidBundleId(stem)) continue;
				try {
					if (!f.getCanonicalPath().startsWith(storeCanon)) continue;
					byte[] raw = readAllFileBytes(f, 8 * 1024 * 1024 + 1024);
					DtnBundle b = DtnBundle.deserialize(raw);
					if (b.isExpired(now)) {
						//noinspection ResultOfMethodCallIgnored
						f.delete();
						continue;
					}
					if (b.isResponse) completedResponses.put(b.bundleId, b);
					else pendingRequests.put(b.bundleId, b);
				} catch (IOException | IllegalArgumentException ignored) {
				}
			}
			purgeExpiredAndEnforceQuotaLocked(now);
		}
	}

	private static byte[] readAllFileBytes(File f, int maxBytes) throws IOException {
		try (FileInputStream fis = new FileInputStream(f);
			 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
			byte[] buf = new byte[8192];
			int total = 0;
			int n;
			while ((n = fis.read(buf)) != -1) {
				if (total + n > maxBytes) {
					throw new IOException("File exceeds max expected size");
				}
				bos.write(buf, 0, n);
				total += n;
			}
			return bos.toByteArray();
		}
	}
}
