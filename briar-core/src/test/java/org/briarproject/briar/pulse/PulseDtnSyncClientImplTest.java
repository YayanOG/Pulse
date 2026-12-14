package org.briarproject.briar.pulse;

import org.briarproject.bramble.api.FormatException;
import org.briarproject.bramble.api.client.ClientHelper;
import org.briarproject.bramble.api.client.ContactGroupFactory;
import org.briarproject.bramble.api.contact.Contact;
import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.data.BdfDictionary;
import org.briarproject.bramble.api.data.BdfList;
import org.briarproject.bramble.api.data.BdfReader;
import org.briarproject.bramble.api.data.BdfReaderFactory;
import org.briarproject.bramble.api.data.MetadataEncoder;
import org.briarproject.bramble.api.db.DatabaseComponent;
import org.briarproject.bramble.api.db.Metadata;
import org.briarproject.bramble.api.db.Transaction;
import org.briarproject.bramble.api.sync.Group;
import org.briarproject.bramble.api.sync.InvalidMessageException;
import org.briarproject.bramble.api.sync.Message;
import org.briarproject.bramble.api.sync.MessageId;
import org.briarproject.bramble.api.sync.SyncConstants;
import org.briarproject.bramble.api.system.Clock;
import org.briarproject.bramble.api.versioning.ClientVersioningManager;
import org.briarproject.bramble.test.BrambleMockTestCase;
import org.briarproject.briar.api.pulse.PulseDtnSyncClient;
import org.jmock.Expectations;
import org.jmock.api.Invocation;
import org.jmock.lib.action.CustomAction;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReference;

