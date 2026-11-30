package org.briarproject.briar.api.pulse;

import org.briarproject.bramble.api.contact.ContactId;
import org.briarproject.bramble.api.sync.GroupId;
import org.briarproject.nullsafety.NotNullByDefault;

import javax.annotation.Nullable;
import javax.annotation.concurrent.Immutable;

@Immutable
@NotNullByDefault
public class PulseMediaItem {

	private final String mediaId;
	private final GroupId targetGroupId;
	@Nullable
	private final ContactId senderContactId;
	private final boolean incoming;
	private final String mimeType;
	private final long durationMs;
	private final int width;
	private final int height;
	private final long totalBytes;
	private final int chunkCount;
	private final int receivedChunks;
	private final String sha256Hex;
	private final byte[] thumbnailJpeg;
	private final String caption;
	private final long timestamp;
	private final boolean complete;
	@Nullable
	private final String localFilePath;

	public PulseMediaItem(
			String mediaId,
			GroupId targetGroupId,
			@Nullable ContactId senderContactId,
			boolean incoming,
			String mimeType,
			long durationMs,
			int width,
			int height,
			long totalBytes,
			int chunkCount,
			int receivedChunks,
			String sha256Hex,
			byte[] thumbnailJpeg,
			String caption,
			long timestamp,
			boolean complete,
			@Nullable String localFilePath) {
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
		this.receivedChunks = receivedChunks;
		this.sha256Hex = sha256Hex;
		this.thumbnailJpeg = thumbnailJpeg;
		this.caption = caption;
		this.timestamp = timestamp;
		this.complete = complete;
		this.localFilePath = localFilePath;
	}

	public String getMediaId() {
		return mediaId;
	}

	public GroupId getTargetGroupId() {
		return targetGroupId;
	}

	@Nullable
	public ContactId getSenderContactId() {
		return senderContactId;
	}

	public boolean isIncoming() {
		return incoming;
	}

	public String getMimeType() {
		return mimeType;
	}

	public long getDurationMs() {
		return durationMs;
	}

	public int getWidth() {
		return width;
	}

	public int getHeight() {
		return height;
	}

	public long getTotalBytes() {
		return totalBytes;
	}

	public int getChunkCount() {
		return chunkCount;
	}

	public int getReceivedChunks() {
		return receivedChunks;
	}

	public int getProgressPercent() {
		if (complete) return 100;
		if (chunkCount <= 0) return 0;
		return Math.min(99, (receivedChunks * 100) / chunkCount);
	}

	public String getSha256Hex() {
		return sha256Hex;
	}

	public byte[] getThumbnailJpeg() {
		return thumbnailJpeg;
	}

	public String getCaption() {
		return caption;
	}

	public long getTimestamp() {
		return timestamp;
	}

	public boolean isComplete() {
		return complete;
	}

	@Nullable
	public String getLocalFilePath() {
		return localFilePath;
	}
}
