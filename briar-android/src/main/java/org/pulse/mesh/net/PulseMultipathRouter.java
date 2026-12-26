package org.pulse.mesh.net;

import org.pulse.mesh.community.CommunityCacheStore;
import org.pulse.mesh.community.PrivateNetworkFirewall;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.net.SocketFactory;

import okhttp3.ConnectionPool;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Core RAID 0 + RAID 5 (failover) multipath mesh HTTP/TLS router.
 * Splits downloads into parallel Range: bytes=X-Y blocks across connected
 * Bluetooth (BLE L2CAP CoC / Classic RFCOMM) and Wi-Fi Direct Turbo peers
 * using blind TCP/TLS tunnels, and integrates AdGuard DNS for direct uplink.
 */
@Singleton
public class PulseMultipathRouter {

	public static final int BLE_CHUNK_SIZE = 16 * 1024;             // 16 KB
	public static final int BLUETOOTH_CHUNK_SIZE = 64 * 1024;       // 64 KB
	public static final int WIFI_DIRECT_CHUNK_SIZE = 256 * 1024;    // 256 KB
	public static final int WIFI_MULTI_CHUNK_SIZE = 512 * 1024;     // 512 KB
	public static final int COMMUNITY_GATEWAY_WEIGHT_PCT = 80;      // 75-85% target
	private static final int MAX_CACHEABLE_RESPONSE_BYTES = 4 * 1024 * 1024;

	public enum ActiveLinkSummary {
		NONE,
		BLUETOOTH_ONLY,
		WIFI_DIRECT_TURBO
	}

	public static final class MeshStatusSnapshot {
		public final int normalPhoneNodes;
		public final int communityGatewayNodes;
		public final ActiveLinkSummary linkSummary;
		public final long combinedThroughputBps;
		public final boolean shareInternetEnabled;
		public final int dtnPendingCount;

		public MeshStatusSnapshot(int normalPhoneNodes, int communityGatewayNodes,
				ActiveLinkSummary linkSummary, long combinedThroughputBps,
				boolean shareInternetEnabled, int dtnPendingCount) {
			this.normalPhoneNodes = normalPhoneNodes;
			this.communityGatewayNodes = communityGatewayNodes;
			this.linkSummary = linkSummary;
			this.combinedThroughputBps = combinedThroughputBps;
			this.shareInternetEnabled = shareInternetEnabled;
			this.dtnPendingCount = dtnPendingCount;
		}
	}

	public interface StatusListener {
		void onMeshStatusChanged(MeshStatusSnapshot snapshot);
	}

	public static final class HttpFetchResult {
		public final int statusCode;
		public final String contentType;
		public final String contentEncoding;
		public final long contentLength;
		public final InputStream bodyStream;
		public final boolean servedFromMesh;
		public final String etag;
		public final String cacheControl;

		public HttpFetchResult(int statusCode, String contentType,
				String contentEncoding, long contentLength,
				InputStream bodyStream, boolean servedFromMesh) {
			this(statusCode, contentType, contentEncoding, contentLength,
					bodyStream, servedFromMesh, "", "");
		}

		public HttpFetchResult(int statusCode, String contentType,
				String contentEncoding, long contentLength,
				InputStream bodyStream, boolean servedFromMesh,
				@Nullable String etag, @Nullable String cacheControl) {
			this.statusCode = statusCode;
			this.contentType = contentType == null ? "application/octet-stream" : contentType;
			this.contentEncoding = contentEncoding == null ? "" : contentEncoding;
			this.contentLength = contentLength;
			this.bodyStream = bodyStream;
			this.servedFromMesh = servedFromMesh;
			this.etag = etag == null ? "" : etag;
			this.cacheControl = cacheControl == null ? "" : cacheControl;
		}

		public String getCleanMimeType() {
			int semi = contentType.indexOf(';');
			return (semi > 0 ? contentType.substring(0, semi) : contentType).trim();
		}

		public byte[] readAllBytes() throws IOException {
			try (InputStream in = bodyStream;
				 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
				byte[] buf = new byte[16_384];
				int n;
				while ((n = in.read(buf)) != -1) {
					bos.write(buf, 0, n);
				}
				return bos.toByteArray();
			}
		}
	}

