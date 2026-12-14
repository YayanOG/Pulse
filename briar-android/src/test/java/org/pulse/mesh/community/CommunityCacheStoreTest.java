package org.pulse.mesh.community;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

public class CommunityCacheStoreTest {

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();

	@Test
	public void testPreservesHttpMetadataAndRespectsTtl() throws Exception {
		CommunityCacheStore store = new CommunityCacheStore(tmp.newFolder("cache"), 1);
		byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);

		store.put("https://example.org/api", 200, "application/json; charset=utf-8",
				"gzip", 60_000L, body);

		CommunityCacheStore.CacheRecord rec = store.getRecord("https://example.org/api");
		assertNotNull(rec);
		assertEquals(200, rec.statusCode);
		assertEquals("application/json; charset=utf-8", rec.contentType);
		assertEquals("gzip", rec.contentEncoding);
		assertArrayEquals(body, rec.body);

		byte[] encoded = store.getEncodedRecord("https://example.org/api");
		CommunityCacheStore.CacheRecord decoded = CommunityCacheStore.CacheRecord.decode(encoded);
		assertNotNull(decoded);
		assertEquals("application/json; charset=utf-8", decoded.contentType);
		assertEquals("gzip", decoded.contentEncoding);

		// Short TTL entry must expire and be evicted
		store.put("https://example.org/short", 200, "text/html", "", 50L,
				"<html>hi</html>".getBytes(StandardCharsets.UTF_8));
		Thread.sleep(90L);
		assertNull("Expired entry must return null", store.getRecord("https://example.org/short"));
		assertNull("Expired entry raw bytes must return null", store.get("https://example.org/short"));
	}
}
