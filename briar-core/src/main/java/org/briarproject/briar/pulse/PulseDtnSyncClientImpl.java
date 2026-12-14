package org.briarproject.briar.pulse;

import org.briarproject.bramble.api.FormatException;
import org.briarproject.bramble.api.cleanup.CleanupHook;
import org.briarproject.bramble.api.client.ClientHelper;
import org.briarproject.bramble.api.client.ContactGroupFactory;
import org.briarproject.bramble.api.contact.Contact;
import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.contact.ContactManager.ContactHook;
import org.briarproject.bramble.api.data.BdfDictionary;
import org.briarproject.bramble.api.data.BdfEntry;
import org.briarproject.bramble.api.data.BdfList;
import org.briarproject.bramble.api.data.BdfReader;
import org.briarproject.bramble.api.data.BdfReaderFactory;
import org.briarproject.bramble.api.data.MetadataEncoder;
import org.briarproject.bramble.api.db.DatabaseComponent;
import org.briarproject.bramble.api.db.DatabaseExecutor;
import org.briarproject.bramble.api.db.DbException;
import org.briarproject.bramble.api.db.Metadata;
import org.briarproject.bramble.api.db.Transaction;
import org.briarproject.bramble.api.lifecycle.LifecycleManager.OpenDatabaseHook;
import org.briarproject.bramble.api.sync.Group;
import org.briarproject.bramble.api.sync.Group.Visibility;
import org.briarproject.bramble.api.sync.GroupId;
import org.briarproject.bramble.api.sync.InvalidMessageException;
import org.briarproject.bramble.api.sync.Message;
import org.briarproject.bramble.api.sync.MessageContext;
import org.briarproject.bramble.api.sync.MessageId;
import org.briarproject.bramble.api.sync.validation.IncomingMessageHook;
import org.briarproject.bramble.api.sync.validation.MessageValidator;
import org.briarproject.bramble.api.system.Clock;
import org.briarproject.bramble.api.versioning.ClientVersioningManager;
import org.briarproject.bramble.api.versioning.ClientVersioningManager.ClientVersioningHook;
import org.briarproject.briar.api.pulse.PulseDtnSyncClient;
import org.briarproject.nullsafety.NotNullByDefault;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.logging.Logger;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

import static java.util.logging.Level.WARNING;
import static java.util.logging.Logger.getLogger;
import static org.briarproject.bramble.api.sync.Group.Visibility.SHARED;
import static org.briarproject.bramble.api.sync.validation.IncomingMessageHook.DeliveryAction.ACCEPT_DO_NOT_SHARE;
import static org.briarproject.bramble.util.LogUtils.logException;

