package org.pulse.mesh.net;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import io.airlift.compress.zstd.ZstdInputStream;

/**
 * Binary multiplexing framing protocol for Pulse mesh links (Bluetooth Classic EDR / BLE L2CAP / Wi-Fi Direct).
 * Header format (18 bytes):
 *   [4B magic "PULS"][1B version=1][1B type][4B streamId][4B payloadLen][4B crc32]
 */
public final class PulseTunnelProtocol {

	public static final int MAGIC = 0x50554C53; // "PULS"
	public static final byte VERSION = 1;
	public static final int HEADER_BYTES = 18;
	public static final int MAX_PAYLOAD_BYTES = 1024 * 1024; // 1 MB max frame

	public static final byte FRAME_HELLO = 1;
	public static final byte FRAME_HELLO_ACK = 2;
	public static final byte FRAME_TUNNEL_CONNECT = 3;
	public static final byte FRAME_TUNNEL_CONNECTED = 4;
	public static final byte FRAME_TUNNEL_DATA = 5;
	public static final byte FRAME_TUNNEL_CLOSE = 6;
	public static final byte FRAME_CACHE_LOOKUP = 7;
	public static final byte FRAME_CACHE_DATA = 8;
	public static final byte FRAME_DTN_BUNDLE = 9;
	public static final byte FRAME_DTN_ACK = 10;
	public static final byte FRAME_PING = 11;
	public static final byte FRAME_PONG = 12;
	public static final byte FRAME_WIFI_UPGRADE = 13;
	public static final byte FRAME_TUNNEL_DATA_COMPRESSED = 14;
	public static final byte FRAME_WINDOW_UPDATE = 15;
	public static final byte FRAME_VOICE_SIGNAL = 18;
	public static final byte FRAME_VOICE_OPUS = 19;
	public static final byte FRAME_MEDIA_CHUNK = 20;

	public static final byte CODEC_DEFLATE = 1;
	public static final byte CODEC_ZSTD = 2;

	public static final int FLAG_PULSE_NODE = 1;
	public static final int FLAG_INTERNET_UPLINK = 1 << 1;
	public static final int NODE_TYPE_COMMUNITY_GATEWAY = 1 << 2;
	public static final int FLAG_WIFI_DIRECT_READY = 1 << 3;
	public static final int FLAG_DTN_MULE = 1 << 4;
	public static final int FLAG_COMMUNITY_CACHE = 1 << 5;

	private PulseTunnelProtocol() {
	}

	public static final class Frame {
		public final byte type;
		public final int streamId;
		public final byte[] payload;

		public Frame(byte type, int streamId, byte[] payload) {
			this.type = type;
			this.streamId = streamId;
			this.payload = payload;
		}
	}

	public static final class HelloPayload {
		public final String nodeId;
		public final int nodeFlags;
		public final int maxSharedMbps;
		public final int cacheSizeMb;
		public final int batteryPct;
		public final String wifiDirectHost;
		public final int wifiDirectPort;
		public final String wifiDirectToken;
		public final String classicBtAddress;
		public final String authorIdHex;

		public HelloPayload(String nodeId, int nodeFlags, int maxSharedMbps,
				int cacheSizeMb, int batteryPct, String wifiDirectHost,
				int wifiDirectPort, String wifiDirectToken) {
			this(nodeId, nodeFlags, maxSharedMbps, cacheSizeMb, batteryPct,
					wifiDirectHost, wifiDirectPort, wifiDirectToken, "", "");
		}

		public HelloPayload(String nodeId, int nodeFlags, int maxSharedMbps,
				int cacheSizeMb, int batteryPct, String wifiDirectHost,
				int wifiDirectPort, String wifiDirectToken,
				String classicBtAddress, String authorIdHex) {
			this.nodeId = nodeId;
			this.nodeFlags = nodeFlags;
			this.maxSharedMbps = maxSharedMbps;
			this.cacheSizeMb = cacheSizeMb;
			this.batteryPct = batteryPct;
			this.wifiDirectHost = wifiDirectHost == null ? "" : wifiDirectHost;
			this.wifiDirectPort = wifiDirectPort;
			this.wifiDirectToken = wifiDirectToken == null ? "" : wifiDirectToken;
			this.classicBtAddress = classicBtAddress == null ? "" : classicBtAddress;
			this.authorIdHex = authorIdHex == null ? "" : authorIdHex;
		}

