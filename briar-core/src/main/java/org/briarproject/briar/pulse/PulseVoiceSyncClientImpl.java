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
import org.briarproject.bramble.api.event.EventBus;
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
import org.briarproject.briar.api.pulse.PulseVoiceEvent;
import org.briarproject.briar.api.pulse.PulseVoiceSyncClient;
import org.briarproject.nullsafety.NotNullByDefault;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.logging.Logger;

import javax.inject.Inject;
import javax.inject.Singleton;

import static java.util.logging.Level.WARNING;
import static java.util.logging.Logger.getLogger;
import static org.briarproject.bramble.api.sync.Group.Visibility.SHARED;
import static org.briarproject.bramble.api.sync.validation.IncomingMessageHook.DeliveryAction.ACCEPT_DO_NOT_SHARE;
import static org.briarproject.bramble.util.LogUtils.logException;

/**
 * Bramble-synced Walkie-Talkie & Group Floor Control signaling + Opus burst transport.
 * Runs over Bluetooth Bramble, LAN, or Tor seamlessly when direct mesh tunnels aren't active.
 * Classic Briar contacts receive Visibility.INVISIBLE and are never impacted.
 */
@Singleton
@NotNullByDefault
public class PulseVoiceSyncClientImpl implements PulseVoiceSyncClient, OpenDatabaseHook,
		ContactHook, ClientVersioningHook, IncomingMessageHook, MessageValidator {

	private static final Logger LOG = getLogger(PulseVoiceSyncClientImpl.class.getName());

	private static final int TYPE_SIGNAL = 1;
	private static final int TYPE_VOICE_BURST = 2;

	private static final String KEY_TYPE = "type";
	private static final String KEY_TS = "ts";

	private final DatabaseComponent db;
	private final Executor dbExecutor;
	private final ClientHelper clientHelper;
	private final ClientVersioningManager clientVersioningManager;
	private final ContactGroupFactory contactGroupFactory;
	private final MetadataParser metadataParser;
	private final MetadataEncoder metadataEncoder;
	private final BdfReaderFactory bdfReaderFactory;
	private final Clock clock;
	private final EventBus eventBus;

	private final Object lock = new Object();
	private final Set<ContactId> voiceContacts = new HashSet<ContactId>();
	private volatile boolean dbOpened = false;

	@Inject
	PulseVoiceSyncClientImpl(
			DatabaseComponent db,
			@DatabaseExecutor Executor dbExecutor,
			ClientHelper clientHelper,
			ClientVersioningManager clientVersioningManager,
			ContactGroupFactory contactGroupFactory,
			MetadataParser metadataParser,
			MetadataEncoder metadataEncoder,
			BdfReaderFactory bdfReaderFactory,
			Clock clock,
			EventBus eventBus) {
		this.db = db;
		this.dbExecutor = dbExecutor;
		this.clientHelper = clientHelper;
		this.clientVersioningManager = clientVersioningManager;
		this.contactGroupFactory = contactGroupFactory;
		this.metadataParser = metadataParser;
		this.metadataEncoder = metadataEncoder;
		this.bdfReaderFactory = bdfReaderFactory;
		this.clock = clock;
		this.eventBus = eventBus;
	}

	@Override
	public void onDatabaseOpened(Transaction txn) throws DbException {
		dbOpened = true;
		Group localGroup = contactGroupFactory.createLocalGroup(CLIENT_ID, MAJOR_VERSION);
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
						voiceContacts.add(c.getId());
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
				voiceContacts.add(c.getId());
			}
		}
	}

	@Override
	public void removingContact(Transaction txn, Contact c) throws DbException {
		synchronized (lock) {
			voiceContacts.remove(c.getId());
		}
		Group g = getContactGroup(c);
		if (db.containsGroup(txn, g.getId())) {
			db.removeGroup(txn, g);
		}
	}

	@Override
	public void onClientVisibilityChanging(Transaction txn, Contact c, Visibility v)
			throws DbException {
		Group g = getContactGroup(c);
		db.setGroupVisibility(txn, c.getId(), g.getId(), v);
		synchronized (lock) {
			if (v == SHARED) voiceContacts.add(c.getId());
			else voiceContacts.remove(c.getId());
		}
	}

	private Group getContactGroup(Contact c) {
		return contactGroupFactory.createContactGroup(CLIENT_ID, MAJOR_VERSION, c);
	}

	@Override
	public boolean isVoiceSupportedForContact(ContactId contactId) {
		synchronized (lock) {
			return voiceContacts.contains(contactId);
		}
	}

	@Override
	public MessageContext validateMessage(Message m, Group g) throws InvalidMessageException {
		try {
			BdfReader reader = bdfReaderFactory.createReader(new ByteArrayInputStream(m.getBody()));
			BdfList list = reader.readList();
			if (!reader.eof() || list.size() < 2) {
				throw new InvalidMessageException("Invalid Pulse voice message");
			}
			int type = list.getInt(0);
			if (type == TYPE_SIGNAL) {
				if (list.size() < 5) throw new InvalidMessageException("Truncated voice signal");
				if (list.getRaw(1).length != 32) throw new InvalidMessageException("Invalid groupId");
				list.getInt(2); // signalType
				list.getString(3); // targetAuthorHex
				list.getInt(4); // extraInt
			} else if (type == TYPE_VOICE_BURST) {
				if (list.size() < 7) throw new InvalidMessageException("Truncated voice burst");
				if (list.getRaw(1).length != 32) throw new InvalidMessageException("Invalid groupId");
				list.getInt(2); // codecId
				list.getInt(3); // bitrateKbps
				list.getInt(4); // sampleRate
				list.getInt(5); // durationMs
				byte[] payload = list.getRaw(6);
				if (payload.length == 0 || payload.length > MAX_BURST_BYTES) {
					throw new InvalidMessageException("Invalid voice burst payload size");
				}
			} else {
				throw new InvalidMessageException("Unknown voice type: " + type);
			}
			Metadata meta = metadataEncoder.encode(BdfDictionary.of(
					new BdfEntry(KEY_TYPE, type),
					new BdfEntry(KEY_TS, m.getTimestamp())
			));
			return new MessageContext(meta);
		} catch (IOException e) {
			throw new InvalidMessageException(e);
		}
	}

	@Override
	public DeliveryAction incomingMessage(Transaction txn, Message m, Metadata meta)
			throws DbException, InvalidMessageException {
		try {
			BdfDictionary dict = metadataParser.parse(meta);
			int type = dict.getInt(KEY_TYPE);
			BdfList list = clientHelper.toList(m);
			ContactId sender = clientHelper.getContactId(txn, m.getGroupId());
			GroupId sessionGroupId = new GroupId(list.getRaw(1));
			long receivedAt = clock.currentTimeMillis();
			if (type == TYPE_SIGNAL) {
				int signalType = list.getInt(2);
				String targetHex = list.getString(3);
				int extra = list.getInt(4);
				eventBus.broadcast(PulseVoiceEvent.signal(
						sender, sessionGroupId, signalType, targetHex, extra, receivedAt));
			} else if (type == TYPE_VOICE_BURST) {
				int codecId = list.getInt(2);
				int bitrate = list.getInt(3);
				int sampleRate = list.getInt(4);
				int durationMs = list.getInt(5);
				byte[] payload = list.getRaw(6);
				eventBus.broadcast(PulseVoiceEvent.burst(
						sender, sessionGroupId, codecId, bitrate, sampleRate,
						durationMs, payload, receivedAt));
			}
		} catch (FormatException e) {
			throw new InvalidMessageException(e);
		}
		db.deleteMessage(txn, m.getId());
		db.deleteMessageMetadata(txn, m.getId());
		return ACCEPT_DO_NOT_SHARE;
	}

	@Override
	public void sendSignal(
			final Collection<ContactId> recipients,
			final GroupId sessionGroupId,
			final int signalType,
			final String targetAuthorIdHex,
			final int extraInt) {
		if (!dbOpened || recipients.isEmpty()) return;
		final List<ContactId> targets = new ArrayList<ContactId>(recipients);
		final BdfList body = BdfList.of(
				TYPE_SIGNAL,
				sessionGroupId.getBytes(),
				signalType,
				targetAuthorIdHex == null ? "" : targetAuthorIdHex,
				extraInt
		);
		dispatchBdf(targets, TYPE_SIGNAL, body);
	}

	@Override
	public void sendVoiceBurst(
			final Collection<ContactId> recipients,
			final GroupId sessionGroupId,
			final int codecId,
			final int bitrateKbps,
			final int sampleRate,
			final int durationMs,
			final byte[] opusFramedBytes) {
		if (!dbOpened || recipients.isEmpty()
				|| opusFramedBytes.length == 0
				|| opusFramedBytes.length > MAX_BURST_BYTES) {
			return;
		}
		final List<ContactId> targets = new ArrayList<ContactId>(recipients);
		final BdfList body = BdfList.of(
				TYPE_VOICE_BURST,
				sessionGroupId.getBytes(),
				codecId,
				bitrateKbps,
				sampleRate,
				durationMs,
				opusFramedBytes
		);
		dispatchBdf(targets, TYPE_VOICE_BURST, body);
	}

	private void dispatchBdf(final List<ContactId> targets, final int type, final BdfList body) {
		dbExecutor.execute(new Runnable() {
			@Override
			public void run() {
				try {
					Transaction txn = db.startTransaction(false);
					try {
						long now = clock.currentTimeMillis();
						BdfDictionary meta = BdfDictionary.of(
								new BdfEntry(KEY_TYPE, type),
								new BdfEntry(KEY_TS, now)
						);
						for (ContactId cid : targets) {
							Visibility v = clientVersioningManager.getClientVisibility(
									txn, cid, CLIENT_ID, MAJOR_VERSION);
							if (v != SHARED) continue;
							Contact c = db.getContact(txn, cid);
							Group g = getContactGroup(c);
							Message m = clientHelper.createMessage(g.getId(), now, body);
							clientHelper.addLocalMessage(txn, m, meta, true, true);
						}
						db.commitTransaction(txn);
					} finally {
						db.endTransaction(txn);
					}
				} catch (DbException e) {
					logException(LOG, WARNING, e);
				} catch (FormatException e) {
					logException(LOG, WARNING, e);
				} catch (IllegalArgumentException e) {
					logException(LOG, WARNING, e);
				} catch (RuntimeException e) {
					logException(LOG, WARNING, e);
				}
			}
		});
	}
}
