package org.pulse.mesh.net;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/**
 * Binary multiplexing framing protocol for Pulse mesh links (Bluetooth RFCOMM & Wi-Fi Direct).
 * Header format (18 bytes):
 *   [4B magic "PULS"][1B version=1][1B type][4B streamId][4B payloadLen][4B crc32]
 */
public final class PulseTunnelProtocol {

	public static final int MAGIC = 0x50554C53; // "PULS"
	public static final byte VERSION = 1;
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

		public HelloPayload(String nodeId, int nodeFlags, int maxSharedMbps,
				int cacheSizeMb, int batteryPct, String wifiDirectHost,
				int wifiDirectPort, String wifiDirectToken) {
			this.nodeId = nodeId;
			this.nodeFlags = nodeFlags;
			this.maxSharedMbps = maxSharedMbps;
			this.cacheSizeMb = cacheSizeMb;
			this.batteryPct = batteryPct;
			this.wifiDirectHost = wifiDirectHost == null ? "" : wifiDirectHost;
			this.wifiDirectPort = wifiDirectPort;
			this.wifiDirectToken = wifiDirectToken == null ? "" : wifiDirectToken;
		}

		public byte[] encode() {
			byte[] idBytes = nodeId.getBytes(StandardCharsets.UTF_8);
			byte[] hostBytes = wifiDirectHost.getBytes(StandardCharsets.UTF_8);
			byte[] tokBytes = wifiDirectToken.getBytes(StandardCharsets.UTF_8);
			ByteBuffer buf = ByteBuffer.allocate(
					2 + idBytes.length + 4 + 4 + 4 + 4 +
							2 + hostBytes.length + 4 + 2 + tokBytes.length);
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
						}
					}
				}
			}
			return new HelloPayload(new String(idBytes, StandardCharsets.UTF_8),
					flags, mbps, cacheMb, battery, host, port, token);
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

	public static void writeFrame(OutputStream out, byte type, int streamId,
			byte[] payload) throws IOException {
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

		DataOutputStream dos = new DataOutputStream(out);
		dos.writeInt(MAGIC);
		dos.writeByte(VERSION);
		dos.writeByte(type);
		dos.writeInt(streamId);
		dos.writeInt(body.length);
		dos.writeInt((int) crc.getValue());
		if (body.length > 0) {
			dos.write(body);
		}
		dos.flush();
	}

	public static Frame readFrame(InputStream in) throws IOException {
		DataInputStream dis = new DataInputStream(in);
		int magic = dis.readInt();
		if (magic != MAGIC) {
			throw new IOException("Invalid frame magic: 0x" + Integer.toHexString(magic));
		}
		byte version = dis.readByte();
		if (version != VERSION) {
			throw new IOException("Unsupported protocol version: " + version);
		}
		byte type = dis.readByte();
		int streamId = dis.readInt();
		int len = dis.readInt();
		int expectedCrc = dis.readInt();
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