	private final Map<String, PulsePeerNode> peers = new ConcurrentHashMap<>();
	private final Map<PulsePeerNode, OkHttpClient> peerClients = new ConcurrentHashMap<>();
	private final CopyOnWriteArrayList<StatusListener> listeners = new CopyOnWriteArrayList<>();
	private final ExecutorService raidExecutor = new ThreadPoolExecutor(
			2, 16, 30L, TimeUnit.SECONDS, new SynchronousQueue<>(),
			r -> {
				Thread t = new Thread(r, "PulseRaidWorker");
				t.setDaemon(true);
				return t;
			},
			new ThreadPoolExecutor.CallerRunsPolicy());
	private final AtomicBoolean shareInternetEnabled = new AtomicBoolean(false);
	private final AtomicInteger dtnPendingCount = new AtomicInteger(0);
	private final AtomicInteger tunnelRoundRobin = new AtomicInteger(0);
	private final AtomicReference<CommunityCacheStore> localCache = new AtomicReference<>();
	@Nullable
	private final AdGuardDnsResolver adGuardDnsResolver;
	private volatile PrivateNetworkFirewall directFirewall = new PrivateNetworkFirewall();
	private final OkHttpClient directClient;

	@Inject
	public PulseMultipathRouter(AdGuardDnsResolver adGuardDnsResolver) {
		this.adGuardDnsResolver = adGuardDnsResolver;
		this.directFirewall.setDnsResolver(adGuardDnsResolver);
		this.directClient = new OkHttpClient.Builder()
				.dns(wrapFirewallDns(adGuardDnsResolver))
				.addNetworkInterceptor(this::validateHopAgainstFirewall)
				.connectTimeout(15, TimeUnit.SECONDS)
				.readTimeout(30, TimeUnit.SECONDS)
				.followRedirects(true)
				.build();
	}

	// Constructor for JVM unit tests
	public PulseMultipathRouter() {
		this.adGuardDnsResolver = null;
		this.directClient = new OkHttpClient.Builder()
				.dns(wrapFirewallDns(Dns.SYSTEM))
				.addNetworkInterceptor(this::validateHopAgainstFirewall)
				.connectTimeout(15, TimeUnit.SECONDS)
				.readTimeout(30, TimeUnit.SECONDS)
				.followRedirects(true)
				.build();
	}

	private Response validateHopAgainstFirewall(okhttp3.Interceptor.Chain chain)
			throws IOException {
		PrivateNetworkFirewall fw = directFirewall;
		if (fw != null) {
			okhttp3.HttpUrl u = chain.request().url();
			try {
				fw.validateHostAndPort(u.host(), u.port());
			} catch (SecurityException se) {
				throw new IOException("Blocked by PrivateNetworkFirewall: " + se.getMessage(), se);
			}
		}
		return chain.proceed(chain.request());
	}

	void setDirectFirewall(@Nullable PrivateNetworkFirewall firewall) {
		this.directFirewall = firewall;
	}

	private Dns wrapFirewallDns(Dns delegate) {
		return hostname -> {
			List<InetAddress> resolved = delegate.lookup(hostname);
			PrivateNetworkFirewall fw = directFirewall;
			if (fw != null) {
				try {
					fw.validateHostAndPort(hostname, 443);
					for (InetAddress addr : resolved) {
						fw.validateAddress(addr);
					}
				} catch (SecurityException se) {
					throw new UnknownHostException("Blocked by PrivateNetworkFirewall: " + se.getMessage());
				}
			}
			return resolved;
		};
	}

	@Nullable
	public AdGuardDnsResolver getAdGuardDnsResolver() {
		return adGuardDnsResolver;
	}

	public OkHttpClient getDirectClient() {
		return directClient;
	}

	public void setLocalCache(@Nullable CommunityCacheStore cacheStore) {
		this.localCache.set(cacheStore);
	}

	public void setShareInternetEnabled(boolean enabled) {
		this.shareInternetEnabled.set(enabled);
		notifyListeners();
	}

