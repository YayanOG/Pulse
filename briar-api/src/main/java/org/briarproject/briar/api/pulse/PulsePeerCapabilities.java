package org.briarproject.briar.api.pulse;

import org.briarproject.nullsafety.NotNullByDefault;

import javax.annotation.concurrent.Immutable;

@Immutable
@NotNullByDefault
public class PulsePeerCapabilities {

	public static final int FLAG_PULSE_NODE = 1;
	public static final int FLAG_INTERNET_UPLINK = 1 << 1;
	public static final int NODE_TYPE_COMMUNITY_GATEWAY = 1 << 2;
	public static final int FLAG_WIFI_DIRECT_READY = 1 << 3;
	public static final int FLAG_DTN_MULE = 1 << 4;
	public static final int FLAG_COMMUNITY_CACHE = 1 << 5;

	private final int nodeFlags;
	private final String btWanUuid;
	private final int maxSharedKbps;
	private final int cacheSizeMb;
	private final long updatedAtMs;

	public PulsePeerCapabilities(int nodeFlags, String btWanUuid,
			int maxSharedKbps, int cacheSizeMb, long updatedAtMs) {
		this.nodeFlags = nodeFlags;
		this.btWanUuid = btWanUuid;
		this.maxSharedKbps = maxSharedKbps;
		this.cacheSizeMb = cacheSizeMb;
		this.updatedAtMs = updatedAtMs;
	}

	public int getNodeFlags() {
		return nodeFlags;
	}

	public boolean isPulseNode() {
		return (nodeFlags & FLAG_PULSE_NODE) != 0;
	}

	public boolean hasInternetUplink() {
		return (nodeFlags & FLAG_INTERNET_UPLINK) != 0;
	}

	public boolean isCommunityGateway() {
		return (nodeFlags & NODE_TYPE_COMMUNITY_GATEWAY) != 0;
	}

	public boolean isWifiDirectReady() {
		return (nodeFlags & FLAG_WIFI_DIRECT_READY) != 0;
	}

	public String getBtWanUuid() {
		return btWanUuid;
	}

	public int getMaxSharedKbps() {
		return maxSharedKbps;
	}

	public int getCacheSizeMb() {
		return cacheSizeMb;
	}

	public long getUpdatedAtMs() {
		return updatedAtMs;
	}
}
