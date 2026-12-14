package org.pulse.mesh.net;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AdGuardDnsResolverTest {

	@Test
	public void testDetectsIpv4ZeroSinkholeResponse() throws Exception {
		byte[] query = AdGuardDnsResolver.buildDnsQueryPacket(0x1234, "ad.doubleclick.net", 1);
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		DataOutputStream dos = new DataOutputStream(bos);
		// Header: ID=0x1234, Flags=0x8180 (QR=1, RA=1, NOERROR), QD=1, AN=1, NS=0, AR=0
		dos.writeShort(0x1234);
		dos.writeShort(0x8180);
		dos.writeShort(1);
		dos.writeShort(1);
		dos.writeShort(0);
		dos.writeShort(0);
		// Copy question section from query (skip 12-byte header)
		dos.write(query, 12, query.length - 12);
		// Answer: pointer 0xC00C, TYPE A (1), CLASS IN (1), TTL 300, RDLENGTH 4, 0.0.0.0
		dos.writeShort(0xC00C);
		dos.writeShort(1);
		dos.writeShort(1);
		dos.writeInt(300);
		dos.writeShort(4);
		dos.write(new byte[]{0, 0, 0, 0});

		AdGuardDnsResolver.ParsedDnsReply reply =
				AdGuardDnsResolver.parseDnsResponsePacket(bos.toByteArray(), "ad.doubleclick.net");
		assertEquals(0, reply.rcode);
		assertTrue("0.0.0.0 from AdGuard DNS must be flagged as sinkholed", reply.sinkholed);
		assertTrue(reply.addresses.isEmpty());
	}

	@Test
	public void testDetectsIpv6ZeroSinkholeAndNxdomain() throws Exception {
		byte[] query = AdGuardDnsResolver.buildDnsQueryPacket(0x5678, "tracker.example.com", 28);
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		DataOutputStream dos = new DataOutputStream(bos);
		dos.writeShort(0x5678);
		dos.writeShort(0x8180);
		dos.writeShort(1);
		dos.writeShort(1);
		dos.writeShort(0);
		dos.writeShort(0);
		dos.write(query, 12, query.length - 12);
		// Answer: pointer 0xC00C, TYPE AAAA (28), CLASS IN (1), TTL 120, RDLENGTH 16, ::
		dos.writeShort(0xC00C);
		dos.writeShort(28);
		dos.writeShort(1);
		dos.writeInt(120);
		dos.writeShort(16);
		dos.write(new byte[16]);

		AdGuardDnsResolver.ParsedDnsReply v6Reply =
				AdGuardDnsResolver.parseDnsResponsePacket(bos.toByteArray(), "tracker.example.com");
		assertTrue(":: from AdGuard DNS must be flagged as sinkholed", v6Reply.sinkholed);
		assertTrue(v6Reply.addresses.isEmpty());

		// NXDOMAIN packet (RCODE = 3, ANCOUNT = 0)
		ByteArrayOutputStream nxBos = new ByteArrayOutputStream();
		DataOutputStream nxDos = new DataOutputStream(nxBos);
		nxDos.writeShort(0x5679);
		nxDos.writeShort(0x8183); // RCODE = 3 (NXDOMAIN)
		nxDos.writeShort(1);
		nxDos.writeShort(0);
		nxDos.writeShort(0);
		nxDos.writeShort(0);
		nxDos.write(query, 12, query.length - 12);

		AdGuardDnsResolver.ParsedDnsReply nxReply =
				AdGuardDnsResolver.parseDnsResponsePacket(nxBos.toByteArray(), "tracker.example.com");
		assertEquals(3, nxReply.rcode);
		assertTrue(nxReply.addresses.isEmpty());
	}

	@Test
	public void testParsesValidPublicDnsAnswer() throws Exception {
		byte[] query = AdGuardDnsResolver.buildDnsQueryPacket(0x2222, "wikipedia.org", 1);
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		DataOutputStream dos = new DataOutputStream(bos);
		dos.writeShort(0x2222);
		dos.writeShort(0x8180);
		dos.writeShort(1);
		dos.writeShort(1);
		dos.writeShort(0);
		dos.writeShort(0);
		dos.write(query, 12, query.length - 12);
		dos.writeShort(0xC00C);
		dos.writeShort(1);
		dos.writeShort(1);
		dos.writeInt(600);
		dos.writeShort(4);
		dos.write(new byte[]{(byte) 198, 35, 26, 96});

		AdGuardDnsResolver.ParsedDnsReply reply =
				AdGuardDnsResolver.parseDnsResponsePacket(bos.toByteArray(), "wikipedia.org");
		assertEquals(0, reply.rcode);
		assertFalse(reply.sinkholed);
		assertEquals(1, reply.addresses.size());
		assertEquals("198.35.26.96", reply.addresses.get(0).getHostAddress());
	}

	@Test
	public void testRejectsMismatchedTxIdAndMismatchedQuestionDomain() throws Exception {
		byte[] query = AdGuardDnsResolver.buildDnsQueryPacket(0x1111, "wikipedia.org", 1);
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		DataOutputStream dos = new DataOutputStream(bos);
		dos.writeShort(0x1111);
		dos.writeShort(0x8180);
		dos.writeShort(1);
		dos.writeShort(1);
		dos.writeShort(0);
		dos.writeShort(0);
		dos.write(query, 12, query.length - 12);
		dos.writeShort(0xC00C);
		dos.writeShort(1);
		dos.writeShort(1);
		dos.writeInt(300);
		dos.writeShort(4);
		dos.write(new byte[]{(byte) 198, 35, 26, 96});
		byte[] validPkt = bos.toByteArray();

		// Matching txId & host succeeds
		AdGuardDnsResolver.ParsedDnsReply ok =
				AdGuardDnsResolver.parseDnsResponsePacket(validPkt, 0x1111, "wikipedia.org");
		assertEquals(1, ok.addresses.size());

		// Wrong txId must fail
		boolean txRejected = false;
		try {
			AdGuardDnsResolver.parseDnsResponsePacket(validPkt, 0x9999, "wikipedia.org");
		} catch (IOException expected) {
			txRejected = true;
		}
		assertTrue("Spoofed txId must be rejected", txRejected);

		// Wrong domain in Question must fail
		boolean domainRejected = false;
		try {
			AdGuardDnsResolver.parseDnsResponsePacket(validPkt, 0x1111, "evil.example.com");
		} catch (IOException expected) {
			domainRejected = true;
		}
		assertTrue("Mismatched Question domain must be rejected", domainRejected);
	}
}