	public boolean isShareInternetEnabled() {
		return shareInternetEnabled.get();
	}

	public void setDtnPendingCount(int count) {
		dtnPendingCount.set(Math.max(0, count));
		notifyListeners();
	}

	public void addStatusListener(StatusListener listener) {
		listeners.addIfAbsent(listener);
		listener.onMeshStatusChanged(getStatusSnapshot());
	}

	public void removeStatusListener(StatusListener listener) {
		listeners.remove(listener);
	}

	public void registerPeer(PulsePeerNode peer) {
		PulsePeerNode previous = peers.put(peer.getPeerId(), peer);
		if (previous != null && previous != peer) {
			peerClients.remove(previous);
			previous.setDisconnectListener(null);
			previous.close();
		}
		peer.addDisconnectListener(p -> {
			peers.remove(p.getPeerId(), p);
			peerClients.remove(p);
			notifyListeners();
		});
		notifyListeners();
	}

	public void unregisterPeer(String peerId) {
		PulsePeerNode removed = peers.remove(peerId);
		if (removed != null) {
			peerClients.remove(removed);
			removed.setDisconnectListener(null);
			removed.close();
		}
		notifyListeners();
	}

	public void notifyPeerUpdated() {
		notifyListeners();
	}

	public List<PulsePeerNode> getConnectedPeers() {
		List<PulsePeerNode> active = new ArrayList<>();
		for (PulsePeerNode p : peers.values()) {
			if (p.isConnected()) active.add(p);
		}
		return active;
	}

	public List<PulsePeerNode> getInternetGateways() {
		List<PulsePeerNode> gateways = new ArrayList<>();
		for (PulsePeerNode p : peers.values()) {
			if (p.isConnected() && p.hasInternetUplink()) {
				gateways.add(p);
			}
		}
		return gateways;
	}

	public MeshStatusSnapshot getStatusSnapshot() {
		int normal = 0;
		int community = 0;
		boolean hasBt = false;
		boolean hasWifi = false;
		long totalBps = 0L;
		for (PulsePeerNode p : peers.values()) {
			if (!p.isConnected()) continue;
			if (p.isCommunityGateway()) community++;
			else normal++;
			if (p.getLinkType().isWifi()) hasWifi = true;
			else hasBt = true;
			if (p.hasInternetUplink() || p.getBytesTransferred() > 0) {
				totalBps += p.getEwmaThroughputBps();
			}
		}
		ActiveLinkSummary summary = ActiveLinkSummary.NONE;
		if (hasWifi) summary = ActiveLinkSummary.WIFI_DIRECT_TURBO;
		else if (hasBt) summary = ActiveLinkSummary.BLUETOOTH_ONLY;
		return new MeshStatusSnapshot(normal, community, summary, totalBps,
				shareInternetEnabled.get(), dtnPendingCount.get());
	}

	public void notifyListeners() {
		MeshStatusSnapshot snap = getStatusSnapshot();
		for (StatusListener l : listeners) {
			l.onMeshStatusChanged(snap);
		}
	}

	public static int selectChunkSize(List<PulsePeerNode> gateways) {
		int wifiCount = 0;
		boolean allBle = !gateways.isEmpty();
		for (PulsePeerNode p : gateways) {
			if (p.getLinkType().isWifi()) {
				wifiCount++;
				allBle = false;
			} else if (p.getLinkType() != PulsePeerNode.LinkType.BLUETOOTH_BLE) {
				allBle = false;
			}
		}
		if (wifiCount >= 2) return WIFI_MULTI_CHUNK_SIZE;
		if (wifiCount == 1) return WIFI_DIRECT_CHUNK_SIZE;
		return allBle ? BLE_CHUNK_SIZE : BLUETOOTH_CHUNK_SIZE;
	}

