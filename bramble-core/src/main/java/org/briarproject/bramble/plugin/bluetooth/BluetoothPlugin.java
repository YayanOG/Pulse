package org.briarproject.bramble.plugin.bluetooth;

import org.briarproject.bramble.api.plugin.duplex.DuplexPlugin;
import org.briarproject.bramble.api.plugin.duplex.DuplexTransportConnection;
import org.briarproject.nullsafety.NotNullByDefault;

import javax.annotation.Nullable;

@NotNullByDefault
public interface BluetoothPlugin extends DuplexPlugin {

	boolean isDiscovering();

	void disablePolling();

	void enablePolling();

	@Nullable
	DuplexTransportConnection discoverAndConnectForSetup(String uuid);

	void stopDiscoverAndConnect();

	void onBluetoothPermissionGranted();

	void registerKnownPeerAddress(String address);

	default void setPeerAddressMeshManaged(String address, boolean active) {
	}

	interface MeshBridgeConnector {
		@Nullable
		DuplexTransportConnection openBridgeConnection(String uuid);
	}

	void setMeshBridgeConnector(@Nullable MeshBridgeConnector connector);

	@Nullable
	String getContactConnectionsUuid();

	boolean canAcceptBridgeConnection(String uuid);

	@Nullable
	default String getBridgeRejectionReason(String uuid) {
		return canAcceptBridgeConnection(uuid)
				? null : "No matching local Bramble UUID";
	}

	boolean acceptBridgeConnection(String uuid, DuplexTransportConnection conn);

	default void onBridgeConnectionClosed(DuplexTransportConnection conn) {
	}

	void onMeshPeerAvailable();
}