import static org.briarproject.bramble.api.sync.Group.Visibility.SHARED;
import static org.briarproject.bramble.test.TestUtils.getContact;
import static org.briarproject.bramble.test.TestUtils.getGroup;
import static org.briarproject.bramble.test.TestUtils.getMessage;
import static org.briarproject.bramble.test.TestUtils.getRandomId;
import static org.briarproject.briar.api.pulse.PulseDtnSyncClient.CLIENT_ID;
import static org.briarproject.briar.api.pulse.PulseDtnSyncClient.MAJOR_VERSION;
import static org.briarproject.briar.api.pulse.PulseDtnSyncClient.MAX_SINGLE_BRAMBLE_DTN_BYTES;
import static org.briarproject.briar.api.pulse.PulseDtnSyncClient.MAX_TOTAL_DTN_PAYLOAD_BYTES;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class PulseDtnSyncClientImplTest extends BrambleMockTestCase {

	private final DatabaseComponent db = context.mock(DatabaseComponent.class);
	private final ClientHelper clientHelper = context.mock(ClientHelper.class);
	private final ClientVersioningManager clientVersioningManager =
			context.mock(ClientVersioningManager.class);
	private final ContactGroupFactory contactGroupFactory =
			context.mock(ContactGroupFactory.class);
	private final MetadataEncoder metadataEncoder =
			context.mock(MetadataEncoder.class);
	private final BdfReaderFactory bdfReaderFactory =
			context.mock(BdfReaderFactory.class);
	private final Clock clock = context.mock(Clock.class);

	private final Executor directExecutor = new Executor() {
		@Override
		public void execute(Runnable command) {
			command.run();
		}
	};

	private final Group localGroup = getGroup(CLIENT_ID, MAJOR_VERSION);
	private final Contact contact = getContact();
	private final Group contactGroup = getGroup(CLIENT_ID, MAJOR_VERSION);

	private PulseDtnSyncClientImpl createClient() {
		return new PulseDtnSyncClientImpl(db, directExecutor, clientHelper,
				clientVersioningManager, contactGroupFactory, metadataEncoder,
				bdfReaderFactory, clock);
	}

	private void openDatabase(PulseDtnSyncClientImpl client) throws Exception {
		Transaction txn = new Transaction(null, false);
		context.checking(new Expectations() {{
			oneOf(contactGroupFactory).createLocalGroup(CLIENT_ID, MAJOR_VERSION);
			will(returnValue(localGroup));
			oneOf(db).containsGroup(txn, localGroup.getId());
			will(returnValue(true));
		}});
		client.onDatabaseOpened(txn);
	}

	@Test
	public void testEmptyAndNullPayloadsRejectedWithoutCrash() throws Exception {
		PulseDtnSyncClientImpl client = createClient();
		openDatabase(client);

		final List<String> diagEvents = new ArrayList<String>();
		client.setDiagnosticListener(new PulseDtnSyncClient.DtnDiagnosticListener() {
			@Override
			public void onDtnDiagnosticEvent(String category, String message) {
				diagEvents.add(category + ":" + message);
			}
		});

		client.broadcastDtnBundle(null);
		client.broadcastDtnBundle(new byte[0]);
		client.broadcastDtnBundle(new byte[MAX_TOTAL_DTN_PAYLOAD_BYTES + 1]);

		assertEquals(3, diagEvents.size());
	}

	@Test
	public void test32KiBPayloadChunksAndReassembles() throws Exception {
		assertPayloadChunksAndReassembles(32_768);
	}

	@Test
	public void test64KiBPayloadChunksAndReassembles() throws Exception {
		assertPayloadChunksAndReassembles(64 * 1024);
	}

	private void assertPayloadChunksAndReassembles(int payloadLen) throws Exception {
		PulseDtnSyncClientImpl client = createClient();
		openDatabase(client);

		byte[] original = new byte[payloadLen];
		new Random(42L + payloadLen).nextBytes(original);

		final List<BdfList> capturedBodies = new ArrayList<BdfList>();
		final Transaction writeTxn = new Transaction(null, false);
		final long now = 1_700_000_000_000L;

		context.checking(new Expectations() {{
			oneOf(db).startTransaction(false);
			will(returnValue(writeTxn));
			oneOf(clock).currentTimeMillis();
			will(returnValue(now));
			oneOf(db).getContacts(writeTxn);
			will(returnValue(Collections.singletonList(contact)));
			oneOf(clientVersioningManager).getClientVisibility(
					writeTxn, contact.getId(), CLIENT_ID, MAJOR_VERSION);
			will(returnValue(SHARED));
			oneOf(contactGroupFactory).createContactGroup(
					CLIENT_ID, MAJOR_VERSION, contact);
			will(returnValue(contactGroup));
			allowing(clientHelper).createMessage(
					with(contactGroup.getId()), with(now), with(any(BdfList.class)));
			will(new CustomAction("capture and validate chunk size") {
				@Override
				public Object invoke(Invocation invocation) throws Throwable {
					BdfList list = (BdfList) invocation.getParameter(2);
					assertEquals(4, list.size());
					byte[] chunk = list.getRaw(3);
					assertTrue(chunk.length > 0);
					assertTrue(chunk.length <= MAX_SINGLE_BRAMBLE_DTN_BYTES);
					// Ensure Bramble 32 KiB limit is respected even with BDF framing overhead
					assertTrue(chunk.length + 128 <= SyncConstants.MAX_MESSAGE_BODY_LENGTH);
					capturedBodies.add(list);
					return getMessage(contactGroup.getId(), chunk.length + 64);
				}
			});
			allowing(clientHelper).addLocalMessage(
					with(writeTxn), with(any(Message.class)),
					with(any(BdfDictionary.class)), with(true), with(false));
			allowing(db).setCleanupTimerDuration(
					with(writeTxn), with(any(MessageId.class)),
					with(PulseDtnSyncClientImpl.DTN_CLEANUP_DURATION_MS));
			allowing(db).startCleanupTimer(
					with(writeTxn), with(any(MessageId.class)));
			will(returnValue(now + PulseDtnSyncClientImpl.DTN_CLEANUP_DURATION_MS));
			oneOf(db).commitTransaction(writeTxn);
			oneOf(db).endTransaction(writeTxn);
		}});

		client.broadcastDtnBundle(original);

		int expectedChunks = (payloadLen + MAX_SINGLE_BRAMBLE_DTN_BYTES - 1)
				/ MAX_SINGLE_BRAMBLE_DTN_BYTES;
		assertEquals(expectedChunks, capturedBodies.size());

		// Reassemble in reverse order via incomingMessage()
		final AtomicReference<byte[]> reassembled = new AtomicReference<byte[]>();
		client.setBundleListener(new PulseDtnSyncClient.DtnBundleListener() {
			@Override
			public void onDtnBundleReceived(ContactId fromContact, byte[] bundlePayload) {
				assertEquals(contact.getId(), fromContact);
				reassembled.set(bundlePayload);
			}
		});

		final Transaction readTxn = new Transaction(null, true);
		final Metadata meta = new Metadata();
		for (int i = capturedBodies.size() - 1; i >= 0; i--) {
			final BdfList chunkBody = capturedBodies.get(i);
			final Message msg = new Message(new MessageId(getRandomId()),
					contactGroup.getId(), now, new byte[]{1, 2, 3});
			context.checking(new Expectations() {{
				oneOf(clientHelper).toList(msg);
				will(returnValue(chunkBody));
				oneOf(clientHelper).getContactId(readTxn, contactGroup.getId());
				will(returnValue(contact.getId()));
				oneOf(clock).currentTimeMillis();
				will(returnValue(now + 100L));
				oneOf(db).deleteMessage(readTxn, msg.getId());
				oneOf(db).deleteMessageMetadata(readTxn, msg.getId());
			}});
			client.incomingMessage(readTxn, msg, meta);
		}

		assertNotNull(reassembled.get());
		assertArrayEquals(original, reassembled.get());
	}

	@Test
	public void testDefensiveCatchPreventsDatabaseExecutorCrash() throws Exception {
		PulseDtnSyncClientImpl client = createClient();
		openDatabase(client);

		final List<String> diagEvents = new ArrayList<String>();
		client.setDiagnosticListener(new PulseDtnSyncClient.DtnDiagnosticListener() {
			@Override
			public void onDtnDiagnosticEvent(String category, String message) {
				diagEvents.add(category + ":" + message);
			}
		});

		final Transaction writeTxn = new Transaction(null, false);
		final long now = 1_700_000_000_000L;
		context.checking(new Expectations() {{
			oneOf(db).startTransaction(false);
			will(returnValue(writeTxn));
			oneOf(clock).currentTimeMillis();
			will(returnValue(now));
			oneOf(db).getContacts(writeTxn);
			will(returnValue(Collections.singletonList(contact)));
			oneOf(clientVersioningManager).getClientVisibility(
					writeTxn, contact.getId(), CLIENT_ID, MAJOR_VERSION);
			will(returnValue(SHARED));
			oneOf(contactGroupFactory).createContactGroup(
					CLIENT_ID, MAJOR_VERSION, contact);
			will(returnValue(contactGroup));
			oneOf(clientHelper).createMessage(
					with(contactGroup.getId()), with(now), with(any(BdfList.class)));
			will(throwException(new IllegalArgumentException("Simulated >32 KiB overflow")));
			oneOf(db).endTransaction(writeTxn);
		}});

		// Must not throw into @DatabaseExecutor
		client.broadcastDtnBundle(new byte[1024]);
		assertEquals(1, diagEvents.size());
		assertTrue(diagEvents.get(0).contains("IllegalArgumentException"));
	}

	@Test(expected = InvalidMessageException.class)
	public void testValidateMessageRejectsOversizedSingleChunk() throws Exception {
		PulseDtnSyncClientImpl client = createClient();
		final BdfReader reader = context.mock(BdfReader.class);
		final Message msg = getMessage(contactGroup.getId(), 100);
		final BdfList oversized = BdfList.of(new byte[MAX_SINGLE_BRAMBLE_DTN_BYTES + 1]);

		context.checking(new Expectations() {{
			oneOf(bdfReaderFactory).createReader(with(any(ByteArrayInputStream.class)));
			will(returnValue(reader));
			oneOf(reader).readList();
			will(returnValue(oversized));
			oneOf(reader).eof();
			will(returnValue(true));
		}});

		client.validateMessage(msg, contactGroup);
	}
}