	public static PulsePeerNode selectPeerForChunk(List<PulsePeerNode> gateways, int chunkIndex) {
		if (gateways.isEmpty()) {
			throw new IllegalStateException("No gateways available");
		}
		if (gateways.size() == 1) return gateways.get(0);

		List<PulsePeerNode> community = new ArrayList<>();
		List<PulsePeerNode> normal = new ArrayList<>();
		for (PulsePeerNode p : gateways) {
			if (p.isCommunityGateway()) community.add(p);
			else normal.add(p);
		}
		if (!community.isEmpty() && !normal.isEmpty()) {
			int slot = Math.abs(chunkIndex) % 10;
			if (slot < 8) {
				return selectWeightedBySpeed(community, chunkIndex);
			} else {
				return selectWeightedBySpeed(normal, chunkIndex);
			}
		}
		return selectWeightedBySpeed(gateways, chunkIndex);
	}

	private static PulsePeerNode selectWeightedBySpeed(List<PulsePeerNode> list, int chunkIndex) {
		if (list.size() == 1) return list.get(0);
		long totalScore = 0L;
		long[] scores = new long[list.size()];
		for (int i = 0; i < list.size(); i++) {
			PulsePeerNode p = list.get(i);
			long score = Math.max(1L, p.getEwmaThroughputBps() / Math.max(10L, p.getRttMs()));
			scores[i] = score;
			totalScore += score;
		}
		long pick = (Math.abs((long) chunkIndex * 2654435761L)) % totalScore;
		long acc = 0L;
		for (int i = 0; i < list.size(); i++) {
			acc += scores[i];
			if (pick < acc) return list.get(i);
		}
		return list.get(0);
	}

	/**
	 * Opens a blind end-to-end TCP/TLS tunnel across connected mesh gateways using
	 * RAID weighted scheduling (80% Community Server priority) and automatic failover.
	 */
	public Socket openMultipathTunnelSocket(String host, int port, int timeoutMs)
			throws IOException {
		List<PulsePeerNode> gateways = getInternetGateways();
		if (gateways.isEmpty()) {
			throw new IOException("No mesh internet gateways connected");
		}
		int baseIdx = tunnelRoundRobin.getAndIncrement();
		IOException lastErr = null;
		int maxAttempts = Math.min(4, Math.max(1, gateways.size()));
		for (int attempt = 0; attempt < maxAttempts; attempt++) {
			List<PulsePeerNode> current = getInternetGateways();
			if (current.isEmpty()) break;
			PulsePeerNode peer = selectPeerForChunk(current, baseIdx + attempt);
			try {
				return peer.openBlindTunnelSocket(host, port, timeoutMs);
			} catch (IOException e) {
				lastErr = e;
			}
		}
		if (lastErr != null) throw lastErr;
		throw new IOException("All mesh gateways failed to open tunnel to " + host + ":" + port);
	}

	public OkHttpClient createTunnelClientForPeer(PulsePeerNode peer) {
		return peerClients.computeIfAbsent(peer, p -> {
			SocketFactory sf = new SocketFactory() {
				@Override
				public Socket createSocket() throws IOException {
					return p.createUnconnectedBlindTunnelSocket();
				}

				@Override
				public Socket createSocket(String host, int port) throws IOException {
					return p.openBlindTunnelSocket(host, port, 25_000);
				}

				@Override
				public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
						throws IOException {
					return p.openBlindTunnelSocket(host, port, 25_000);
				}

				@Override
				public Socket createSocket(InetAddress host, int port) throws IOException {
					return p.openBlindTunnelSocket(host.getHostName(), port, 25_000);
				}

				@Override
				public Socket createSocket(InetAddress address, int port,
						InetAddress localAddress, int localPort) throws IOException {
					return p.openBlindTunnelSocket(address.getHostName(), port, 25_000);
				}
			};
			return directClient.newBuilder()
					.connectionPool(new ConnectionPool(4, 90, TimeUnit.SECONDS))
					.dns(hostname -> Collections.singletonList(
							InetAddress.getByAddress(hostname, new byte[]{10, (byte) 254, 0, 1})))
					.socketFactory(sf)
					.build();
		});
	}

