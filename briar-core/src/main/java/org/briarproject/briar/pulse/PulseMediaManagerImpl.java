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
import org.briarproject.bramble.api.data.MetadataParser;
import org.briarproject.bramble.api.db.DatabaseComponent;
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
import org.briarproject.bramble.api.sync.MessageId;
import org.briarproject.bramble.api.sync.validation.IncomingMessageHook;
import org.briarproject.bramble.api.sync.validation.MessageValidator;
import org.briarproject.bramble.api.system.Clock;
import org.briarproject.bramble.api.versioning.ClientVersioningManager;
import org.briarproject.bramble.api.versioning.ClientVersioningManager.ClientVersioningHook;
import org.briarproject.bramble.util.IoUtils;
import org.briarproject.bramble.util.StringUtils;
import org.briarproject.briar.api.pulse.PulseMediaEvent;
import org.briarproject.briar.api.pulse.PulseMediaItem;
import org.briarproject.briar.api.pulse.PulseMediaManager;
import org.briarproject.nullsafety.NotNullByDefault;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;

import static java.util.logging.Level.WARNING;
import static java.util.logging.Logger.getLogger;
import static org.briarproject.bramble.api.sync.Group.Visibility.SHARED;
import static org.briarproject.bramble.api.sync.validation.IncomingMessageHook.DeliveryAction.ACCEPT_DO_NOT_SHARE;
import static org.briarproject.bramble.util.LogUtils.logException;

/**
 * Chunked encrypted video transfer client for Pulse (1:1 chats & private groups).
 * Uses dedicated Bramble ClientId {@link PulseMediaManager#CLIENT_ID} so classic Briar
 * clients remain completely untouched (Visibility.INVISIBLE).
 */
