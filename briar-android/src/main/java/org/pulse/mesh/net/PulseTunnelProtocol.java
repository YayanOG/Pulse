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
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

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
	public static final byte FRAME_VOICE_OPUS_LIVE = 21;
	public static final byte FRAME_AUTH_PROOF = 22;
	public static final byte FRAME_TRANSPORT_DRAIN = 23;
	public static final byte FRAME_TRANSPORT_DRAIN_ACK = 24;

	public static final String AUTH_SIGNATURE_LABEL = "org.pulse.mesh/PEER_AUTH_V1";
	public static final String VOICE_KEY_DERIVE_LABEL = "org.pulse.mesh/VOICE_LINK_KEY_V1";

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
		public final byte[] authNonce;
		public final byte[] ephemeralPublicKey;

		public HelloPayload(String nodeId, int nodeFlags, int maxSharedMbps,
				int cacheSizeMb, int batteryPct, String wifiDirectHost,
				int wifiDirectPort, String wifiDirectToken) {
			this(nodeId, nodeFlags, maxSharedMbps, cacheSizeMb, batteryPct,
					wifiDirectHost, wifiDirectPort, wifiDirectToken, "", "",
					new byte[0], new byte[0]);
		}

		public HelloPayload(String nodeId, int nodeFlags, int maxSharedMbps,
				int cacheSizeMb, int batteryPct, String wifiDirectHost,
				int wifiDirectPort, String wifiDirectToken,
				String classicBtAddress, String authorIdHex) {
			this(nodeId, nodeFlags, maxSharedMbps, cacheSizeMb, batteryPct,
					wifiDirectHost, wifiDirectPort, wifiDirectToken,
					classicBtAddress, authorIdHex, new byte[0], new byte[0]);
		}

		public HelloPayload(String nodeId, int nodeFlags, int maxSharedMbps,
				int cacheSizeMb, int batteryPct, String wifiDirectHost,
				int wifiDirectPort, String wifiDirectToken,
				String classicBtAddress, String authorIdHex,
				byte[] authNonce, byte[] ephemeralPublicKey) {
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
			this.authNonce = authNonce == null ? new byte[0] : authNonce.clone();
			this.ephemeralPublicKey = ephemeralPublicKey == null ? new byte[0] : ephemeralPublicKey.clone();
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
							2 + btBytes.length + 2 + authBytes.length +
							2 + authNonce.length + 2 + ephemeralPublicKey.length);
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
			buf.putShort((short) authNonce.length);
			if (authNonce.length > 0) buf.put(authNonce);
			buf.putShort((short) ephemeralPublicKey.length);
			if (ephemeralPublicKey.length > 0) buf.put(ephemeralPublicKey);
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
			byte[] nonce = new byte[0];
			byte[] ephPub = new byte[0];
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
											if (buf.remaining() >= 2) {
												int nonceLen = buf.getShort() & 0xFFFF;
												if (nonceLen <= buf.remaining()) {
													nonce = new byte[nonceLen];
													if (nonceLen > 0) buf.get(nonce);
													if (buf.remaining() >= 2) {
														int ephLen = buf.getShort() & 0xFFFF;
														if (ephLen <= buf.remaining()) {
															ephPub = new byte[ephLen];
															if (ephLen > 0) buf.get(ephPub);
														}
													}
												}
											}
										}
									}
								}
							}
						}
					}
				}
			}
			return new HelloPayload(new String(idBytes, StandardCharsets.UTF_8),
					flags, mbps, cacheMb, battery, host, port, token, btAddr, authorHex,
					nonce, ephPub);
		}
	}

	/**
	 * Signed peer identity proof exchanged during mesh handshake (Ed25519 challenge-response).
	 */
	public static final class AuthProofPayload {
		public final String authorIdHex;
		public final int authorFormatVersion;
		public final String authorName;
		public final byte[] authorPublicKey;
		public final byte[] signature;
		public final byte[] challengeNonceEcho;

		public AuthProofPayload(String authorIdHex, int authorFormatVersion,
				String authorName, byte[] authorPublicKey,
				byte[] signature, byte[] challengeNonceEcho) {
			this.authorIdHex = authorIdHex == null ? "" : authorIdHex;
			this.authorFormatVersion = authorFormatVersion;
			this.authorName = authorName == null ? "" : authorName;
			this.authorPublicKey = authorPublicKey == null ? new byte[0] : authorPublicKey.clone();
			this.signature = signature == null ? new byte[0] : signature.clone();
			this.challengeNonceEcho = challengeNonceEcho == null ? new byte[0] : challengeNonceEcho.clone();
		}

		public byte[] encode() {
			byte[] idBytes = authorIdHex.getBytes(StandardCharsets.UTF_8);
			byte[] nameBytes = authorName.getBytes(StandardCharsets.UTF_8);
			ByteBuffer buf = ByteBuffer.allocate(
					2 + idBytes.length + 4 + 2 + nameBytes.length
							+ 2 + authorPublicKey.length
							+ 2 + signature.length
							+ 2 + challengeNonceEcho.length);
			buf.putShort((short) idBytes.length);
			buf.put(idBytes);
			buf.putInt(authorFormatVersion);
			buf.putShort((short) nameBytes.length);
			buf.put(nameBytes);
			buf.putShort((short) authorPublicKey.length);
			buf.put(authorPublicKey);
			buf.putShort((short) signature.length);
			buf.put(signature);
			buf.putShort((short) challengeNonceEcho.length);
			buf.put(challengeNonceEcho);
			return buf.array();
		}

		public static AuthProofPayload decode(byte[] data) throws IOException {
			if (data == null || data.length < 14) {
				throw new IOException("Truncated auth proof");
			}
			ByteBuffer buf = ByteBuffer.wrap(data);
			if (buf.remaining() < 2) throw new IOException("Truncated auth proof id");
			int idLen = buf.getShort() & 0xFFFF;
			if (idLen > buf.remaining()) throw new IOException("Invalid auth proof id length");
			byte[] idBytes = new byte[idLen];
			buf.get(idBytes);

			if (buf.remaining() < 4 + 2) throw new IOException("Truncated auth proof version");
			int ver = buf.getInt();
			int nameLen = buf.getShort() & 0xFFFF;
			if (nameLen > buf.remaining()) throw new IOException("Invalid auth proof name length");
			byte[] nameBytes = new byte[nameLen];
			buf.get(nameBytes);

			if (buf.remaining() < 2) throw new IOException("Truncated auth proof pubkey len");
			int pkLen = buf.getShort() & 0xFFFF;
			if (pkLen > buf.remaining()) throw new IOException("Invalid auth proof pubkey length");
			byte[] pkBytes = new byte[pkLen];
			buf.get(pkBytes);

			if (buf.remaining() < 2) throw new IOException("Truncated auth proof sig len");
			int sigLen = buf.getShort() & 0xFFFF;
			if (sigLen > buf.remaining()) throw new IOException("Invalid auth proof sig length");
			byte[] sigBytes = new byte[sigLen];
			buf.get(sigBytes);

			if (buf.remaining() < 2) throw new IOException("Truncated auth proof nonce len");
			int nonceLen = buf.getShort() & 0xFFFF;
			if (nonceLen > buf.remaining()) throw new IOException("Invalid auth proof nonce length");
			byte[] nonceBytes = new byte[nonceLen];
			buf.get(nonceBytes);

			return new AuthProofPayload(
					new String(idBytes, StandardCharsets.UTF_8),
					ver,
					new String(nameBytes, StandardCharsets.UTF_8),
					pkBytes,
					sigBytes,
					nonceBytes);
		}

		public static byte[] buildAuthTranscript(String signerAuthorHex,
				String signerNodeId, String peerNodeId,
				byte[] signerNonce, byte[] peerChallengeNonce,
				byte[] signerEphPub, byte[] peerEphPub) {
			byte[] aHex = (signerAuthorHex == null ? "" : signerAuthorHex)
					.getBytes(StandardCharsets.UTF_8);
			byte[] sNode = (signerNodeId == null ? "" : signerNodeId)
					.getBytes(StandardCharsets.UTF_8);
			byte[] pNode = (peerNodeId == null ? "" : peerNodeId)
					.getBytes(StandardCharsets.UTF_8);
			byte[] sN = signerNonce == null ? new byte[0] : signerNonce;
			byte[] pN = peerChallengeNonce == null ? new byte[0] : peerChallengeNonce;
			byte[] sE = signerEphPub == null ? new byte[0] : signerEphPub;
			byte[] pE = peerEphPub == null ? new byte[0] : peerEphPub;
			ByteBuffer buf = ByteBuffer.allocate(
					4 + aHex.length + 4 + sNode.length + 4 + pNode.length
							+ 4 + sN.length + 4 + pN.length
							+ 4 + sE.length + 4 + pE.length);
			putLengthPrefixed(buf, aHex);
			putLengthPrefixed(buf, sNode);
			putLengthPrefixed(buf, pNode);
			putLengthPrefixed(buf, sN);
			putLengthPrefixed(buf, pN);
			putLengthPrefixed(buf, sE);
			putLengthPrefixed(buf, pE);
			return buf.array();
		}

		private static void putLengthPrefixed(ByteBuffer buf, byte[] data) {
			buf.putInt(data.length);
			if (data.length > 0) buf.put(data);
		}
	}

	/**
	 * AEAD (AES-256-GCM) encryption for voice payloads in transit over mesh links.
	 */
	public static final class VoiceCrypto {
		public static final byte CRYPTO_VERSION_AES_GCM = 1;
		public static final int GCM_IV_BYTES = 12;
		public static final int GCM_TAG_BITS = 128;
		private static final byte[] VOICE_KEY_DOMAIN =
				"org.pulse.mesh/VOICE_AEAD_V1".getBytes(StandardCharsets.UTF_8);
		private static final SecureRandom RANDOM = new SecureRandom();

		private VoiceCrypto() {
		}

		public static byte[] deriveSessionVoiceKey(byte[] linkSessionKey, byte[] groupIdBytes) {
			if (linkSessionKey == null || linkSessionKey.length < 16) {
				throw new IllegalArgumentException("Invalid linkSessionKey");
			}
			if (groupIdBytes == null || groupIdBytes.length != 32) {
				throw new IllegalArgumentException("Invalid groupIdBytes");
			}
			try {
				MessageDigest md = MessageDigest.getInstance("SHA-256");
				md.update(VOICE_KEY_DOMAIN);
				md.update(linkSessionKey);
				md.update(groupIdBytes);
				return md.digest();
			} catch (GeneralSecurityException e) {
				throw new IllegalStateException("SHA-256 unavailable", e);
			}
		}

		public static byte[] encryptVoicePayload(byte[] sessionKey, byte[] aad, byte[] plaintext)
				throws GeneralSecurityException {
			if (sessionKey == null || sessionKey.length != 32) {
				throw new GeneralSecurityException("Invalid AES-256 voice key");
			}
			byte[] iv = new byte[GCM_IV_BYTES];
			RANDOM.nextBytes(iv);
			Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
			cipher.init(Cipher.ENCRYPT_MODE,
					new SecretKeySpec(sessionKey, "AES"),
					new GCMParameterSpec(GCM_TAG_BITS, iv));
			if (aad != null && aad.length > 0) {
				cipher.updateAAD(aad);
			}
			byte[] ct = cipher.doFinal(plaintext == null ? new byte[0] : plaintext);
			byte[] out = new byte[1 + GCM_IV_BYTES + ct.length];
			out[0] = CRYPTO_VERSION_AES_GCM;
			System.arraycopy(iv, 0, out, 1, GCM_IV_BYTES);
			System.arraycopy(ct, 0, out, 1 + GCM_IV_BYTES, ct.length);
			return out;
		}

		public static byte[] decryptVoicePayload(byte[] sessionKey, byte[] aad, byte[] encrypted)
				throws GeneralSecurityException {
			if (sessionKey == null || sessionKey.length != 32) {
				throw new GeneralSecurityException("Invalid AES-256 voice key");
			}
			if (encrypted == null || encrypted.length <= 1 + GCM_IV_BYTES + (GCM_TAG_BITS / 8)) {
				throw new GeneralSecurityException("Truncated encrypted voice payload");
			}
			if (encrypted[0] != CRYPTO_VERSION_AES_GCM) {
				throw new GeneralSecurityException("Unsupported voice crypto version: " + encrypted[0]);
			}
			byte[] iv = new byte[GCM_IV_BYTES];
			System.arraycopy(encrypted, 1, iv, 0, GCM_IV_BYTES);
			int ctLen = encrypted.length - 1 - GCM_IV_BYTES;
			Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
			cipher.init(Cipher.DECRYPT_MODE,
					new SecretKeySpec(sessionKey, "AES"),
					new GCMParameterSpec(GCM_TAG_BITS, iv));
			if (aad != null && aad.length > 0) {
				cipher.updateAAD(aad);
			}
			return cipher.doFinal(encrypted, 1 + GCM_IV_BYTES, ctLen);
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
