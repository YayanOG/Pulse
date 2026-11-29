package org.pulse.mesh.net;

import org.pulse.mesh.community.CommunityCacheStore;
import org.pulse.mesh.community.PrivateNetworkFirewall;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.net.SocketFactory;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Core RAID 0 + RAID 5 (failover) multipath mesh HTTP/TLS router.
 * Splits downloads into parallel Range: bytes=X-Y blocks across connected
 * Bluetooth RFCOMM and Wi-Fi Direct peers using blind TCP/TLS tunnels.
 */
@Singleton
public class PulseMultipathRouter {

	public static final int BLUETOOTH_CHUNK_SIZE = 64 * 1024;       // 64 KB
	public static final int WIFI_DIRECT_CHUNK_SIZE = 256 * 1024;    // 256 KB
	public static final int WIFI_MULTI_CHUNK_SIZE = 512 * 1024;     // 512 KB
	public static final int COMMUNITY_GATEWAY_WEIGHT_PCT = 80;      // 75-85% target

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

		public HttpFetchResult(int statusCode, String contentType,
				String contentEncoding, long contentLength,
				InputStream bodyStream, boolean servedFromMesh) {
			this.statusCode = statusCode;
			this.contentType = contentType == null ? "application/octet-stream" : contentType;
			this.contentEncoding = contentEncoding == null ? "" : contentEncoding;
			this.contentLength = contentLength;
			this.bodyStream = bodyStream;
			this.servedFromMesh = servedFromMesh;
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
	private final CopyOnWriteArrayList<StatusListener> listeners = new CopyOnWriteArrayList<>();
	private final ExecutorService raidExecutor = Executors.newCachedThreadPool();
	private final PrivateNetworkFirewall localFirewall = new PrivateNetworkFirewall();
	private final AtomicBoolean shareInternetEnabled = new AtomicBoolean(false);
	private final AtomicInteger dtnPendingCount = new AtomicInteger(0);
	private final AtomicReference<CommunityCacheStore> localCache = new AtomicReference<>();

	private final OkHttpClient directClient = new OkHttpClient.Builder()
			.connectTimeout(15, TimeUnit.SECONDS)
			.readTimeout(30, TimeUnit.SECONDS)
			.followRedirects(true)
			.build();

	@Inject
	public PulseMultipathRouter() {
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
		peer.setDisconnectListener(p -> {
			peers.remove(p.getPeerId(), p);
			notifyListeners();
		});
		peers.put(peer.getPeerId(), peer);
		notifyListeners();
	}

	public void unregisterPeer(String peerId) {
		PulsePeerNode removed = peers.remove(peerId);
		if (removed != null) {
			removed.close();
		}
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
			if (p.getLinkType() == PulsePeerNode.LinkType.WIFI_DIRECT) hasWifi = true;
			else hasBt = true;
			if (p.hasInternetUplink()) {
				totalBps += p.getEwmaThroughputBps();
			}
		}
		ActiveLinkSummary summary = ActiveLinkSummary.NONE;
		if (hasWifi) summary = ActiveLinkSummary.WIFI_DIRECT_TURBO;
		else if (hasBt) summary = ActiveLinkSummary.BLUETOOTH_ONLY;
		return new MeshStatusSnapshot(normal, community, summary, totalBps,
				shareInternetEnabled.get(), dtnPendingCount.get());
	}

	private void notifyListeners() {
		MeshStatusSnapshot snap = getStatusSnapshot();
		for (StatusListener l : listeners) {
			l.onMeshStatusChanged(snap);
		}
	}

	/**
	 * Determines optimal RAID chunk size based on active transport links:
	 * ~64 KB on pure Bluetooth, 256-512 KB on Wi-Fi Direct Turbo.
	 */
	public static int selectChunkSize(List<PulsePeerNode> gateways) {
		int wifiCount = 0;
		for (PulsePeerNode p : gateways) {
			if (p.getLinkType() == PulsePeerNode.LinkType.WIFI_DIRECT) {
				wifiCount++;
			}
		}
		if (wifiCount >= 2) return WIFI_MULTI_CHUNK_SIZE;
		if (wifiCount == 1) return WIFI_DIRECT_CHUNK_SIZE;
		return BLUETOOTH_CHUNK_SIZE;
	}

	/**
	 * Schedules chunks with 80% priority (within 75-85% target) to
	 * NODE_TYPE_COMMUNITY_GATEWAY peers when mixed with normal mobile nodes.
	 */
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
			// 80% (8 out of 10 chunks) go to Community Gateways, 20% to normal phones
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

	public boolean hasAnyRoute() {
		return !getInternetGateways().isEmpty() || hasDirectLocalUplink();
	}

