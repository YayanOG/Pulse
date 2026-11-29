package org.briarproject.briar.pulse;

import org.briarproject.bramble.api.FormatException;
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
import org.briarproject.bramble.api.sync.InvalidMessageException;
import org.briarproject.bramble.api.sync.Message;
import org.briarproject.bramble.api.sync.MessageContext;
import org.briarproject.bramble.api.sync.validation.IncomingMessageHook;
import org.briarproject.bramble.api.sync.validation.MessageValidator;
import org.briarproject.bramble.api.system.Clock;
import org.briarproject.bramble.api.versioning.ClientVersioningManager;
import org.briarproject.bramble.api.versioning.ClientVersioningManager.ClientVersioningHook;
import org.briarproject.briar.api.pulse.PulseDtnSyncClient;
import org.briarproject.nullsafety.NotNullByDefault;

import java.io.ByteArrayInputStream;
import java.io.IOException;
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
		MessageValidator {

	private static final Logger LOG =
			getLogger(PulseDtnSyncClientImpl.class.getName());
	private static final String KEY_TS = "ts";

	private final DatabaseComponent db;
	private final Executor dbExecutor;
	private final ClientHelper clientHelper;
	private final ClientVersioningManager clientVersioningManager;
	private final ContactGroupFactory contactGroupFactory;
	private final MetadataEncoder metadataEncoder;
	private final BdfReaderFactory bdfReaderFactory;
	private final Clock clock;

	@Nullable
	private volatile DtnBundleListener listener;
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
			if (!reader.eof() || list.size() < 1) {
				throw new InvalidMessageException("Invalid Pulse DTN msg");
			}
			list.getRaw(0);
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
				byte[] payload = list.getRaw(0);
				ContactId contactId =
						clientHelper.getContactId(txn, m.getGroupId());
				l.onDtnBundleReceived(contactId, payload);
			} catch (FormatException e) {
				throw new InvalidMessageException(e);
			}
		}
		return ACCEPT_DO_NOT_SHARE;
	}

	@Override
	public void broadcastDtnBundle(final byte[] bundlePayload) {
		if (!dbOpened) return;
		dbExecutor.execute(new Runnable() {
			@Override
			public void run() {
				try {
					Transaction txn = db.startTransaction(false);
					try {
						long now = clock.currentTimeMillis();
						BdfList body = BdfList.of(bundlePayload);
						BdfDictionary meta = BdfDictionary.of(
								new BdfEntry(KEY_TS, now));
						for (Contact c : db.getContacts(txn)) {
							Visibility v = clientVersioningManager
									.getClientVisibility(txn, c.getId(),
											CLIENT_ID, MAJOR_VERSION);
							if (v == SHARED) {
								Group g = getContactGroup(c);
								Message m = clientHelper.createMessage(
										g.getId(), now, body);
								clientHelper.addLocalMessage(
										txn, m, meta, true, true);
							}
						}
						db.commitTransaction(txn);
					} finally {
						db.endTransaction(txn);
					}
				} catch (DbException e) {
					logException(LOG, WARNING, e);
				} catch (FormatException e) {
					logException(LOG, WARNING, e);
				}
			}
		});
	}
}
