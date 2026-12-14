package org.pulse.mesh.community;

import org.junit.Test;
import org.pulse.mesh.net.PulseBluetoothTransport;
import org.pulse.mesh.net.PulseMeshCoordinator;
import org.pulse.mesh.net.PulsePeerNode;
import org.pulse.mesh.net.TokenBucketRateLimiter;
import org.pulse.mesh.browser.PulseBrowserFragment;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class BaseStationGovernanceTest {

	@Test
	public void testContactsOnlyPolicyAuthorization() {
		Set<String> knownContacts = new HashSet<>(Arrays.asList("aabbccdd", "11223344"));

		assertFalse("Unverified peer must be rejected in contacts-only mode",
				PulseMeshCoordinator.isPeerAuthorizedForBaseStation(
						true, false, "aabbccdd", knownContacts));
		assertFalse("Verified stranger must be rejected in contacts-only mode",
				PulseMeshCoordinator.isPeerAuthorizedForBaseStation(
						true, true, "deadbeef", knownContacts));
		assertTrue("Verified known contact must be allowed",
				PulseMeshCoordinator.isPeerAuthorizedForBaseStation(
						true, true, "AABBCCDD", knownContacts));
		assertTrue("Open community mode allows unverified peers within quota",
				PulseMeshCoordinator.isPeerAuthorizedForBaseStation(
						false, false, "", knownContacts));
	}

	@Test
	public void testBleInitiatorDeterministicTieBreaker() {
		assertTrue(PulseBluetoothTransport.shouldInitiateBleImmediately(100, 200));
		assertFalse(PulseBluetoothTransport.shouldInitiateBleImmediately(200, 100));
		assertFalse(PulseBluetoothTransport.shouldInitiateBleImmediately(100, 100));
	}

	@Test
	public void testBrambleBridgeCandidateOrderingAndNegativeCache() {
		PulsePeerNode p1 = mock(PulsePeerNode.class);
		when(p1.getPeerId()).thenReturn("peer-1");
		when(p1.isConnected()).thenReturn(true);
		when(p1.isIdentityVerified()).thenReturn(false);
		when(p1.getLinkType()).thenReturn(PulsePeerNode.LinkType.WIFI_DIRECT);

		PulsePeerNode p2 = mock(PulsePeerNode.class);
		when(p2.getPeerId()).thenReturn("peer-2");
		when(p2.isConnected()).thenReturn(true);
		when(p2.isIdentityVerified()).thenReturn(true);
		when(p2.getLinkType()).thenReturn(PulsePeerNode.LinkType.BLUETOOTH_CLASSIC);

		PulsePeerNode p3 = mock(PulsePeerNode.class);
		when(p3.getPeerId()).thenReturn("peer-3");
		when(p3.isConnected()).thenReturn(true);
		when(p3.isIdentityVerified()).thenReturn(true);
		when(p3.getLinkType()).thenReturn(PulsePeerNode.LinkType.BLUETOOTH_BLE);

		String uuid = "uuid-abc";
		Map<String, Long> negCache = new HashMap<>();
		negCache.put("peer-3:" + uuid, 10_000L);

		List<PulsePeerNode> ordered = PulseMeshCoordinator.selectBridgeCandidatePeers(
				uuid, Arrays.asList(p1, p2, p3), "peer-2", negCache, 5_000L);
		assertEquals(2, ordered.size());
		assertEquals("peer-2", ordered.get(0).getPeerId());
		assertEquals("peer-1", ordered.get(1).getPeerId());
	}

	@Test
	public void testSafeHttpUrlValidation() {
		assertTrue(PulseBrowserFragment.isSafeHttpUrl("https://example.org/news"));
		assertTrue(PulseBrowserFragment.isSafeHttpUrl("http://neverssl.com"));
		assertFalse(PulseBrowserFragment.isSafeHttpUrl("javascript:alert(1)"));
		assertFalse(PulseBrowserFragment.isSafeHttpUrl("file:///etc/passwd"));
		assertFalse(PulseBrowserFragment.isSafeHttpUrl("data:text/html,<script>alert(1)</script>"));
	}

	@Test
	public void testTokenBucketRateLimiterAllowsSmallBurstWithinQuota() {
		TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(10);
		assertEquals(10, limiter.getMaxMbps());
		limiter.acquire(1024);
	}
}