	public HttpFetchResult fetchUrl(String url, Map<String, String> headers,
			boolean forceMeshOnly) throws IOException {
		CommunityCacheStore cache = localCache.get();
		if (cache != null) {
			CommunityCacheStore.CacheRecord cached = cache.getRecord(url);
			if (cached != null) {
				return new HttpFetchResult(cached.statusCode, cached.contentType,
						cached.contentEncoding, cached.body.length,
						new ByteArrayInputStream(cached.body), true);
			}
		}

		List<PulsePeerNode> gateways = getInternetGateways();
		if (gateways.isEmpty()) {
			if (forceMeshOnly) {
				throw new IOException("No mesh internet gateways connected");
			}
			return fetchDirect(url, headers);
		}

		for (PulsePeerNode gw : gateways) {
			if (gw.isCommunityGateway()) {
				byte[] remoteHit = gw.lookupRemoteCache(url, 1500);
				CommunityCacheStore.CacheRecord rec = CommunityCacheStore.CacheRecord.decode(remoteHit);
				if (rec != null && !rec.isExpired(System.currentTimeMillis())) {
					return new HttpFetchResult(rec.statusCode, rec.contentType,
							rec.contentEncoding, rec.body.length,
							new ByteArrayInputStream(rec.body), true);
				}
			}
		}

		int chunkSize = selectChunkSize(gateways);
		if (gateways.size() >= 2) {
			PulsePeerNode primary = selectPeerForChunk(gateways, 0);
			OkHttpClient primaryClient = createTunnelClientForPeer(primary);

			Request.Builder headReqBuilder = new Request.Builder().url(url).head();
			for (Map.Entry<String, String> h : headers.entrySet()) {
				headReqBuilder.header(h.getKey(), h.getValue());
			}

			long contentLength = -1L;
			boolean supportsRanges = false;
			String contentType = "application/octet-stream";

			try (Response headResp = primaryClient.newCall(headReqBuilder.build()).execute()) {
				String cl = headResp.header("Content-Length");
				if (cl != null) {
					try {
						contentLength = Long.parseLong(cl.trim());
					} catch (NumberFormatException ignored) {
					}
				}
				String acceptRanges = headResp.header("Accept-Ranges");
				supportsRanges = acceptRanges != null && acceptRanges.toLowerCase().contains("bytes");
				if (headResp.header("Content-Type") != null) {
					contentType = headResp.header("Content-Type");
				}
			} catch (IOException ignored) {
			}

			if (supportsRanges && contentLength > chunkSize) {
				return fetchMultipathRanges(url, headers, contentType, contentLength, chunkSize);
			}
		}

		IOException lastErr = null;
		for (int attempt = 0; attempt < gateways.size(); attempt++) {
			PulsePeerNode gw = gateways.get(attempt);
			try {
				OkHttpClient client = createTunnelClientForPeer(gw);
				Request.Builder req = new Request.Builder().url(url).get();
				for (Map.Entry<String, String> h : headers.entrySet()) {
					req.header(h.getKey(), h.getValue());
				}
				long start = System.currentTimeMillis();
				Response resp = client.newCall(req.build()).execute();
				ResponseBody body = resp.body();
				if (body == null) {
					resp.close();
					throw new IOException("Empty response body");
				}
				String ct = resp.header("Content-Type");
				String ce = resp.header("Content-Encoding");
				String etag = resp.header("ETag");
				String cc = resp.header("Cache-Control");
				long cl = body.contentLength();
				int code = resp.code();
				InputStream stream = new ResponseClosingCachingInputStream(
						resp, body.byteStream(), url, code, ct, ce, cc, cl,
						cache, gw, start);
				return new HttpFetchResult(code, ct, ce, cl, stream, true, etag, cc);
			} catch (IOException e) {
				lastErr = e;
			}
		}
		if (!forceMeshOnly) {
			return fetchDirect(url, headers);
		}
		if (lastErr != null) throw lastErr;
		throw new IOException("All mesh gateways failed");
	}

