package org.briarproject.briar.pulse;

import org.briarproject.bramble.api.client.ClientHelper;
import org.briarproject.bramble.api.client.ContactGroupFactory;
import org.briarproject.bramble.api.contact.Contact;
import org.briarproject.bramble.api.data.BdfDictionary;
import org.briarproject.bramble.api.data.BdfEntry;
import org.briarproject.bramble.api.data.BdfList;
import org.briarproject.bramble.api.data.BdfReaderFactory;
import org.briarproject.bramble.api.data.MetadataEncoder;
import org.briarproject.bramble.api.data.MetadataParser;
import org.briarproject.bramble.api.db.DatabaseComponent;
import org.briarproject.bramble.api.db.Metadata;
import org.briarproject.bramble.api.db.Transaction;
import org.briarproject.bramble.api.event.Event;
import org.briarproject.bramble.api.event.EventBus;
import org.briarproject.bramble.api.sync.Group;
import org.briarproject.bramble.api.sync.GroupId;
import org.briarproject.bramble.api.sync.Message;
import org.briarproject.bramble.api.sync.MessageId;
import org.briarproject.bramble.api.system.Clock;
import org.briarproject.bramble.api.versioning.ClientVersioningManager;
import org.briarproject.bramble.test.BrambleMockTestCase;
import org.briarproject.briar.api.pulse.PulseMediaEvent;
import org.briarproject.briar.api.pulse.PulseMediaItem;
import org.briarproject.briar.api.pulse.PulseMediaManager;
import org.jmock.Expectations;
import org.jmock.api.Invocation;
import org.jmock.lib.action.CustomAction;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.briarproject.bramble.api.sync.Group.Visibility.SHARED;
import static org.briarproject.bramble.test.TestUtils.getContact;
import static org.briarproject.bramble.test.TestUtils.getGroup;
import static org.briarproject.bramble.test.TestUtils.getMessage;
import static org.briarproject.bramble.test.TestUtils.getRandomId;
import static org.briarproject.briar.api.pulse.PulseMediaManager.CLIENT_ID;
import static org.briarproject.briar.api.pulse.PulseMediaManager.MAJOR_VERSION;
import static org.briarproject.briar.api.pulse.PulseMediaManager.MAX_CHUNK_BYTES;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class PulseMediaManagerImplTest extends BrambleMockTestCase {

	private final DatabaseComponent db = context.mock(DatabaseComponent.class);
	private final ClientHelper clientHelper = context.mock(ClientHelper.class);
	private final ClientVersioningManager clientVersioningManager =
			context.mock(ClientVersioningManager.class);
	private final ContactGroupFactory contactGroupFactory =
			context.mock(ContactGroupFactory.class);
	private final MetadataParser metadataParser =
			context.mock(MetadataParser.class);
	private final MetadataEncoder metadataEncoder =
			context.mock(MetadataEncoder.class);
	private final BdfReaderFactory bdfReaderFactory =
			context.mock(BdfReaderFactory.class);
	private final Clock clock = context.mock(Clock.class);
	private final EventBus eventBus = context.mock(EventBus.class);

	private final Contact contact = getContact();
	private final Group contactGroup = getGroup(CLIENT_ID, MAJOR_VERSION);
	private final GroupId targetGroupId = new GroupId(getRandomId());

	private File tempDir;

	@Before
	public void setUp() throws Exception {
		tempDir = File.createTempFile("pulse_media_test_", "");
		//noinspection ResultOfMethodCallIgnored
		tempDir.delete();
		//noinspection ResultOfMethodCallIgnored
		tempDir.mkdirs();
	}

	@After
	public void tearDown() {
		deleteRecursive(tempDir);
	}

	private void deleteRecursive(File f) {
		if (f == null || !f.exists()) return;
		File[] children = f.listFiles();
		if (children != null) {
			for (File c : children) deleteRecursive(c);
		}
		//noinspection ResultOfMethodCallIgnored
		f.delete();
	}

	private PulseMediaManagerImpl createManager() {
		PulseMediaManagerImpl mgr = new PulseMediaManagerImpl(
				db, clientHelper, clientVersioningManager, contactGroupFactory,
				metadataParser, metadataEncoder, bdfReaderFactory, clock, eventBus);
		mgr.setStorageDir(new File(tempDir, "pulse_videos"));
		return mgr;
	}

	@Test
	public void testSendVideoUsesNonTemporaryMessagesAndCleanupTimers() throws Exception {
		PulseMediaManagerImpl mgr = createManager();
		byte[] videoData = new byte[MAX_CHUNK_BYTES + 1234];
		new Random(77L).nextBytes(videoData);
		File srcMp4 = new File(tempDir, "sample.mp4");
		try (FileOutputStream fos = new FileOutputStream(srcMp4)) {
			fos.write(videoData);
		}

		final Transaction writeTxn = new Transaction(null, false);
		final long now = 1_700_000_000_000L;
		final List<Boolean> temporaryFlags = new ArrayList<Boolean>();

		context.checking(new Expectations() {{
			oneOf(clock).currentTimeMillis();
			will(returnValue(now));
			oneOf(db).startTransaction(false);
			will(returnValue(writeTxn));
			oneOf(db).getContact(writeTxn, contact.getId());
			will(returnValue(contact));
			oneOf(clientVersioningManager).getClientVisibility(
					writeTxn, contact.getId(), CLIENT_ID, MAJOR_VERSION);
			will(returnValue(SHARED));
			oneOf(contactGroupFactory).createContactGroup(
					CLIENT_ID, MAJOR_VERSION, contact);
			will(returnValue(contactGroup));
			exactly(3).of(clientHelper).createMessage(
					with(contactGroup.getId()), with(any(Long.class)), with(any(BdfList.class)));
			will(new CustomAction("create media message") {
				@Override
				public Object invoke(Invocation invocation) {
					return getMessage(contactGroup.getId(), 1024);
				}
			});
			exactly(3).of(clientHelper).addLocalMessage(
					with(writeTxn), with(any(Message.class)),
					with(any(BdfDictionary.class)), with(true), with(any(Boolean.class)));
			will(new CustomAction("capture temporary flag") {
				@Override
				public Object invoke(Invocation invocation) {
					temporaryFlags.add((Boolean) invocation.getParameter(4));
					return null;
				}
			});
			exactly(3).of(db).setCleanupTimerDuration(
					with(writeTxn), with(any(MessageId.class)),
					with(PulseMediaManagerImpl.VIDEO_CLEANUP_DURATION_MS));
			exactly(3).of(db).startCleanupTimer(
					with(writeTxn), with(any(MessageId.class)));
			will(returnValue(now + PulseMediaManagerImpl.VIDEO_CLEANUP_DURATION_MS));
			oneOf(db).commitTransaction(writeTxn);
			oneOf(db).endTransaction(writeTxn);
			oneOf(eventBus).broadcast(with(any(PulseMediaEvent.class)));
		}});

		PulseMediaItem item = mgr.sendVideoToContact(
				contact.getId(), targetGroupId, srcMp4, new byte[]{1, 2, 3},
				4000L, 640, 360, "test");

		assertEquals(2, item.getChunkCount());
		assertEquals(3, temporaryFlags.size());
		for (Boolean temporary : temporaryFlags) {
			assertEquals(Boolean.FALSE, temporary);
		}
	}

	@Test
	public void testOutOfOrderOrphanChunksAssembleOnManifestAndDeleteIncomingBody()
			throws Exception {
		PulseMediaManagerImpl mgr = createManager();

		byte[] original = new byte[MAX_CHUNK_BYTES + 777];
		new Random(99L).nextBytes(original);
		String expectedSha = PulseMediaManagerImpl.sha256Hex(original);
		String mediaId = "orphan-media-001";
		byte[] chunk0 = Arrays.copyOfRange(original, 0, MAX_CHUNK_BYTES);
		byte[] chunk1 = Arrays.copyOfRange(original, MAX_CHUNK_BYTES, original.length);

		final Transaction txn = new Transaction(null, false);
		final Metadata chunkMeta = new Metadata();
		final Metadata manifestMeta = new Metadata();
		final BdfDictionary chunkDict = BdfDictionary.of(new BdfEntry("type", 2));
		final BdfDictionary manifestDict = BdfDictionary.of(new BdfEntry("type", 1));

		final BdfList chunk0Body = BdfList.of(2, mediaId, 0, chunk0);
		final BdfList chunk1Body = BdfList.of(2, mediaId, 1, chunk1);
		final BdfList manifestBody = BdfList.of(
				1, mediaId, targetGroupId.getBytes(), "video/mp4",
				3500L, 640, 360, (long) original.length, 2,
				expectedSha, new byte[]{9, 8}, "caption");

		final Message msgChunk0 = new Message(new MessageId(getRandomId()),
				contactGroup.getId(), 1000L, new byte[]{1});
		final Message msgChunk1 = new Message(new MessageId(getRandomId()),
				contactGroup.getId(), 1001L, new byte[]{2});
		final Message msgManifest = new Message(new MessageId(getRandomId()),
				contactGroup.getId(), 1002L, new byte[]{3});

		final List<PulseMediaEvent> broadcasted = new ArrayList<PulseMediaEvent>();

		context.checking(new Expectations() {{
			// Chunk 0 arrives BEFORE manifest
			oneOf(metadataParser).parse(chunkMeta);
			will(returnValue(chunkDict));
			oneOf(clientHelper).toList(msgChunk0);
			will(returnValue(chunk0Body));
			oneOf(clientHelper).getContactId(txn, contactGroup.getId());
			will(returnValue(contact.getId()));
			oneOf(db).deleteMessage(txn, msgChunk0.getId());
			oneOf(db).deleteMessageMetadata(txn, msgChunk0.getId());

			// Chunk 1 arrives BEFORE manifest
			oneOf(metadataParser).parse(chunkMeta);
			will(returnValue(chunkDict));
			oneOf(clientHelper).toList(msgChunk1);
			will(returnValue(chunk1Body));
			oneOf(clientHelper).getContactId(txn, contactGroup.getId());
			will(returnValue(contact.getId()));
			oneOf(db).deleteMessage(txn, msgChunk1.getId());
			oneOf(db).deleteMessageMetadata(txn, msgChunk1.getId());

			// Manifest arrives LAST and must adopt orphan chunks & assemble
			oneOf(metadataParser).parse(manifestMeta);
			will(returnValue(manifestDict));
			oneOf(clientHelper).toList(msgManifest);
			will(returnValue(manifestBody));
			oneOf(clientHelper).getContactId(txn, contactGroup.getId());
			will(returnValue(contact.getId()));
			oneOf(db).deleteMessage(txn, msgManifest.getId());
			oneOf(db).deleteMessageMetadata(txn, msgManifest.getId());
			oneOf(eventBus).broadcast(with(any(Event.class)));
			will(new CustomAction("capture media event") {
				@Override
				public Object invoke(Invocation invocation) {
					broadcasted.add((PulseMediaEvent) invocation.getParameter(0));
					return null;
				}
			});
		}});

		mgr.incomingMessage(txn, msgChunk0, chunkMeta);
		mgr.incomingMessage(txn, msgChunk1, chunkMeta);
		mgr.incomingMessage(txn, msgManifest, manifestMeta);

		assertEquals(1, broadcasted.size());
		PulseMediaItem assembledItem = broadcasted.get(0).getItem();
		assertTrue(assembledItem.isComplete());
		assertNotNull(assembledItem.getLocalFilePath());
		File outFile = new File(assembledItem.getLocalFilePath());
		assertTrue(outFile.isFile());
		byte[] actual = new byte[original.length];
		try (FileInputStream fis = new FileInputStream(outFile)) {
			int total = 0;
			while (total < actual.length) {
				int n = fis.read(actual, total, actual.length - total);
				if (n == -1) break;
				total += n;
			}
			assertEquals(original.length, total);
		}
		assertArrayEquals(original, actual);
	}
}