		public byte[] encode() {
			byte[] idBytes = nodeId.getBytes(StandardCharsets.UTF_8);
			byte[] hostBytes = wifiDirectHost.getBytes(StandardCharsets.UTF_8);
			byte[] tokBytes = wifiDirectToken.getBytes(StandardCharsets.UTF_8);
			byte[] btBytes = classicBtAddress.getBytes(StandardCharsets.UTF_8);
			byte[] authBytes = authorIdHex.getBytes(StandardCharsets.UTF_8);
			ByteBuffer buf = ByteBuffer.allocate(
					2 + idBytes.length + 4 + 4 + 4 + 4 +
							2 + hostBytes.length + 4 + 2 + tokBytes.length +
							2 + btBytes.length + 2 + authBytes.length);
			buf.putShort((short) idBytes.length);
			buf.put(idBytes);
			buf.putInt(nodeFlags);
			buf.putInt(maxSharedMbps);
			buf.putInt(cacheSizeMb);
			buf.putInt(batteryPct);
			buf.putShort((short) hostBytes.length);
			buf.put(hostBytes);
			buf.putInt(wifiDirectPort);
			buf.putShort((short) tokBytes.length);
			buf.put(tokBytes);
			buf.putShort((short) btBytes.length);
			buf.put(btBytes);
			buf.putShort((short) authBytes.length);
			buf.put(authBytes);
			return buf.array();
		}

		public static HelloPayload decode(byte[] data) throws IOException {
			ByteBuffer buf = ByteBuffer.wrap(data);
			if (buf.remaining() < 2) throw new IOException("Truncated hello");
			int idLen = buf.getShort() & 0xFFFF;
			if (buf.remaining() < idLen + 16) throw new IOException("Truncated hello id");
			byte[] idBytes = new byte[idLen];
			buf.get(idBytes);
			int flags = buf.getInt();
			int mbps = buf.getInt();
			int cacheMb = buf.getInt();
			int battery = buf.getInt();
			String host = "";
			int port = 0;
			String token = "";
			String btAddr = "";
			String authorHex = "";
			if (buf.remaining() >= 2) {
				int hostLen = buf.getShort() & 0xFFFF;
				if (buf.remaining() >= hostLen + 4) {
					byte[] hb = new byte[hostLen];
					buf.get(hb);
					host = new String(hb, StandardCharsets.UTF_8);
					port = buf.getInt();
					if (buf.remaining() >= 2) {
						int tokLen = buf.getShort() & 0xFFFF;
						if (buf.remaining() >= tokLen) {
							byte[] tb = new byte[tokLen];
							buf.get(tb);
							token = new String(tb, StandardCharsets.UTF_8);
							if (buf.remaining() >= 2) {
								int btLen = buf.getShort() & 0xFFFF;
								if (buf.remaining() >= btLen) {
									byte[] bb = new byte[btLen];
									buf.get(bb);
									btAddr = new String(bb, StandardCharsets.UTF_8);
									if (buf.remaining() >= 2) {
										int authLen = buf.getShort() & 0xFFFF;
										if (buf.remaining() >= authLen) {
											byte[] ab = new byte[authLen];
											buf.get(ab);
											authorHex = new String(ab, StandardCharsets.UTF_8);
										}
									}
								}
							}
						}
					}
				}
			}
			return new HelloPayload(new String(idBytes, StandardCharsets.UTF_8),
					flags, mbps, cacheMb, battery, host, port, token, btAddr, authorHex);
		}
	}