	public HttpFetchResult fetchMultipathRanges(String url, Map<String, String> headers,
			String contentType, long contentLength, int chunkSize) {
		int totalChunks = (int) ((contentLength + chunkSize - 1L) / chunkSize);
		RaidSegmentedInputStream stream = new RaidSegmentedInputStream(contentLength, totalChunks);

		int maxWorkers = Math.min(totalChunks, Math.max(2, getInternetGateways().size() * 2));
		AtomicInteger nextChunk = new AtomicInteger(0);
		for (int w = 0; w < maxWorkers; w++) {
			raidExecutor.execute(() -> {
				while (true) {
					int idx = nextChunk.getAndIncrement();
					if (idx >= totalChunks) break;
					long rangeStart = (long) idx * chunkSize;
					long rangeEnd = Math.min(contentLength - 1L, rangeStart + chunkSize - 1L);
					try {
						byte[] chunk = fetchSingleRangeWithFailover(url, headers, idx, rangeStart, rangeEnd);
						stream.putChunk(idx, chunk);
						notifyListeners();
					} catch (IOException e) {
						stream.fail(e);
						break;
					}
				}
			});
		}
		return new HttpFetchResult(206, contentType, "", contentLength, stream, true);
	}

	private byte[] fetchSingleRangeWithFailover(String url, Map<String, String> headers,
			int chunkIndex, long rangeStart, long rangeEnd) throws IOException {
		IOException lastErr = null;
		for (int retry = 0; retry < 4; retry++) {
			List<PulsePeerNode> gateways = getInternetGateways();
			if (gateways.isEmpty()) {
				throw new IOException("All gateways disconnected during RAID transfer", lastErr);
			}
			PulsePeerNode peer = selectPeerForChunk(gateways, chunkIndex + retry);
			try {
				OkHttpClient client = createTunnelClientForPeer(peer);
				Request.Builder req = new Request.Builder()
						.url(url)
						.header("Range", "bytes=" + rangeStart + "-" + rangeEnd);
				for (Map.Entry<String, String> h : headers.entrySet()) {
					if (!"Range".equalsIgnoreCase(h.getKey())) {
						req.header(h.getKey(), h.getValue());
					}
				}
				long t0 = System.currentTimeMillis();
				try (Response resp = client.newCall(req.build()).execute()) {
					if (!resp.isSuccessful() && resp.code() != 206) {
						throw new IOException("Unexpected HTTP " + resp.code());
					}
					ResponseBody body = resp.body();
					if (body == null) throw new IOException("Empty range body");
					byte[] data = body.bytes();
					peer.recordTransferSample(data.length, System.currentTimeMillis() - t0);
					return data;
				}
			} catch (IOException e) {
				lastErr = e;
			}
		}
		throw new IOException("Failed to fetch chunk " + chunkIndex + " after failover retries", lastErr);
	}

	private HttpFetchResult fetchDirect(String url, Map<String, String> headers) throws IOException {
		Request.Builder req = new Request.Builder().url(url).get();
		for (Map.Entry<String, String> h : headers.entrySet()) {
			req.header(h.getKey(), h.getValue());
		}
		Response resp = directClient.newCall(req.build()).execute();
		ResponseBody body = resp.body();
		if (body == null) {
			resp.close();
			throw new IOException("Empty direct HTTP response");
		}
		String ct = resp.header("Content-Type");
		String ce = resp.header("Content-Encoding");
		String cc = resp.header("Cache-Control");
		long cl = body.contentLength();
		int code = resp.code();
		CommunityCacheStore cache = localCache.get();
		InputStream stream = new ResponseClosingCachingInputStream(
				resp, body.byteStream(), url, code, ct, ce, cc, cl,
				cache, null, System.currentTimeMillis());
		return new HttpFetchResult(code, ct, ce, cl, stream, false);
	}

	private static long parseCacheTtlMs(@Nullable String cacheControl) {
		if (cacheControl == null || cacheControl.isEmpty()) {
			return CommunityCacheStore.DEFAULT_TTL_MS;
		}
		String lower = cacheControl.toLowerCase(java.util.Locale.US);
		if (lower.contains("no-store")) {
			return -1L;
		}
		int idx = lower.indexOf("max-age=");
		if (idx >= 0) {
			int start = idx + 8;
			int end = start;
			while (end < lower.length() && Character.isDigit(lower.charAt(end))) {
				end++;
			}
			if (end > start) {
				try {
					long sec = Long.parseLong(lower.substring(start, end));
					return Math.max(10_000L, Math.min(24L * 3600_000L, sec * 1000L));
				} catch (NumberFormatException ignored) {
				}
			}
		}
		return CommunityCacheStore.DEFAULT_TTL_MS;
	}

