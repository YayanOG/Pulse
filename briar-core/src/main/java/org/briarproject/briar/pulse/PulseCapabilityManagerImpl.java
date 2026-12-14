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
import org.briarproject.bramble.api.data.MetadataParser;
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
import org.briarproject.bramble.api.sync.validation.IncomingMessageHook;
import org.briarproject.bramble.api.sync.validation.MessageValidator;
import org.briarproject.bramble.api.system.Clock;
import org.briarproject.bramble.api.versioning.ClientVersioningManager;
import org.briarproject.bramble.api.versioning.ClientVersioningManager.ClientVersioningHook;
import org.briarproject.briar.api.pulse.PulseCapabilityManager;
import org.briarproject.briar.api.pulse.PulsePeerCapabilities;
import org.briarproject.nullsafety.NotNullByDefault;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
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
class PulseCapabilityManagerImpl implements PulseCapabilityManager,
		OpenDatabaseHook, ContactHook, ClientVersioningHook,
		IncomingMessageHook, MessageValidator {

	private static final Logger LOG =
			getLogger(PulseCapabilityManagerImpl.class.getName());

	private static final String KEY_FLAGS = "flags";
	private static final String KEY_BT_UUID = "btUuid";
	private static final String KEY_MAX_KBPS = "maxKbps";
	private static final String KEY_CACHE_MB = "cacheMb";
	private static final String KEY_TIMESTAMP = "ts";

	private final DatabaseComponent db;
	private final Executor dbExecutor;
	private final ClientHelper clientHelper;
	private final ClientVersioningManager clientVersioningManager;
	private final ContactGroupFactory contactGroupFactory;
	private final MetadataParser metadataParser;
	private final MetadataEncoder metadataEncoder;
	private final BdfReaderFactory bdfReaderFactory;
	private final Clock clock;

	private final Object lock = new Object();
	private final Map<ContactId, PulsePeerCapabilities> remoteCapabilities =
			new HashMap<ContactId, PulsePeerCapabilities>();
	private final Set<ContactId> pulseContacts = new HashSet<ContactId>();
	private volatile PulsePeerCapabilities localCapabilities;
	private volatile boolean dbOpened = false;

	@Inject
	PulseCapabilityManagerImpl(
			DatabaseComponent db,
			@DatabaseExecutor Executor dbExecutor,
			ClientHelper clientHelper,
			ClientVersioningManager clientVersioningManager,
			ContactGroupFactory contactGroupFactory,
			MetadataParser metadataParser,
			MetadataEncoder metadataEncoder,
			BdfReaderFactory bdfReaderFactory,
			Clock clock) {
		this.db = db;
		this.dbExecutor = dbExecutor;
		this.clientHelper = clientHelper;
		this.clientVersioningManager = clientVersioningManager;
		this.contactGroupFactory = contactGroupFactory;
		this.metadataParser = metadataParser;
		this.metadataEncoder = metadataEncoder;
		this.bdfReaderFactory = bdfReaderFactory;
		this.clock = clock;
		this.localCapabilities = new PulsePeerCapabilities(
				PulsePeerCapabilities.FLAG_PULSE_NODE |
						PulsePeerCapabilities.FLAG_DTN_MULE,
				"d8a4ea10-7c21-4f9b-9b1e-50554c534501", 0, 0, 0L);
	}

	@Override
	public void onDatabaseOpened(Transaction txn) throws DbException {
		dbOpened = true;
		Group localGroup = contactGroupFactory.createLocalGroup(
				CLIENT_ID, MAJOR_VERSION);
		if (!db.containsGroup(txn, localGroup.getId())) {
			db.addGroup(txn, localGroup);
			for (Contact c : db.getContacts(txn)) {
				addingContact(txn, c);
			}
		} else {
			for (Contact c : db.getContacts(txn)) {
				Visibility v = clientVersioningManager.getClientVisibility(
						txn, c.getId(), CLIENT_ID, MAJOR_VERSION);
				if (v == SHARED) {
					synchronized (lock) {
						pulseContacts.add(c.getId());
					}
				}
			}
		}
	}

	@Override
	public void addingContact(Transaction txn, Contact c) throws DbException {
		Group g = getContactGroup(c);
		if (!db.containsGroup(txn, g.getId())) {
			db.addGroup(txn, g);
		}
		Visibility v = clientVersioningManager.getClientVisibility(
				txn, c.getId(), CLIENT_ID, MAJOR_VERSION);
		db.setGroupVisibility(txn, c.getId(), g.getId(), v);
		clientHelper.setContactId(txn, g.getId(), c.getId());
		if (v == SHARED) {
			synchronized (lock) {
				pulseContacts.add(c.getId());
			}
			sendLocalCapabilities(txn, c);
		}
	}

	@Override
	public void removingContact(Transaction txn, Contact c) throws DbException {
		synchronized (lock) {
			pulseContacts.remove(c.getId());
			remoteCapabilities.remove(c.getId());
		}
		Group g = getContactGroup(c);
		if (db.containsGroup(txn, g.getId())) {
			db.removeGroup(txn, g);
		}
	}

	@Override
	public void onClientVisibilityChanging(Transaction txn, Contact c,
			Visibility v) throws DbException {
		Group g = getContactGroup(c);
		db.setGroupVisibility(txn, c.getId(), g.getId(), v);
		if (v == SHARED) {
			synchronized (lock) {
				pulseContacts.add(c.getId());
			}
			sendLocalCapabilities(txn, c);
		} else {
			synchronized (lock) {
				pulseContacts.remove(c.getId());
			}
		}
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
			if (!reader.eof() || list.size() < 4) {
				throw new InvalidMessageException("Invalid Pulse capability msg");
			}
			int flags = list.getInt(0);
			String btUuid = list.getString(1);
			int maxKbps = list.getInt(2);
			int cacheMb = list.getInt(3);
			BdfDictionary dict = BdfDictionary.of(
					new BdfEntry(KEY_FLAGS, flags),
					new BdfEntry(KEY_BT_UUID, btUuid),
					new BdfEntry(KEY_MAX_KBPS, maxKbps),
					new BdfEntry(KEY_CACHE_MB, cacheMb),
					new BdfEntry(KEY_TIMESTAMP, m.getTimestamp())
			);
			Metadata meta = metadataEncoder.encode(dict);
			return new MessageContext(meta);
		} catch (IOException e) {
			throw new InvalidMessageException(e);
		}
	}

	@Override
	public DeliveryAction incomingMessage(Transaction txn, Message m,
			Metadata meta) throws DbException, InvalidMessageException {
		try {
			BdfDictionary dict = metadataParser.parse(meta);
			ContactId contactId = clientHelper.getContactId(txn, m.getGroupId());
			PulsePeerCapabilities caps = new PulsePeerCapabilities(
					dict.getInt(KEY_FLAGS),
					dict.getString(KEY_BT_UUID),
					dict.getInt(KEY_MAX_KBPS),
					dict.getInt(KEY_CACHE_MB),
					dict.getLong(KEY_TIMESTAMP)
			);
			synchronized (lock) {
				pulseContacts.add(contactId);
				remoteCapabilities.put(contactId, caps);
			}
		} catch (FormatException e) {
			throw new InvalidMessageException(e);
		}
		db.deleteMessage(txn, m.getId());
		db.deleteMessageMetadata(txn, m.getId());
		return ACCEPT_DO_NOT_SHARE;
	}

	@Override
	public void updateLocalCapabilities(PulsePeerCapabilities capabilities) {
		PulsePeerCapabilities prev = this.localCapabilities;
		if (prev != null &&
				prev.getNodeFlags() == capabilities.getNodeFlags() &&
				prev.getMaxSharedKbps() == capabilities.getMaxSharedKbps() &&
				prev.getCacheSizeMb() == capabilities.getCacheSizeMb() &&
				prev.getBtWanUuid().equals(capabilities.getBtWanUuid())) {
			return;
		}
		this.localCapabilities = capabilities;
		if (!dbOpened) return;
		dbExecutor.execute(new Runnable() {
			@Override
			public void run() {
				try {
					Transaction txn = db.startTransaction(false);
					try {
						for (Contact c : db.getContacts(txn)) {
							Visibility v = clientVersioningManager
									.getClientVisibility(txn, c.getId(),
											CLIENT_ID, MAJOR_VERSION);
							if (v == SHARED) {
								sendLocalCapabilities(txn, c);
							}
						}
						db.commitTransaction(txn);
					} finally {
						db.endTransaction(txn);
					}
				} catch (DbException e) {
					logException(LOG, WARNING, e);
				} catch (IllegalArgumentException e) {
					logException(LOG, WARNING, e);
				} catch (RuntimeException e) {
					logException(LOG, WARNING, e);
				}
			}
		});
	}

	private void sendLocalCapabilities(Transaction txn, Contact c)
			throws DbException {
		PulsePeerCapabilities caps = localCapabilities;
		Group g = getContactGroup(c);
		try {
			BdfList body = BdfList.of(
					caps.getNodeFlags(),
					caps.getBtWanUuid(),
					caps.getMaxSharedKbps(),
					caps.getCacheSizeMb()
			);
			long now = clock.currentTimeMillis();
			Message m = clientHelper.createMessage(g.getId(), now, body);
			BdfDictionary meta = BdfDictionary.of(
					new BdfEntry(KEY_FLAGS, caps.getNodeFlags()),
					new BdfEntry(KEY_BT_UUID, caps.getBtWanUuid()),
					new BdfEntry(KEY_MAX_KBPS, caps.getMaxSharedKbps()),
					new BdfEntry(KEY_CACHE_MB, caps.getCacheSizeMb()),
					new BdfEntry(KEY_TIMESTAMP, now)
			);
			clientHelper.addLocalMessage(txn, m, meta, true, true);
		} catch (FormatException e) {
			throw new DbException(e);
		} catch (IllegalArgumentException e) {
			logException(LOG, WARNING, e);
		}
	}

	@Override
	public PulsePeerCapabilities getLocalCapabilities() {
		return localCapabilities;
	}

	@Nullable
	@Override
	public PulsePeerCapabilities getContactCapabilities(ContactId contactId) {
		synchronized (lock) {
			return remoteCapabilities.get(contactId);
		}
	}

	@Override
	public Map<ContactId, PulsePeerCapabilities> getAllContactCapabilities() {
		synchronized (lock) {
			return Collections.unmodifiableMap(
					new HashMap<ContactId, PulsePeerCapabilities>(
							remoteCapabilities));
		}
	}

	@Override
	public boolean isPulseContact(ContactId contactId) {
		synchronized (lock) {
			return pulseContacts.contains(contactId);
		}
	}
}