@Singleton
@NotNullByDefault
class PulseDtnSyncClientImpl implements PulseDtnSyncClient, OpenDatabaseHook,
		ContactHook, ClientVersioningHook, IncomingMessageHook,
		MessageValidator, CleanupHook {

	private static final Logger LOG =
			getLogger(PulseDtnSyncClientImpl.class.getName());
	static final long DTN_CLEANUP_DURATION_MS = 48L * 60L * 60L * 1000L;
	private static final String KEY_TS = "ts";
	private static final int MAX_CHUNKS =
			(MAX_TOTAL_DTN_PAYLOAD_BYTES + MAX_SINGLE_BRAMBLE_DTN_BYTES - 1)
					/ MAX_SINGLE_BRAMBLE_DTN_BYTES;
	private static final int MAX_PENDING_ASSEMBLIES = 32;
	private static final long ASSEMBLY_TTL_MS = 10L * 60L * 1000L;

	private static final class ChunkAssembly {
		final int totalChunks;
		final byte[][] chunks;
		final long createdAtMs;
		int receivedCount = 0;
		int totalBytes = 0;

		ChunkAssembly(int totalChunks, long createdAtMs) {
			this.totalChunks = totalChunks;
			this.chunks = new byte[totalChunks][];
			this.createdAtMs = createdAtMs;
		}
	}

	private final DatabaseComponent db;
	private final Executor dbExecutor;
	private final ClientHelper clientHelper;
	private final ClientVersioningManager clientVersioningManager;
	private final ContactGroupFactory contactGroupFactory;
	private final MetadataEncoder metadataEncoder;
	private final BdfReaderFactory bdfReaderFactory;
	private final Clock clock;

	private final Object assemblyLock = new Object();
	private final Map<String, ChunkAssembly> pendingAssemblies =
			new HashMap<String, ChunkAssembly>();

	@Nullable
	private volatile DtnBundleListener listener;
	@Nullable
	private volatile DtnDiagnosticListener diagnosticListener;
	private volatile boolean dbOpened = false;

	@Inject
	PulseDtnSyncClientImpl(
			DatabaseComponent db,
			@DatabaseExecutor Executor dbExecutor,
			ClientHelper clientHelper,
			ClientVersioningManager clientVersioningManager,
			ContactGroupFactory contactGroupFactory,
			MetadataEncoder metadataEncoder,
			BdfReaderFactory bdfReaderFactory,
			Clock clock) {
		this.db = db;
		this.dbExecutor = dbExecutor;
		this.clientHelper = clientHelper;
		this.clientVersioningManager = clientVersioningManager;
		this.contactGroupFactory = contactGroupFactory;
		this.metadataEncoder = metadataEncoder;
		this.bdfReaderFactory = bdfReaderFactory;
		this.clock = clock;
	}

	@Override
	public void setBundleListener(DtnBundleListener listener) {
		this.listener = listener;
	}

	@Override
	public void setDiagnosticListener(@Nullable DtnDiagnosticListener listener) {
		this.diagnosticListener = listener;
	}

	private void reportDiagnostic(String message) {
		DtnDiagnosticListener dl = diagnosticListener;
		if (dl != null) {
			try {
				dl.onDtnDiagnosticEvent("DTN", message);
			} catch (Throwable ignored) {
			}
		}
	}

	@Override
	public void onDatabaseOpened(Transaction txn) throws DbException {
		dbOpened = true;
		Group localGroup = contactGroupFactory.createLocalGroup(
				CLIENT_ID, MAJOR_VERSION);
		if (db.containsGroup(txn, localGroup.getId())) return;
		db.addGroup(txn, localGroup);
		for (Contact c : db.getContacts(txn)) addingContact(txn, c);
	}

	@Override
	public void addingContact(Transaction txn, Contact c) throws DbException {
		Group g = getContactGroup(c);
		if (!db.containsGroup(txn, g.getId())) db.addGroup(txn, g);
		Visibility v = clientVersioningManager.getClientVisibility(
				txn, c.getId(), CLIENT_ID, MAJOR_VERSION);
		db.setGroupVisibility(txn, c.getId(), g.getId(), v);
		clientHelper.setContactId(txn, g.getId(), c.getId());
	}

	@Override
	public void removingContact(Transaction txn, Contact c) throws DbException {
		Group g = getContactGroup(c);
		if (db.containsGroup(txn, g.getId())) db.removeGroup(txn, g);
	}

	@Override
	public void onClientVisibilityChanging(Transaction txn, Contact c,
			Visibility v) throws DbException {
		db.setGroupVisibility(txn, c.getId(), getContactGroup(c).getId(), v);
	}

	private Group getContactGroup(Contact c) {
		return contactGroupFactory.createContactGroup(
				CLIENT_ID, MAJOR_VERSION, c);
	}

	@Override
	public MessageContext validateMessage(Message m, Group g)
			throws InvalidMessageException {
		try {
			BdfReader reader = bdfReaderFactory.createReader(
					new ByteArrayInputStream(m.getBody()));
			BdfList list = reader.readList();
			if (!reader.eof()) {
				throw new InvalidMessageException("Invalid Pulse DTN msg");
			}
			if (list.size() == 1) {
				byte[] raw = list.getRaw(0);
				if (raw.length == 0 || raw.length > MAX_SINGLE_BRAMBLE_DTN_BYTES) {
					throw new InvalidMessageException("Invalid Pulse DTN payload length");
				}
			} else if (list.size() == 4) {
				String transferId = list.getString(0);
				int chunkIndex = list.getInt(1);
				int totalChunks = list.getInt(2);
				byte[] chunk = list.getRaw(3);
				if (transferId.isEmpty() || transferId.length() > 64
						|| totalChunks < 2 || totalChunks > MAX_CHUNKS
						|| chunkIndex < 0 || chunkIndex >= totalChunks
						|| chunk.length == 0
						|| chunk.length > MAX_SINGLE_BRAMBLE_DTN_BYTES) {
					throw new InvalidMessageException("Invalid Pulse DTN chunk");
				}
			} else {
				throw new InvalidMessageException("Invalid Pulse DTN msg");
			}
			Metadata meta = metadataEncoder.encode(
					BdfDictionary.of(new BdfEntry(KEY_TS, m.getTimestamp())));
			return new MessageContext(meta);
		} catch (IOException e) {
			throw new InvalidMessageException(e);
		}
	}

	@Override
	public DeliveryAction incomingMessage(Transaction txn, Message m,
			Metadata meta) throws DbException, InvalidMessageException {
		DtnBundleListener l = listener;
		if (l != null) {
			try {
				BdfList list = clientHelper.toList(m);
				ContactId contactId =
						clientHelper.getContactId(txn, m.getGroupId());
				if (list.size() == 1) {
					byte[] payload = list.getRaw(0);
					l.onDtnBundleReceived(contactId, payload);
				} else if (list.size() == 4) {
					String transferId = list.getString(0);
					int chunkIndex = list.getInt(1);
					int totalChunks = list.getInt(2);
					byte[] chunk = list.getRaw(3);
					byte[] assembled = addChunkAndTryAssemble(
							contactId, transferId, chunkIndex, totalChunks, chunk);
					if (assembled != null) {
						l.onDtnBundleReceived(contactId, assembled);
					}
				} else {
					throw new InvalidMessageException("Invalid Pulse DTN msg");
				}
			} catch (FormatException e) {
				throw new InvalidMessageException(e);
			}
		}
		db.deleteMessage(txn, m.getId());
		db.deleteMessageMetadata(txn, m.getId());
		return ACCEPT_DO_NOT_SHARE;
	}

	@Override
	public void deleteMessages(Transaction txn, GroupId g,
			Collection<MessageId> messageIds) throws DbException {
		for (MessageId id : messageIds) {
			db.deleteMessage(txn, id);
			db.deleteMessageMetadata(txn, id);
		}
	}

	@Nullable
	private byte[] addChunkAndTryAssemble(ContactId contactId,
			String transferId, int chunkIndex, int totalChunks, byte[] chunk)
			throws InvalidMessageException {
		if (totalChunks < 2 || totalChunks > MAX_CHUNKS
				|| chunkIndex < 0 || chunkIndex >= totalChunks
				|| chunk.length == 0
				|| chunk.length > MAX_SINGLE_BRAMBLE_DTN_BYTES) {
			throw new InvalidMessageException("Invalid Pulse DTN chunk");
		}
		long now = clock.currentTimeMillis();
		String key = contactId.getInt() + ":" + transferId;
		synchronized (assemblyLock) {
			evictExpiredOrOverflowAssembliesLocked(now, key);
			ChunkAssembly assembly = pendingAssemblies.get(key);
			if (assembly == null) {
				assembly = new ChunkAssembly(totalChunks, now);
				pendingAssemblies.put(key, assembly);
			} else if (assembly.totalChunks != totalChunks) {
				pendingAssemblies.remove(key);
				throw new InvalidMessageException("Mismatched DTN chunk count");
			}
			if (assembly.chunks[chunkIndex] == null) {
				if (assembly.totalBytes + chunk.length > MAX_TOTAL_DTN_PAYLOAD_BYTES) {
					pendingAssemblies.remove(key);
					reportDiagnostic("Rejected reassembled DTN bundle exceeding max size");
					return null;
				}
				assembly.chunks[chunkIndex] = chunk;
				assembly.receivedCount++;
				assembly.totalBytes += chunk.length;
			}
			if (assembly.receivedCount < assembly.totalChunks) {
				return null;
			}
			pendingAssemblies.remove(key);
			byte[] full = new byte[assembly.totalBytes];
			int offset = 0;
			for (int i = 0; i < assembly.totalChunks; i++) {
				byte[] part = assembly.chunks[i];
				if (part == null) return null;
				System.arraycopy(part, 0, full, offset, part.length);
				offset += part.length;
			}
			return full;
		}
	}

	private void evictExpiredOrOverflowAssembliesLocked(long now,
			String incomingKey) {
		String oldestKey = null;
		long oldestTs = Long.MAX_VALUE;
		Iterator<Map.Entry<String, ChunkAssembly>> it =
				pendingAssemblies.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<String, ChunkAssembly> entry = it.next();
			ChunkAssembly a = entry.getValue();
			if (now - a.createdAtMs > ASSEMBLY_TTL_MS) {
				it.remove();
			} else if (a.createdAtMs < oldestTs) {
				oldestTs = a.createdAtMs;
				oldestKey = entry.getKey();
			}
		}
		if (!pendingAssemblies.containsKey(incomingKey)
				&& pendingAssemblies.size() >= MAX_PENDING_ASSEMBLIES
				&& oldestKey != null) {
			pendingAssemblies.remove(oldestKey);
		}
	}

	@Override
	public void broadcastDtnBundle(@Nullable final byte[] bundlePayload) {
		if (!dbOpened) return;
		if (bundlePayload == null || bundlePayload.length == 0) {
			LOG.warning("Ignoring empty DTN bundle payload");
			reportDiagnostic("Rejected empty DTN bundle payload");
			return;
		}
		if (bundlePayload.length > MAX_TOTAL_DTN_PAYLOAD_BYTES) {
			String msg = "Rejected oversized DTN bundle: "
					+ bundlePayload.length + "B > "
					+ MAX_TOTAL_DTN_PAYLOAD_BYTES + "B";
			LOG.warning(msg);
			reportDiagnostic(msg);
			return;
		}
		final List<BdfList> bodies = slicePayloadIntoBodies(bundlePayload);
		dbExecutor.execute(new Runnable() {
			@Override
			public void run() {
				try {
					Transaction txn = db.startTransaction(false);
					try {
						long now = clock.currentTimeMillis();
						BdfDictionary meta = BdfDictionary.of(
								new BdfEntry(KEY_TS, now));
						for (Contact c : db.getContacts(txn)) {
							Visibility v = clientVersioningManager
									.getClientVisibility(txn, c.getId(),
											CLIENT_ID, MAJOR_VERSION);
							if (v == SHARED) {
								Group g = getContactGroup(c);
								for (BdfList body : bodies) {
									Message m = clientHelper.createMessage(
											g.getId(), now, body);
									clientHelper.addLocalMessage(
											txn, m, meta, true, false);
									db.setCleanupTimerDuration(txn, m.getId(),
											DTN_CLEANUP_DURATION_MS);
									db.startCleanupTimer(txn, m.getId());
								}
							}
						}
						db.commitTransaction(txn);
					} finally {
						db.endTransaction(txn);
					}
				} catch (DbException e) {
					logException(LOG, WARNING, e);
					reportDiagnostic("DTN broadcast DbException");
				} catch (FormatException e) {
					logException(LOG, WARNING, e);
					reportDiagnostic("DTN broadcast FormatException");
				} catch (IllegalArgumentException e) {
					logException(LOG, WARNING, e);
					reportDiagnostic("DTN broadcast IllegalArgumentException");
				} catch (RuntimeException e) {
					logException(LOG, WARNING, e);
					reportDiagnostic("DTN broadcast RuntimeException");
				}
			}
		});
	}

	private static List<BdfList> slicePayloadIntoBodies(byte[] bundlePayload) {
		List<BdfList> bodies = new ArrayList<BdfList>();
		if (bundlePayload.length <= MAX_SINGLE_BRAMBLE_DTN_BYTES) {
			byte[] copy = Arrays.copyOf(bundlePayload, bundlePayload.length);
			bodies.add(BdfList.of(copy));
			return bodies;
		}
		int totalChunks = (bundlePayload.length + MAX_SINGLE_BRAMBLE_DTN_BYTES - 1)
				/ MAX_SINGLE_BRAMBLE_DTN_BYTES;
		String transferId = UUID.randomUUID().toString();
		for (int i = 0; i < totalChunks; i++) {
			int start = i * MAX_SINGLE_BRAMBLE_DTN_BYTES;
			int end = Math.min(bundlePayload.length,
					start + MAX_SINGLE_BRAMBLE_DTN_BYTES);
			byte[] chunk = Arrays.copyOfRange(bundlePayload, start, end);
			bodies.add(BdfList.of(transferId, i, totalChunks, chunk));
		}
		return bodies;
	}
}