@Singleton
@NotNullByDefault
public class PulseMediaManagerImpl implements PulseMediaManager, OpenDatabaseHook,
		ContactHook, ClientVersioningHook, IncomingMessageHook, MessageValidator,
		CleanupHook {

	private static final Logger LOG = getLogger(PulseMediaManagerImpl.class.getName());

	private static final int TYPE_VIDEO_MANIFEST = 1;
	private static final int TYPE_VIDEO_CHUNK = 2;

	static final long VIDEO_CLEANUP_DURATION_MS = 7L * 24L * 60L * 60L * 1000L;
	private static final int MAX_ORPHAN_SESSIONS = 16;
	private static final int STREAM_BUFFER_BYTES = 16 * 1024;

	private static final String KEY_TYPE = "type";
	private static final String KEY_TS = "ts";
	private static final int INDEX_MAGIC = 0x504D4931; // "PMI1"

	private final DatabaseComponent db;
	private final ClientHelper clientHelper;
	private final ClientVersioningManager clientVersioningManager;
	private final ContactGroupFactory contactGroupFactory;
	private final MetadataParser metadataParser;
	private final MetadataEncoder metadataEncoder;
	private final BdfReaderFactory bdfReaderFactory;
	private final Clock clock;
	private final EventBus eventBus;

	private final Object lock = new Object();
	private final Set<ContactId> mediaContacts = new HashSet<ContactId>();
	private final Map<String, MediaSession> sessions = new HashMap<String, MediaSession>();
	private final LinkedHashMap<String, Set<Integer>> orphanChunks =
			new LinkedHashMap<String, Set<Integer>>(MAX_ORPHAN_SESSIONS, 0.75f, false);
	@Nullable
	private volatile File storageDir;

	private static final class MediaSession {
		final String mediaId;
		final GroupId targetGroupId;
		@Nullable
		final ContactId senderContactId;
		final boolean incoming;
		final String mimeType;
		final long durationMs;
		final int width;
		final int height;
		final long totalBytes;
		final int chunkCount;
		final String sha256Hex;
		final byte[] thumbnailJpeg;
		final String caption;
		final long timestamp;
		final Set<Integer> receivedChunkIndices = new HashSet<Integer>();
		boolean complete;
		@Nullable
		String localFilePath;

		MediaSession(String mediaId, GroupId targetGroupId,
				@Nullable ContactId senderContactId, boolean incoming,
				String mimeType, long durationMs, int width, int height,
				long totalBytes, int chunkCount, String sha256Hex,
				byte[] thumbnailJpeg, String caption, long timestamp,
				boolean complete, @Nullable String localFilePath) {
			this.mediaId = mediaId;
			this.targetGroupId = targetGroupId;
			this.senderContactId = senderContactId;
			this.incoming = incoming;
			this.mimeType = mimeType;
			this.durationMs = durationMs;
			this.width = width;
			this.height = height;
			this.totalBytes = totalBytes;
			this.chunkCount = chunkCount;
			this.sha256Hex = sha256Hex;
			this.thumbnailJpeg = thumbnailJpeg;
			this.caption = caption;
			this.timestamp = timestamp;
			this.complete = complete;
			this.localFilePath = localFilePath;
		}

		PulseMediaItem toItem() {
			return new PulseMediaItem(
					mediaId, targetGroupId, senderContactId, incoming,
					mimeType, durationMs, width, height, totalBytes,
					chunkCount, complete ? chunkCount : receivedChunkIndices.size(),
					sha256Hex, thumbnailJpeg, caption, timestamp,
					complete, localFilePath);
		}
	}

	@Inject
	PulseMediaManagerImpl(
			DatabaseComponent db,
			ClientHelper clientHelper,
			ClientVersioningManager clientVersioningManager,
			ContactGroupFactory contactGroupFactory,
			MetadataParser metadataParser,
			MetadataEncoder metadataEncoder,
			BdfReaderFactory bdfReaderFactory,
			Clock clock,
			EventBus eventBus) {
		this.db = db;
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
	public void setStorageDir(File dir) {
		this.storageDir = dir;
		if (!dir.exists()) {
			//noinspection ResultOfMethodCallIgnored
			dir.mkdirs();
		}
		loadPersistedSessions();
	}

	@Override
	public void onDatabaseOpened(Transaction txn) throws DbException {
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
						mediaContacts.add(c.getId());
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
				mediaContacts.add(c.getId());
			}
		}
	}

	@Override
	public void removingContact(Transaction txn, Contact c) throws DbException {
		synchronized (lock) {
			mediaContacts.remove(c.getId());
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
			if (v == SHARED) {
				mediaContacts.add(c.getId());
			} else {
				mediaContacts.remove(c.getId());
			}
		}
	}

	private Group getContactGroup(Contact c) {
		return contactGroupFactory.createContactGroup(CLIENT_ID, MAJOR_VERSION, c);
	}

	@Override
	public boolean isMediaSupportedForContact(ContactId contactId) {
		synchronized (lock) {
			return mediaContacts.contains(contactId);
		}
	}

	@Override
	public MessageContext validateMessage(Message m, Group g) throws InvalidMessageException {
		try {
			BdfReader reader = bdfReaderFactory.createReader(new ByteArrayInputStream(m.getBody()));
			BdfList list = reader.readList();
			if (!reader.eof() || list.size() < 2) {
				throw new InvalidMessageException("Invalid Pulse media message");
			}
			int type = list.getInt(0);
			if (type == TYPE_VIDEO_MANIFEST) {
				if (list.size() < 10) {
					throw new InvalidMessageException("Truncated video manifest");
				}
				list.getString(1); // mediaId
				byte[] targetBytes = list.getRaw(2);
				if (targetBytes.length != 32) {
					throw new InvalidMessageException("Invalid targetGroupId length");
				}
				list.getString(3); // mimeType
				list.getLong(4); // durationMs
				list.getInt(5); // width
				list.getInt(6); // height
				long totalBytes = list.getLong(7);
				int chunkCount = list.getInt(8);
				if (totalBytes <= 0 || totalBytes > MAX_VIDEO_BYTES || chunkCount <= 0) {
					throw new InvalidMessageException("Invalid video size or chunkCount");
				}
				list.getString(9); // sha256Hex
				if (list.size() > 10) list.getRaw(10); // thumb
				if (list.size() > 11) list.getString(11); // caption
			} else if (type == TYPE_VIDEO_CHUNK) {
				if (list.size() < 4) {
					throw new InvalidMessageException("Truncated video chunk");
				}
				list.getString(1); // mediaId
				int idx = list.getInt(2);
				byte[] chunkData = list.getRaw(3);
				if (idx < 0 || chunkData.length == 0 || chunkData.length > MAX_CHUNK_BYTES) {
					throw new InvalidMessageException("Invalid video chunk index/size");
				}
			} else {
				throw new InvalidMessageException("Unknown Pulse media type: " + type);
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
			if (type == TYPE_VIDEO_MANIFEST) {
				handleIncomingManifest(sender, list, m.getTimestamp());
			} else if (type == TYPE_VIDEO_CHUNK) {
				handleIncomingChunk(list);
			}
		} catch (FormatException e) {
			throw new InvalidMessageException(e);
		}
		db.deleteMessage(txn, m.getId());
		db.deleteMessageMetadata(txn, m.getId());
		return ACCEPT_DO_NOT_SHARE;
	}

	@Override
	public void deleteMessages(Transaction txn, GroupId g, Collection<MessageId> messageIds)
			throws DbException {
		for (MessageId id : messageIds) {
			db.deleteMessage(txn, id);
			db.deleteMessageMetadata(txn, id);
		}
	}

	private void handleIncomingManifest(ContactId sender, BdfList list, long timestamp)
			throws FormatException {
		String mediaId = list.getString(1);
		GroupId targetGroupId = new GroupId(list.getRaw(2));
		String mimeType = list.getString(3);
		long durationMs = list.getLong(4);
		int width = list.getInt(5);
		int height = list.getInt(6);
		long totalBytes = list.getLong(7);
		int chunkCount = list.getInt(8);
		String sha256Hex = list.getString(9);
		byte[] thumb = list.size() > 10 ? list.getRaw(10) : new byte[0];
		String caption = list.size() > 11 ? list.getString(11) : "";

		PulseMediaItem updated;
		synchronized (lock) {
			MediaSession existing = sessions.get(mediaId);
			if (existing == null) {
				existing = new MediaSession(mediaId, targetGroupId, sender, true,
						mimeType, durationMs, width, height, totalBytes, chunkCount,
						sha256Hex, thumb, caption, timestamp, false, null);
				Set<Integer> adopted = orphanChunks.remove(mediaId);
				if (adopted != null) {
					for (Integer idx : adopted) {
						if (idx != null && idx >= 0 && idx < chunkCount) {
							existing.receivedChunkIndices.add(idx);
						}
					}
				}
				sessions.put(mediaId, existing);
			}
			tryAssembleLocked(existing);
			saveSessionIndexLocked(existing);
			updated = existing.toItem();
		}
		eventBus.broadcast(new PulseMediaEvent(updated));
	}

	private void handleIncomingChunk(BdfList list) throws FormatException {
		String mediaId = list.getString(1);
		int chunkIdx = list.getInt(2);
		byte[] data = list.getRaw(3);

		PulseMediaItem updated = null;
		synchronized (lock) {
			MediaSession session = sessions.get(mediaId);
			if (session == null) {
				if (!orphanChunks.containsKey(mediaId)) {
					while (orphanChunks.size() >= MAX_ORPHAN_SESSIONS) {
						Iterator<Map.Entry<String, Set<Integer>>> it =
								orphanChunks.entrySet().iterator();
						if (!it.hasNext()) break;
						Map.Entry<String, Set<Integer>> eldest = it.next();
						it.remove();
						deleteOrphanChunkFiles(eldest.getKey(), eldest.getValue());
					}
					orphanChunks.put(mediaId, new HashSet<Integer>());
				}
				Set<Integer> orphanIndices = orphanChunks.get(mediaId);
				if (orphanIndices != null && !orphanIndices.contains(chunkIdx)) {
					writeChunkFile(mediaId, chunkIdx, data);
					orphanIndices.add(chunkIdx);
				}
				return;
			}
			if (!session.complete
					&& chunkIdx >= 0 && chunkIdx < session.chunkCount
					&& !session.receivedChunkIndices.contains(chunkIdx)) {
				writeChunkFile(mediaId, chunkIdx, data);
				session.receivedChunkIndices.add(chunkIdx);
				tryAssembleLocked(session);
				saveSessionIndexLocked(session);
			}
			updated = session.toItem();
		}
		if (updated != null) {
			eventBus.broadcast(new PulseMediaEvent(updated));
		}
	}

	@Override
	public PulseMediaItem sendVideoToContact(
			ContactId contactId,
			GroupId conversationGroupId,
			File mp4File,
			byte[] thumbnailJpeg,
			long durationMs,
			int width,
			int height,
			String caption) throws DbException, IOException {
		return sendVideoInternal(conversationGroupId, Collections.singletonList(contactId),
				mp4File, thumbnailJpeg, durationMs, width, height, caption);
	}

	@Override
	public PulseMediaItem sendVideoToGroup(
			GroupId privateGroupId,
			Collection<ContactId> pulseMembers,
			File mp4File,
			byte[] thumbnailJpeg,
			long durationMs,
			int width,
			int height,
			String caption) throws DbException, IOException {
		return sendVideoInternal(privateGroupId, pulseMembers,
				mp4File, thumbnailJpeg, durationMs, width, height, caption);
	}

	private PulseMediaItem sendVideoInternal(
			GroupId targetGroupId,
			Collection<ContactId> recipients,
			File mp4File,
			byte[] thumbnailJpeg,
			long durationMs,
			int width,
			int height,
			String caption) throws DbException, IOException {
		if (mp4File == null || !mp4File.isFile()) {
			throw new IOException("Video file does not exist");
		}
		long fileLen = mp4File.length();
		if (fileLen <= 0 || fileLen > MAX_VIDEO_BYTES) {
			throw new IOException("Video size out of bounds: " + fileLen);
		}
		String sha256Hex = sha256FileHex(mp4File);
		long now = clock.currentTimeMillis();
		String mediaId = sha256Hex.substring(0, 16) + "-" + Long.toHexString(now);
		int chunkCount = (int) ((fileLen + MAX_CHUNK_BYTES - 1) / MAX_CHUNK_BYTES);

		File storedFile = copyFileToStorageStreaming(mediaId, mp4File);
		File chunkSource = storedFile != null ? storedFile : mp4File;
		String localPath = chunkSource.getAbsolutePath();

		byte[] safeThumb = thumbnailJpeg.length > 16 * 1024 ? new byte[0] : thumbnailJpeg;
		BdfList manifestBody = BdfList.of(
				TYPE_VIDEO_MANIFEST,
				mediaId,
				targetGroupId.getBytes(),
				"video/mp4",
				durationMs,
				width,
				height,
				fileLen,
				chunkCount,
				sha256Hex,
				safeThumb,
				caption == null ? "" : caption
		);

		Transaction txn = db.startTransaction(false);
		try {
			byte[] chunkBuf = new byte[MAX_CHUNK_BYTES];
			for (ContactId cid : recipients) {
				Contact c = db.getContact(txn, cid);
				Visibility v = clientVersioningManager.getClientVisibility(
						txn, cid, CLIENT_ID, MAJOR_VERSION);
				if (v != SHARED) continue;
				Group g = getContactGroup(c);
				long ts = now;
				BdfDictionary meta = BdfDictionary.of(
						new BdfEntry(KEY_TYPE, TYPE_VIDEO_MANIFEST),
						new BdfEntry(KEY_TS, ts)
				);
				Message manifestMsg = clientHelper.createMessage(g.getId(), ts, manifestBody);
				clientHelper.addLocalMessage(txn, manifestMsg, meta, true, false);
				db.setCleanupTimerDuration(txn, manifestMsg.getId(), VIDEO_CLEANUP_DURATION_MS);
				db.startCleanupTimer(txn, manifestMsg.getId());

				FileInputStream fis = null;
				try {
					fis = new FileInputStream(chunkSource);
					for (int i = 0; i < chunkCount; i++) {
						int len = readUpTo(fis, chunkBuf, MAX_CHUNK_BYTES);
						if (len <= 0) {
							throw new IOException("Unexpected EOF streaming video chunk " + i);
						}
						byte[] slice = len == chunkBuf.length
								? Arrays.copyOf(chunkBuf, len)
								: Arrays.copyOfRange(chunkBuf, 0, len);
						BdfList chunkBody = BdfList.of(TYPE_VIDEO_CHUNK, mediaId, i, slice);
						long cts = now + i + 1;
						BdfDictionary cMeta = BdfDictionary.of(
								new BdfEntry(KEY_TYPE, TYPE_VIDEO_CHUNK),
								new BdfEntry(KEY_TS, cts)
						);
						Message chunkMsg = clientHelper.createMessage(g.getId(), cts, chunkBody);
						clientHelper.addLocalMessage(txn, chunkMsg, cMeta, true, false);
						db.setCleanupTimerDuration(txn, chunkMsg.getId(),
								VIDEO_CLEANUP_DURATION_MS);
						db.startCleanupTimer(txn, chunkMsg.getId());
					}
				} finally {
					IoUtils.tryToClose(fis, LOG, WARNING);
				}
			}
			db.commitTransaction(txn);
		} catch (FormatException e) {
			throw new DbException(e);
		} finally {
			db.endTransaction(txn);
		}

		PulseMediaItem item;
		synchronized (lock) {
			MediaSession session = new MediaSession(mediaId, targetGroupId, null, false,
					"video/mp4", durationMs, width, height, fileLen, chunkCount,
					sha256Hex, safeThumb, caption == null ? "" : caption, now, true, localPath);
			sessions.put(mediaId, session);
			saveSessionIndexLocked(session);
			item = session.toItem();
		}
		eventBus.broadcast(new PulseMediaEvent(item));
		return item;
	}

	@Override
	public List<PulseMediaItem> getMediaForTarget(GroupId targetGroupId) {
		List<PulseMediaItem> result = new ArrayList<PulseMediaItem>();
		synchronized (lock) {
			for (MediaSession s : sessions.values()) {
				if (s.targetGroupId.equals(targetGroupId)) {
					result.add(s.toItem());
				}
			}
		}
		Collections.sort(result, new Comparator<PulseMediaItem>() {
			@Override
			public int compare(PulseMediaItem a, PulseMediaItem b) {
				long ta = a.getTimestamp();
				long tb = b.getTimestamp();
				return ta < tb ? -1 : (ta == tb ? 0 : 1);
			}
		});
		return result;
	}

	private void tryAssembleLocked(MediaSession session) {
		if (session.complete) return;
		if (session.receivedChunkIndices.size() < session.chunkCount) return;
		File dir = storageDir;
		if (dir == null) return;
		String safeBase = sanitizeFileName(session.mediaId);
		File outFile = new File(dir, safeBase + ".mp4");
		File tmpFile = new File(dir, safeBase + ".mp4.tmp");

		DigestOutputStream dos = null;
		MessageDigest md;
		try {
			md = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new AssertionError(e);
		}

		long writtenBytes = 0L;
		byte[] buf = new byte[STREAM_BUFFER_BYTES];
		try {
			dos = new DigestOutputStream(new FileOutputStream(tmpFile, false), md);
			for (int i = 0; i < session.chunkCount; i++) {
				File partFile = new File(dir, safeBase + ".part" + i);
				if (!partFile.isFile()) {
					return;
				}
				FileInputStream fis = null;
				try {
					fis = new FileInputStream(partFile);
					int n;
					while ((n = fis.read(buf)) != -1) {
						dos.write(buf, 0, n);
						writtenBytes += n;
					}
				} finally {
					IoUtils.tryToClose(fis, LOG, WARNING);
				}
			}
			dos.flush();
			IoUtils.tryToClose(dos, LOG, WARNING);
			dos = null;

			if (writtenBytes != session.totalBytes) {
				LOG.warning("Assembled video length mismatch for " + session.mediaId);
				//noinspection ResultOfMethodCallIgnored
				tmpFile.delete();
				return;
			}
			String digest = StringUtils.toHexString(md.digest());
			if (!digest.equalsIgnoreCase(session.sha256Hex)) {
				LOG.warning("Assembled video SHA-256 mismatch for " + session.mediaId);
				//noinspection ResultOfMethodCallIgnored
				tmpFile.delete();
				return;
			}
			if (outFile.exists()) {
				//noinspection ResultOfMethodCallIgnored
				outFile.delete();
			}
			if (!tmpFile.renameTo(outFile)) {
				LOG.warning("Failed to finalize assembled video " + session.mediaId);
				//noinspection ResultOfMethodCallIgnored
				tmpFile.delete();
				return;
			}
			session.complete = true;
			session.localFilePath = outFile.getAbsolutePath();
			deleteChunkFiles(session.mediaId, session.chunkCount);
		} catch (IOException e) {
			logException(LOG, WARNING, e);
			//noinspection ResultOfMethodCallIgnored
			tmpFile.delete();
		} finally {
			IoUtils.tryToClose(dos, LOG, WARNING);
			if (!session.complete && tmpFile.exists()) {
				//noinspection ResultOfMethodCallIgnored
				tmpFile.delete();
			}
		}
	}

	@Nullable
	private File copyFileToStorageStreaming(String mediaId, File sourceFile) {
		File dir = storageDir;
		if (dir == null) return null;
		File out = new File(dir, sanitizeFileName(mediaId) + ".mp4");
		FileInputStream fis = null;
		FileOutputStream fos = null;
		try {
			fis = new FileInputStream(sourceFile);
			fos = new FileOutputStream(out);
			byte[] buf = new byte[STREAM_BUFFER_BYTES];
			int n;
			while ((n = fis.read(buf)) != -1) {
				fos.write(buf, 0, n);
			}
			fos.flush();
			return out;
		} catch (IOException e) {
			//noinspection ResultOfMethodCallIgnored
			out.delete();
			return null;
		} finally {
			IoUtils.tryToClose(fis, LOG, WARNING);
			IoUtils.tryToClose(fos, LOG, WARNING);
		}
	}

	private void writeChunkFile(String mediaId, int idx, byte[] data) {
		File dir = storageDir;
		if (dir == null) return;
		File f = new File(dir, sanitizeFileName(mediaId) + ".part" + idx);
		FileOutputStream fos = null;
		try {
			fos = new FileOutputStream(f);
			fos.write(data);
		} catch (IOException ignored) {
		} finally {
			IoUtils.tryToClose(fos, LOG, WARNING);
		}
	}

	private void deleteOrphanChunkFiles(String mediaId, Set<Integer> indices) {
		File dir = storageDir;
		if (dir == null) return;
		String safeBase = sanitizeFileName(mediaId);
		for (Integer idx : indices) {
			if (idx == null) continue;
			File f = new File(dir, safeBase + ".part" + idx);
			if (f.exists()) {
				//noinspection ResultOfMethodCallIgnored
				f.delete();
			}
		}
	}

	private void deleteChunkFiles(String mediaId, int count) {
		File dir = storageDir;
		if (dir == null) return;
		for (int i = 0; i < count; i++) {
			File f = new File(dir, sanitizeFileName(mediaId) + ".part" + i);
			if (f.exists()) {
				//noinspection ResultOfMethodCallIgnored
				f.delete();
			}
		}
	}

	private void saveSessionIndexLocked(MediaSession s) {
		File dir = storageDir;
		if (dir == null) return;
		File idxFile = new File(dir, sanitizeFileName(s.mediaId) + ".idx");
		DataOutputStream dos = null;
		try {
			dos = new DataOutputStream(new FileOutputStream(idxFile));
			dos.writeInt(INDEX_MAGIC);
			dos.writeUTF(s.mediaId);
			dos.write(s.targetGroupId.getBytes());
			dos.writeBoolean(s.incoming);
			dos.writeUTF(s.mimeType);
			dos.writeLong(s.durationMs);
			dos.writeInt(s.width);
			dos.writeInt(s.height);
			dos.writeLong(s.totalBytes);
			dos.writeInt(s.chunkCount);
			dos.writeUTF(s.sha256Hex);
			dos.writeInt(s.thumbnailJpeg.length);
			if (s.thumbnailJpeg.length > 0) dos.write(s.thumbnailJpeg);
			dos.writeUTF(s.caption);
			dos.writeLong(s.timestamp);
			dos.writeBoolean(s.complete);
			dos.writeUTF(s.localFilePath == null ? "" : s.localFilePath);
			dos.flush();
		} catch (IOException ignored) {
		} finally {
			IoUtils.tryToClose(dos, LOG, WARNING);
		}
	}

	private void loadPersistedSessions() {
		File dir = storageDir;
		if (dir == null || !dir.exists()) return;
		File[] files = dir.listFiles();
		if (files == null) return;
		synchronized (lock) {
			for (File f : files) {
				if (!f.isFile() || !f.getName().endsWith(".idx")) continue;
				DataInputStream dis = null;
				try {
					dis = new DataInputStream(new FileInputStream(f));
					if (dis.readInt() != INDEX_MAGIC) continue;
					String mediaId = dis.readUTF();
					byte[] gidBytes = new byte[32];
					dis.readFully(gidBytes);
					GroupId gid = new GroupId(gidBytes);
					boolean incoming = dis.readBoolean();
					String mime = dis.readUTF();
					long dur = dis.readLong();
					int w = dis.readInt();
					int h = dis.readInt();
					long tot = dis.readLong();
					int cnt = dis.readInt();
					String sha = dis.readUTF();
					int tlen = dis.readInt();
					byte[] thumb = new byte[Math.max(0, Math.min(tlen, 32768))];
					if (thumb.length > 0) dis.readFully(thumb);
					String cap = dis.readUTF();
					long ts = dis.readLong();
					boolean comp = dis.readBoolean();
					String path = dis.readUTF();
					if (path.isEmpty() || !new File(path).exists()) {
						path = null;
						comp = false;
					}
					if (!sessions.containsKey(mediaId)) {
						sessions.put(mediaId, new MediaSession(mediaId, gid, null, incoming,
								mime, dur, w, h, tot, cnt, sha, thumb, cap, ts, comp, path));
					}
				} catch (IOException ignored) {
				} finally {
					IoUtils.tryToClose(dis, LOG, WARNING);
				}
			}
		}
	}

	private static int readUpTo(FileInputStream fis, byte[] buf, int maxLen) throws IOException {
		int total = 0;
		while (total < maxLen) {
			int n = fis.read(buf, total, maxLen - total);
			if (n == -1) break;
			total += n;
		}
		return total;
	}

	private static String sha256FileHex(File file) throws IOException {
		FileInputStream fis = null;
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			fis = new FileInputStream(file);
			byte[] buf = new byte[STREAM_BUFFER_BYTES];
			int n;
			while ((n = fis.read(buf)) != -1) {
				md.update(buf, 0, n);
			}
			return StringUtils.toHexString(md.digest());
		} catch (NoSuchAlgorithmException e) {
			throw new AssertionError(e);
		} finally {
			IoUtils.tryToClose(fis, LOG, WARNING);
		}
	}

	public static String sha256Hex(byte[] data) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] digest = md.digest(data);
			return StringUtils.toHexString(digest);
		} catch (NoSuchAlgorithmException e) {
			throw new AssertionError(e);
		}
	}

	private static String sanitizeFileName(String s) {
		return s.replaceAll("[^a-zA-Z0-9_-]", "_");
	}
}