	public static byte[] encodeConnectRequest(String host, int port) {
		byte[] hb = host.getBytes(StandardCharsets.UTF_8);
		ByteBuffer buf = ByteBuffer.allocate(2 + hb.length + 4);
		buf.putShort((short) hb.length);
		buf.put(hb);
		buf.putInt(port);
		return buf.array();
	}

	public static byte[] encodeWindowUpdate(int creditBytes) {
		ByteBuffer buf = ByteBuffer.allocate(4);
		buf.putInt(creditBytes);
		return buf.array();
	}

	public static int decodeWindowUpdate(byte[] payload) throws IOException {
		if (payload == null || payload.length < 4) {
			throw new IOException("Invalid window update");
		}
		return ByteBuffer.wrap(payload).getInt();
	}

	/**
	 * Compresses payload with fast native Deflate when compressible and beneficial.
	 * Returns null when compression would not save bandwidth (e.g. TLS application data,
	 * JPEG/PNG/MP4/GZIP, or payloads under 256 bytes).
	 */
	public static byte[] compressPayloadIfBeneficial(byte[] raw) {
		if (raw == null || raw.length < 256 || isLikelyIncompressible(raw)) {
			return null;
		}
		Deflater deflater = new Deflater(Deflater.BEST_SPEED);
		try {
			deflater.setInput(raw);
			deflater.finish();
			ByteArrayOutputStream bos = new ByteArrayOutputStream(raw.length);
			byte[] tmp = new byte[4096];
			while (!deflater.finished()) {
				int count = deflater.deflate(tmp);
				if (count <= 0) break;
				bos.write(tmp, 0, count);
			}
			byte[] compressed = bos.toByteArray();
			if (compressed.length + 5 >= raw.length - 32) {
				return null;
			}
			ByteBuffer out = ByteBuffer.allocate(5 + compressed.length);
			out.put(CODEC_DEFLATE);
			out.putInt(raw.length);
			out.put(compressed);
			return out.array();
		} finally {
			deflater.end();
		}
	}

	public static byte[] decompressPayload(byte[] framed) throws IOException {
		if (framed == null || framed.length < 5) {
			throw new IOException("Truncated compressed frame");
		}
		ByteBuffer buf = ByteBuffer.wrap(framed);
		byte codec = buf.get();
		int expectedLen = buf.getInt();
		if (expectedLen < 0 || expectedLen > MAX_PAYLOAD_BYTES) {
			throw new IOException("Invalid uncompressed length: " + expectedLen);
		}
		byte[] compressed = new byte[buf.remaining()];
		buf.get(compressed);
		if (codec == CODEC_DEFLATE) {
			Inflater inflater = new Inflater();
			try {
				inflater.setInput(compressed);
				byte[] out = new byte[expectedLen];
				int offset = 0;
				while (!inflater.finished() && offset < expectedLen) {
					int n = inflater.inflate(out, offset, expectedLen - offset);
					if (n == 0) {
						if (inflater.needsInput() || inflater.needsDictionary()) break;
					} else {
						offset += n;
					}
				}
				if (offset != expectedLen) {
					throw new IOException("Deflate length mismatch: " + offset + " != " + expectedLen);
				}
				return out;
			} catch (Exception e) {
				throw new IOException("Deflate decompress failed", e);
			} finally {
				inflater.end();
			}
		} else if (codec == CODEC_ZSTD) {
			try (ZstdInputStream zin = new ZstdInputStream(new ByteArrayInputStream(compressed))) {
				byte[] out = new byte[expectedLen];
				int offset = 0;
				while (offset < expectedLen) {
					int n = zin.read(out, offset, expectedLen - offset);
					if (n < 0) break;
					offset += n;
				}
				if (offset != expectedLen) {
					throw new IOException("Zstd length mismatch");
				}
				return out;
			}
		}
		throw new IOException("Unsupported compression codec: " + codec);
	}