	private boolean hasDirectLocalUplink() {
		// In standard browser usage when user has local internet, allow direct client if no mesh relay is needed;
		// when mesh relays exist, prioritize mesh multipath routing.
		return true;
	}

	public OkHttpClient createTunnelClientForPeer(PulsePeerNode peer) {
		SocketFactory sf = new SocketFactory() {
			@Override
			public Socket createSocket() throws IOException {
				return peer.createUnconnectedBlindTunnelSocket();
			}

			@Override
			public Socket createSocket(String host, int port) throws IOException {
				return peer.openBlindTunnelSocket(host, port, 12_000);
			}

			@Override
			public Socket createSocket(String host, int port, InetAddress localHost, int localPort)
					throws IOException {
				return peer.openBlindTunnelSocket(host, port, 12_000);
			}

			@Override
			public Socket createSocket(InetAddress host, int port) throws IOException {
				return peer.openBlindTunnelSocket(host.getHostName(), port, 12_000);
			}

			@Override
			public Socket createSocket(InetAddress address, int port,
					InetAddress localAddress, int localPort) throws IOException {
				return peer.openBlindTunnelSocket(address.getHostName(), port, 12_000);
			}
		};
		return directClient.newBuilder()
				.dns(hostname -> Collections.singletonList(
						InetAddress.getByAddress(hostname, new byte[]{10, (byte) 254, 0, 1})))
				.socketFactory(sf)
				.build();
	}

	/**
	 * Fetches a URL using connected mesh gateways (RAID 0 striped Range requests when supported
	 * and length > chunkSize) with automatic chunk failover on disconnect, or falls back to
	 * local direct uplink if no mesh gateway is connected.
	 */
	public HttpFetchResult fetchUrl(String url, Map<String, String> headers,
			boolean forceMeshOnly) throws IOException {
		// Check local Community Cache first
		CommunityCacheStore cache = localCache.get();
		if (cache != null) {
			byte[] cached = cache.get(url);
			if (cached != null) {
				return new HttpFetchResult(200, "application/octet-stream", "",
						cached.length, new ByteArrayInputStream(cached), true);
			}
		}

		List<PulsePeerNode> gateways = getInternetGateways();
		if (gateways.isEmpty()) {
			if (forceMeshOnly) {
				throw new IOException("No mesh internet gateways connected");
			}
			return fetchDirect(url, headers);
		}

		// Try remote Community Gateway cache if available
		for (PulsePeerNode gw : gateways) {
			if (gw.isCommunityGateway()) {
				byte[] remoteHit = gw.lookupRemoteCache(url, 1500);
				if (remoteHit != null && remoteHit.length > 0) {
					return new HttpFetchResult(200, "application/octet-stream", "",
							remoteHit.length, new ByteArrayInputStream(remoteHit), true);
				}
			}
		}

		int chunkSize = selectChunkSize(gateways);
		// Probe first chunk via primary gateway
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
			// Some servers reject HEAD; fall through to single-stream GET
		}

		if (supportsRanges && contentLength > chunkSize) {
			return fetchMultipathRanges(url, headers, contentType, contentLength, chunkSize);
		}

		// Single blind-tunnel GET with failover across gateways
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
				byte[] bytes = body.bytes();
				resp.close();
				gw.recordTransferSample(bytes.length, System.currentTimeMillis() - start);
				if (cache != null && resp.code() == 200 && bytes.length < 4 * 1024 * 1024) {
					cache.put(url, bytes);
				}
				return new HttpFetchResult(resp.code(),
						resp.header("Content-Type"),
						resp.header("Content-Encoding"),
						bytes.length,
						new ByteArrayInputStream(bytes),
						true);
			} catch (IOException e) {
				lastErr = e;
			}
		}
		if (lastErr != null) throw lastErr;
		throw new IOException("All mesh gateways failed");
	}

	public HttpFetchResult fetchMultipathRanges(String url, Map<String, String> headers,
			String contentType, long contentLength, int chunkSize) throws IOException {
		int totalChunks = (int) ((contentLength + chunkSize - 1L) / chunkSize);
		RaidSegmentedInputStream stream = new RaidSegmentedInputStream(contentLength, totalChunks);

		// Dispatch parallel Range chunk workers with automatic peer failover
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
		byte[] data = body.bytes();
		String ct = resp.header("Content-Type");
		String ce = resp.header("Content-Encoding");
		int code = resp.code();
		resp.close();
		CommunityCacheStore cache = localCache.get();
		if (cache != null && code == 200 && data.length < 4 * 1024 * 1024) {
			cache.put(url, data);
		}
		return new HttpFetchResult(code, ct, ce, data.length,
				new ByteArrayInputStream(data), false);
	}

	public void shutdown() {
		for (PulsePeerNode peer : peers.values()) {
			peer.close();
		}
		peers.clear();
		raidExecutor.shutdownNow();
	}
}
