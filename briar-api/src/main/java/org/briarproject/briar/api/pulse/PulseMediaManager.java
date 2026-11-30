package org.briarproject.briar.api.pulse;

import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.db.DbException;
import org.briarproject.bramble.api.sync.ClientId;
import org.briarproject.bramble.api.sync.GroupId;
import org.briarproject.nullsafety.NotNullByDefault;

import java.io.File;
import java.io.IOException;
import java.util.Collection;
import java.util.List;

@NotNullByDefault
public interface PulseMediaManager {

	ClientId CLIENT_ID = new ClientId("org.pulse.mesh.media");
	int MAJOR_VERSION = 1;
	int MINOR_VERSION = 0;

	int MAX_CHUNK_BYTES = 24 * 1024; // 24 KiB (strictly < 32 KiB Bramble limit)
	int MAX_VIDEO_BYTES = 4 * 1024 * 1024; // 4 MiB compressed cap

	void setStorageDir(File dir);

	PulseMediaItem sendVideoToContact(
			ContactId contactId,
			GroupId conversationGroupId,
			File mp4File,
			byte[] thumbnailJpeg,
			long durationMs,
			int width,
			int height,
			String caption) throws DbException, IOException;

	PulseMediaItem sendVideoToGroup(
			GroupId privateGroupId,
			Collection<ContactId> pulseMembers,
			File mp4File,
			byte[] thumbnailJpeg,
			long durationMs,
			int width,
			int height,
			String caption) throws DbException, IOException;

	List<PulseMediaItem> getMediaForTarget(GroupId targetGroupId);

	boolean isMediaSupportedForContact(ContactId contactId);
}