	private static boolean isLikelyIncompressible(byte[] raw) {
		if (raw.length < 4) return true;
		int b0 = raw[0] & 0xFF;
		int b1 = raw[1] & 0xFF;
		int b2 = raw[2] & 0xFF;
		// TLS record (Application Data 0x17, Handshake 0x16, Alert 0x15)
		if ((b0 == 0x17 || b0 == 0x16 || b0 == 0x15) && b1 == 0x03 && b2 <= 0x04) {
			return true;
		}
		// GZIP, JPEG, PNG, ZSTD
		if (b0 == 0x1F && b1 == 0x8B) return true;
		if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true;
		if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && (raw[3] & 0xFF) == 0x47) return true;
		if (b0 == 0x28 && b1 == 0xB5 && b2 == 0x2F && (raw[3] & 0xFF) == 0xFD) return true;
		return false;
	}

	public static byte[] encodeFrameBytes(byte type, int streamId, byte[] payload)
			throws IOException {
		byte[] body = payload == null ? new byte[0] : payload;
		if (body.length > MAX_PAYLOAD_BYTES) {
			throw new IOException("Payload exceeds max frame size: " + body.length);
		}
		CRC32 crc = new CRC32();
		crc.update(type);
		crc.update((streamId >>> 24) & 0xFF);
		crc.update((streamId >>> 16) & 0xFF);
		crc.update((streamId >>> 8) & 0xFF);
		crc.update(streamId & 0xFF);
		crc.update(body, 0, body.length);

		byte[] packet = new byte[HEADER_BYTES + body.length];
		ByteBuffer buf = ByteBuffer.wrap(packet);
		buf.putInt(MAGIC);
		buf.put(VERSION);
		buf.put(type);
		buf.putInt(streamId);
		buf.putInt(body.length);
		buf.putInt((int) crc.getValue());
		if (body.length > 0) {
			buf.put(body);
		}
		return packet;
	}

	public static void writeFrame(OutputStream out, byte type, int streamId,
			byte[] payload) throws IOException {
		writeFrame(out, type, streamId, payload, true);
	}

	public static void writeFrame(OutputStream out, byte type, int streamId,
			byte[] payload, boolean flush) throws IOException {
		byte[] packet = encodeFrameBytes(type, streamId, payload);
		out.write(packet);
		if (flush) {
			out.flush();
		}
	}

	public static Frame readFrame(InputStream in) throws IOException {
		DataInputStream dis = (in instanceof DataInputStream)
				? (DataInputStream) in : new DataInputStream(in);
		byte[] hdr = new byte[HEADER_BYTES];
		try {
			dis.readFully(hdr);
		} catch (EOFException e) {
			throw new IOException("EOF reading frame header", e);
		}
		ByteBuffer hb = ByteBuffer.wrap(hdr);
		int magic = hb.getInt();
		if (magic != MAGIC) {
			throw new IOException("Invalid frame magic: 0x" + Integer.toHexString(magic));
		}
		byte version = hb.get();
		if (version != VERSION) {
			throw new IOException("Unsupported protocol version: " + version);
		}
		byte type = hb.get();
		int streamId = hb.getInt();
		int len = hb.getInt();
		int expectedCrc = hb.getInt();
		if (len < 0 || len > MAX_PAYLOAD_BYTES) {
			throw new IOException("Invalid frame length: " + len);
		}
		byte[] body = new byte[len];
		if (len > 0) {
			try {
				dis.readFully(body);
			} catch (EOFException e) {
				throw new IOException("Truncated frame payload", e);
			}
		}
		CRC32 crc = new CRC32();
		crc.update(type);
		crc.update((streamId >>> 24) & 0xFF);
		crc.update((streamId >>> 16) & 0xFF);
		crc.update((streamId >>> 8) & 0xFF);
		crc.update(streamId & 0xFF);
		crc.update(body, 0, body.length);
		if ((int) crc.getValue() != expectedCrc) {
			throw new IOException("Frame CRC32 mismatch");
		}
		return new Frame(type, streamId, body);
	}
}
