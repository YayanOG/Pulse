package org.pulse.mesh.video;

import org.junit.Test;
import org.pulse.mesh.net.PulseMultipathRouter;
import org.pulse.mesh.net.PulsePeerNode;

import java.util.Collections;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class PulseVideoEngineTest {

	@Test
	public void testIsSingleBluetoothOnlyModeDetectsBleAndClassic() {
		PulseMultipathRouter router = mock(PulseMultipathRouter.class);
		PulseVideoEngine engine = new PulseVideoEngine(router);

		PulsePeerNode blePeer = mock(PulsePeerNode.class);
		when(blePeer.getLinkType()).thenReturn(PulsePeerNode.LinkType.BLUETOOTH_BLE);
		when(router.getInternetGateways()).thenReturn(Collections.singletonList(blePeer));
		assertTrue(engine.isSingleBluetoothOnlyMode());

		PulsePeerNode classicPeer = mock(PulsePeerNode.class);
		when(classicPeer.getLinkType()).thenReturn(PulsePeerNode.LinkType.BLUETOOTH_CLASSIC);
		when(router.getInternetGateways()).thenReturn(Collections.singletonList(classicPeer));
		assertTrue(engine.isSingleBluetoothOnlyMode());

		PulsePeerNode wifiPeer = mock(PulsePeerNode.class);
		when(wifiPeer.getLinkType()).thenReturn(PulsePeerNode.LinkType.WIFI_DIRECT);
		when(router.getInternetGateways()).thenReturn(Collections.singletonList(wifiPeer));
		assertFalse(engine.isSingleBluetoothOnlyMode());
	}
}