	private final class ResponseClosingCachingInputStream extends FilterInputStream {
		private final Response response;
		private final String url;
		private final int statusCode;
		@Nullable
		private final String contentType;
		@Nullable
		private final String contentEncoding;
		private final long cacheTtlMs;
		@Nullable
		private final CommunityCacheStore cacheStore;
		@Nullable
		private final PulsePeerNode gateway;
		private final long startMs;
		private final AtomicBoolean closedOnce = new AtomicBoolean(false);
		private final AtomicBoolean finalized = new AtomicBoolean(false);
		@Nullable
		private ByteArrayOutputStream cacheBuffer;
		private long totalRead = 0L;

		ResponseClosingCachingInputStream(Response response, InputStream in,
				String url, int statusCode, @Nullable String contentType,
				@Nullable String contentEncoding, @Nullable String cacheControl,
				long expectedLength, @Nullable CommunityCacheStore cacheStore,
				@Nullable PulsePeerNode gateway, long startMs) {
			super(in);
			this.response = response;
			this.url = url;
			this.statusCode = statusCode;
			this.contentType = contentType;
			this.contentEncoding = contentEncoding;
			this.cacheTtlMs = parseCacheTtlMs(cacheControl);
			this.cacheStore = cacheStore;
			this.gateway = gateway;
			this.startMs = startMs;
			boolean shouldBuffer = cacheStore != null
					&& statusCode == 200
					&& this.cacheTtlMs > 0
					&& (expectedLength < 0 || expectedLength <= MAX_CACHEABLE_RESPONSE_BYTES);
			if (shouldBuffer) {
				int initCap = expectedLength > 0
						? (int) Math.min(65_536L, expectedLength) : 16_384;
				this.cacheBuffer = new ByteArrayOutputStream(initCap);
			}
		}

		@Override
		public int read() throws IOException {
			int b = super.read();
			if (b == -1) {
				onEof();
			} else {
				totalRead++;
				if (cacheBuffer != null) {
					if (cacheBuffer.size() + 1 <= MAX_CACHEABLE_RESPONSE_BYTES) {
						cacheBuffer.write(b);
					} else {
						cacheBuffer = null;
					}
				}
			}
			return b;
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			int n = super.read(b, off, len);
			if (n == -1) {
				onEof();
			} else if (n > 0) {
				totalRead += n;
				if (cacheBuffer != null) {
					if (cacheBuffer.size() + n <= MAX_CACHEABLE_RESPONSE_BYTES) {
						cacheBuffer.write(b, off, n);
					} else {
						cacheBuffer = null;
					}
				}
			}
			return n;
		}

		private void onEof() {
			if (!finalized.compareAndSet(false, true)) return;
			if (gateway != null && totalRead > 0) {
				gateway.recordTransferSample(totalRead, System.currentTimeMillis() - startMs);
				notifyListeners();
			}
			ByteArrayOutputStream buf = cacheBuffer;
			cacheBuffer = null;
			if (cacheStore != null && buf != null && statusCode == 200 && buf.size() > 0) {
				cacheStore.put(url, statusCode, contentType, contentEncoding,
						cacheTtlMs, buf.toByteArray());
			}
		}

		@Override
		public void close() throws IOException {
			if (!closedOnce.compareAndSet(false, true)) return;
			cacheBuffer = null;
			try {
				super.close();
			} finally {
				response.close();
			}
		}
	}

	private static String guessContentType(String url) {
		String l = url.toLowerCase();
		if (l.contains(".m3u8")) return "application/vnd.apple.mpegurl";
		if (l.contains(".mp4")) return "video/mp4";
		if (l.contains(".webm")) return "video/webm";
		if (l.contains(".html") || l.endsWith("/")) return "text/html";
		return "application/octet-stream";
	}

	public void shutdown() {
		for (PulsePeerNode peer : peers.values()) {
			peer.setDisconnectListener(null);
			peer.close();
		}
		peers.clear();
		peerClients.clear();
		raidExecutor.shutdownNow();
	}
}
