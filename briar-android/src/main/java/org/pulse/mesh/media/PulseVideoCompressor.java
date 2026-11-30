package org.pulse.mesh.media;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.Surface;

import org.briarproject.briar.api.pulse.PulseMediaManager;
import org.pulse.mesh.settings.PulsePreferences;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.annotation.Nullable;

/**
 * Pure open-source on-device video compressor using Android's native {@link MediaCodec},
 * {@link MediaExtractor}, {@link MediaMuxer}, and EGL14/GLES20 surface pipeline.
 * Produces compact H.264 + AAC MP4 files suitable for Bluetooth/Mesh transfer.
 */
public class PulseVideoCompressor {

	private static final String TAG = "PulseVideoComp";
	private static final long TIMEOUT_US = 10_000L;
	private static final long FAST_PASSTHROUGH_LIMIT_BYTES = 1_500_000L;

	public interface ProgressListener {
		void onProgress(int percent);
	}

	public static final class CompressionResult {
		public final File outputFile;
		public final byte[] thumbnailJpeg;
		public final long durationMs;
		public final int width;
		public final int height;
		public final long outputBytes;

		public CompressionResult(File outputFile, byte[] thumbnailJpeg,
				long durationMs, int width, int height, long outputBytes) {
			this.outputFile = outputFile;
			this.thumbnailJpeg = thumbnailJpeg;
			this.durationMs = durationMs;
			this.width = width;
			this.height = height;
			this.outputBytes = outputBytes;
		}
	}

	public static int[] computeTargetDimensions(int srcW, int srcH, int maxLongEdge) {
		if (srcW <= 0 || srcH <= 0) {
			return new int[]{640, 360};
		}
		int longEdge = Math.max(srcW, srcH);
		double scale = longEdge > maxLongEdge ? ((double) maxLongEdge / (double) longEdge) : 1.0;
		int outW = Math.max(2, ((int) Math.round(srcW * scale)) & ~1);
		int outH = Math.max(2, ((int) Math.round(srcH * scale)) & ~1);
		return new int[]{outW, outH};
	}

	public static int calculateTargetBitrate(String profile, long durationMs) {
		int baseBps = PulsePreferences.VIDEO_480P_BALANCED.equals(profile) ? 600_000 : 350_000;
		if (durationMs <= 0) return baseBps;
		// Keep total compressed size under ~3.6 MB (leaving headroom below 4 MB cap + audio)
		long maxBits = 3_400_000L * 8L;
		long durationSec = Math.max(1L, durationMs / 1000L);
		int capBps = (int) Math.max(120_000L, (maxBits / durationSec) - 40_000L);
		return Math.min(baseBps, capBps);
	}

	public static CompressionResult compress(
			Context context,
			Uri sourceUri,
			File outputFile,
			String profile,
			@Nullable ProgressListener listener,
			@Nullable AtomicBoolean cancelled) throws IOException {
		if (listener != null) listener.onProgress(2);

		MediaMetadataRetriever retriever = new MediaMetadataRetriever();
		long durationMs = 0L;
		int srcW = 640;
		int srcH = 360;
		int rotation = 0;
		byte[] thumb = new byte[0];
		long sourceSizeBytes = -1L;

		try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(sourceUri, "r")) {
			if (pfd == null) throw new IOException("Cannot open source video URI");
			sourceSizeBytes = pfd.getStatSize();
			retriever.setDataSource(pfd.getFileDescriptor());
			durationMs = parseLongSafe(retriever.extractMetadata(
					MediaMetadataRetriever.METADATA_KEY_DURATION), 0L);
			srcW = (int) parseLongSafe(retriever.extractMetadata(
					MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 640L);
			srcH = (int) parseLongSafe(retriever.extractMetadata(
					MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 360L);
			rotation = (int) parseLongSafe(retriever.extractMetadata(
					MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION), 0L);

			Bitmap frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
			if (frame != null) {
				thumb = encodeThumbnailJpeg(frame);
				frame.recycle();
			}
		} catch (Exception e) {
			if (e instanceof IOException) throw (IOException) e;
			throw new IOException("Failed to inspect video metadata", e);
		} finally {
			try {
				retriever.release();
			} catch (Exception ignored) {
			}
		}

		boolean swapDims = (rotation == 90 || rotation == 270);
		int dispW = swapDims ? srcH : srcW;
		int dispH = swapDims ? srcW : srcH;
		int maxEdge = PulsePreferences.VIDEO_480P_BALANCED.equals(profile) ? 854 : 640;
		int[] targetDims = computeTargetDimensions(dispW, dispH, maxEdge);
		int outW = targetDims[0];
		int outH = targetDims[1];
		int targetVideoBitrate = calculateTargetBitrate(profile, durationMs);
		int targetFps = PulsePreferences.VIDEO_480P_BALANCED.equals(profile) ? 24 : 20;

		if (listener != null) listener.onProgress(8);

		// Fast path: if source is already compact H.264 MP4 under 1.5 MB, copy directly
		if (sourceSizeBytes > 0 && sourceSizeBytes <= FAST_PASSTHROUGH_LIMIT_BYTES
				&& isAlreadyCompactH264Mp4(context, sourceUri)) {
			copyUriToFile(context, sourceUri, outputFile);
			if (listener != null) listener.onProgress(100);
			return new CompressionResult(outputFile, thumb, durationMs, dispW, dispH, outputFile.length());
		}

		try {
			transcodeWithMediaCodec(context, sourceUri, outputFile, outW, outH,
					targetVideoBitrate, targetFps, durationMs, listener, cancelled);
		} catch (Exception transcodeErr) {
			Log.w(TAG, "Hardware transcode fallback check: " + transcodeErr.getMessage());
			if (sourceSizeBytes > 0 && sourceSizeBytes <= PulseMediaManager.MAX_VIDEO_BYTES) {
				copyUriToFile(context, sourceUri, outputFile);
			} else {
				throw new IOException("Video compression failed: " + transcodeErr.getMessage(), transcodeErr);
			}
		}

		if (outputFile.length() > PulseMediaManager.MAX_VIDEO_BYTES) {
			throw new IOException("Compressed video exceeds 4 MB mesh limit (" + outputFile.length() + " B)");
		}
		if (listener != null) listener.onProgress(100);
		return new CompressionResult(outputFile, thumb, durationMs, outW, outH, outputFile.length());
	}

	private static boolean isAlreadyCompactH264Mp4(Context ctx, Uri uri) {
		MediaExtractor ex = new MediaExtractor();
		try (ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r")) {
			if (pfd == null) return false;
			ex.setDataSource(pfd.getFileDescriptor());
			for (int i = 0; i < ex.getTrackCount(); i++) {
				MediaFormat fmt = ex.getTrackFormat(i);
				String mime = fmt.getString(MediaFormat.KEY_MIME);
				if (MediaFormat.MIMETYPE_VIDEO_AVC.equals(mime)) {
					return true;
				}
			}
			return false;
		} catch (Exception e) {
			return false;
		} finally {
			ex.release();
		}
	}

	private static void transcodeWithMediaCodec(
			Context context,
			Uri sourceUri,
			File outputFile,
			int outW,
			int outH,
			int videoBitrate,
			int fps,
			long durationMs,
			@Nullable ProgressListener listener,
			@Nullable AtomicBoolean cancelled) throws IOException {
		MediaExtractor videoExtractor = new MediaExtractor();
		MediaExtractor audioExtractor = new MediaExtractor();
		MediaMuxer muxer = null;
		MediaCodec decoder = null;
		MediaCodec encoder = null;
		SurfaceTextureWrapper surfacePipe = null;

		try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(sourceUri, "r")) {
			if (pfd == null) throw new IOException("Cannot open source video FD");
			videoExtractor.setDataSource(pfd.getFileDescriptor());
			audioExtractor.setDataSource(pfd.getFileDescriptor());

			int videoTrack = selectTrack(videoExtractor, "video/");
			if (videoTrack < 0) throw new IOException("No video track found");
			videoExtractor.selectTrack(videoTrack);
			MediaFormat inVideoFmt = videoExtractor.getTrackFormat(videoTrack);
			String inVideoMime = inVideoFmt.getString(MediaFormat.KEY_MIME);

			int audioTrack = selectTrack(audioExtractor, "audio/");
			MediaFormat inAudioFmt = null;
			if (audioTrack >= 0) {
				audioExtractor.selectTrack(audioTrack);
				inAudioFmt = audioExtractor.getTrackFormat(audioTrack);
			}

			MediaFormat outVideoFmt = MediaFormat.createVideoFormat(
					MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH);
			outVideoFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
					MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
			outVideoFmt.setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate);
			outVideoFmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
			outVideoFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);

			encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
			encoder.configure(outVideoFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
			Surface encoderSurface = encoder.createInputSurface();
			surfacePipe = new SurfaceTextureWrapper(encoderSurface, outW, outH);
			encoder.start();

			decoder = MediaCodec.createDecoderByType(inVideoMime);
			decoder.configure(inVideoFmt, surfacePipe.getDecoderSurface(), null, 0);
			decoder.start();

			muxer = new MediaMuxer(outputFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
			int muxerVideoTrack = -1;
			int muxerAudioTrack = -1;
			boolean muxerStarted = false;

			// Copy compatible AAC audio directly (or skip audio if non-AAC to guarantee fast reliable muxing)
			boolean copyAudio = inAudioFmt != null
					&& MediaFormat.MIMETYPE_AUDIO_AAC.equals(inAudioFmt.getString(MediaFormat.KEY_MIME));

			MediaCodec.BufferInfo decInfo = new MediaCodec.BufferInfo();
			MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
			boolean inputDone = false;
			boolean decoderDone = false;
			boolean encoderDone = false;
			long minFrameDeltaUs = 1_000_000L / Math.max(1, fps);
			long lastEncodedPtsUs = -minFrameDeltaUs;

			while (!encoderDone) {
				if (cancelled != null && cancelled.get()) {
					throw new IOException("Compression cancelled");
				}
				if (!inputDone) {
					int inIdx = decoder.dequeueInputBuffer(TIMEOUT_US);
					if (inIdx >= 0) {
						ByteBuffer buf = decoder.getInputBuffer(inIdx);
						int sampleSize = videoExtractor.readSampleData(buf, 0);
						if (sampleSize < 0) {
							decoder.queueInputBuffer(inIdx, 0, 0, 0L,
									MediaCodec.BUFFER_FLAG_END_OF_STREAM);
							inputDone = true;
						} else {
							long pts = videoExtractor.getSampleTime();
							decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0);
							videoExtractor.advance();
						}
					}
				}

				if (!decoderDone) {
					int decIdx = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US);
					if (decIdx >= 0) {
						boolean eos = (decInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
						boolean render = decInfo.size > 0
								&& (decInfo.presentationTimeUs - lastEncodedPtsUs >= minFrameDeltaUs);
						decoder.releaseOutputBuffer(decIdx, render);
						if (render) {
							lastEncodedPtsUs = decInfo.presentationTimeUs;
							if (surfacePipe.awaitNewImage(2500)) {
								surfacePipe.drawAndSwap(decInfo.presentationTimeUs * 1000L);
							}
							if (listener != null && durationMs > 0) {
								int pct = 10 + (int) Math.min(82L,
										(decInfo.presentationTimeUs * 82L) / (durationMs * 1000L));
								listener.onProgress(pct);
							}
						}
						if (eos) {
							decoderDone = true;
							encoder.signalEndOfInputStream();
						}
					}
				}

				while (true) {
					int encIdx = encoder.dequeueOutputBuffer(encInfo, TIMEOUT_US);
					if (encIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
						break;
					} else if (encIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
						if (muxerStarted) throw new IOException("Encoder format changed twice");
						MediaFormat newVideoFmt = encoder.getOutputFormat();
						muxerVideoTrack = muxer.addTrack(newVideoFmt);
						if (copyAudio) {
							muxerAudioTrack = muxer.addTrack(inAudioFmt);
						}
						muxer.start();
						muxerStarted = true;
					} else if (encIdx >= 0) {
						ByteBuffer outBuf = encoder.getOutputBuffer(encIdx);
						if ((encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
							encInfo.size = 0;
						}
						if (encInfo.size > 0 && muxerStarted) {
							outBuf.position(encInfo.offset);
							outBuf.limit(encInfo.offset + encInfo.size);
							muxer.writeSampleData(muxerVideoTrack, outBuf, encInfo);
						}
						encoder.releaseOutputBuffer(encIdx, false);
						if ((encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
							encoderDone = true;
							break;
						}
					}
				}
			}

			if (copyAudio && muxerStarted && muxerAudioTrack >= 0) {
				ByteBuffer audioBuf = ByteBuffer.allocate(262_144);
				MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
				while (true) {
					if (cancelled != null && cancelled.get()) {
						throw new IOException("Compression cancelled");
					}
					int sz = audioExtractor.readSampleData(audioBuf, 0);
					if (sz < 0) break;
					audioInfo.offset = 0;
					audioInfo.size = sz;
					audioInfo.presentationTimeUs = audioExtractor.getSampleTime();
					audioInfo.flags = audioExtractor.getSampleFlags();
					muxer.writeSampleData(muxerAudioTrack, audioBuf, audioInfo);
					audioExtractor.advance();
				}
			}

			if (muxerStarted) {
				muxer.stop();
			}
			if (listener != null) listener.onProgress(96);
		} finally {
			if (decoder != null) {
				try {
					decoder.stop();
				} catch (Exception ignored) {
				}
				decoder.release();
			}
			if (encoder != null) {
				try {
					encoder.stop();
				} catch (Exception ignored) {
				}
				encoder.release();
			}
			if (surfacePipe != null) {
				surfacePipe.release();
			}
			if (muxer != null) {
				try {
					muxer.release();
				} catch (Exception ignored) {
				}
			}
			videoExtractor.release();
			audioExtractor.release();
		}
	}

	private static int selectTrack(MediaExtractor extractor, String mimePrefix) {
		for (int i = 0; i < extractor.getTrackCount(); i++) {
			MediaFormat f = extractor.getTrackFormat(i);
			String mime = f.getString(MediaFormat.KEY_MIME);
			if (mime != null && mime.startsWith(mimePrefix)) {
				return i;
			}
		}
		return -1;
	}

	private static byte[] encodeThumbnailJpeg(Bitmap src) {
		int maxSide = 320;
		int w = src.getWidth();
		int h = src.getHeight();
		double scale = Math.max(w, h) > maxSide ? (double) maxSide / Math.max(w, h) : 1.0;
		Bitmap scaled = scale < 1.0
				? Bitmap.createScaledBitmap(src, Math.max(1, (int) (w * scale)),
				Math.max(1, (int) (h * scale)), true)
				: src;
		ByteArrayOutputStream bos = new ByteArrayOutputStream();
		scaled.compress(Bitmap.CompressFormat.JPEG, 70, bos);
		if (scaled != src) scaled.recycle();
		return bos.toByteArray();
	}

	private static void copyUriToFile(Context ctx, Uri src, File dst) throws IOException {
		try (ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(src, "r");
			 FileInputStream fis = new FileInputStream(pfd.getFileDescriptor());
			 FileOutputStream fos = new FileOutputStream(dst)) {
			byte[] buf = new byte[32_768];
			int n;
			while ((n = fis.read(buf)) != -1) {
				fos.write(buf, 0, n);
			}
			fos.flush();
		}
	}

	private static long parseLongSafe(@Nullable String val, long def) {
		if (val == null) return def;
		try {
			return Long.parseLong(val.trim());
		} catch (NumberFormatException e) {
			return def;
		}
	}

	/**
	 * Minimal EGL14 + GLES20 SurfaceTexture blitter from MediaCodec decoder to encoder InputSurface.
	 */
	private static final class SurfaceTextureWrapper implements SurfaceTexture.OnFrameAvailableListener {
		private static final String VERTEX_SHADER =
				"uniform mat4 uMVPMatrix;\n"
						+ "uniform mat4 uSTMatrix;\n"
						+ "attribute vec4 aPosition;\n"
						+ "attribute vec4 aTextureCoord;\n"
						+ "varying vec2 vTextureCoord;\n"
						+ "void main() {\n"
						+ "  gl_Position = uMVPMatrix * aPosition;\n"
						+ "  vTextureCoord = (uSTMatrix * aTextureCoord).xy;\n"
						+ "}\n";

		private static final String FRAGMENT_SHADER =
				"#extension GL_OES_EGL_image_external : require\n"
						+ "precision mediump float;\n"
						+ "varying vec2 vTextureCoord;\n"
						+ "uniform samplerExternalOES sTexture;\n"
						+ "void main() {\n"
						+ "  gl_FragColor = texture2D(sTexture, vTextureCoord);\n"
						+ "}\n";

		private final EGLDisplay eglDisplay;
		private final EGLContext eglContext;
		private final EGLSurface eglSurface;
		private final Surface encoderInputSurface;
		private final Surface decoderOutputSurface;
		private final SurfaceTexture surfaceTexture;
		private final Object frameSync = new Object();
		private boolean frameAvailable = false;

		private final int program;
		private final int textureId;
		private final int uMVPMatrixHandle;
		private final int uSTMatrixHandle;
		private final int aPositionHandle;
		private final int aTextureHandle;
		private final float[] mvpMatrix = new float[16];
		private final float[] stMatrix = new float[16];
		private final FloatBuffer triangleVertices;

		SurfaceTextureWrapper(Surface encoderInputSurface, int width, int height) throws IOException {
			this.encoderInputSurface = encoderInputSurface;

			eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
			if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw new IOException("No EGL14 display");
			int[] version = new int[2];
			if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
				throw new IOException("eglInitialize failed");
			}
			int[] attribList = {
					EGL14.EGL_RED_SIZE, 8,
					EGL14.EGL_GREEN_SIZE, 8,
					EGL14.EGL_BLUE_SIZE, 8,
					EGL14.EGL_ALPHA_SIZE, 8,
					EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
					0x3142, 1, // EGL_RECORDABLE_ANDROID
					EGL14.EGL_NONE
			};
			EGLConfig[] configs = new EGLConfig[1];
			int[] numConfigs = new int[1];
			if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)) {
				throw new IOException("eglChooseConfig failed");
			}
			int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
			eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
			int[] surfAttribs = {EGL14.EGL_NONE};
			eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encoderInputSurface, surfAttribs, 0);
			if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
				throw new IOException("eglMakeCurrent failed");
			}

			GLES20.glViewport(0, 0, width, height);
			float[] verts = {
					-1f, -1f, 0f, 0f, 0f,
					1f, -1f, 0f, 1f, 0f,
					-1f, 1f, 0f, 0f, 1f,
					1f, 1f, 0f, 1f, 1f
			};
			triangleVertices = ByteBuffer.allocateDirect(verts.length * 4)
					.order(ByteOrder.nativeOrder()).asFloatBuffer();
			triangleVertices.put(verts).position(0);

			int vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
			int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
			program = GLES20.glCreateProgram();
			GLES20.glAttachShader(program, vs);
			GLES20.glAttachShader(program, fs);
			GLES20.glLinkProgram(program);

			aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition");
			aTextureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord");
			uMVPMatrixHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix");
			uSTMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix");

			int[] textures = new int[1];
			GLES20.glGenTextures(1, textures, 0);
			textureId = textures[0];
			GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
			GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
					GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
			GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
					GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
			GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
					GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
			GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
					GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

			Matrix.setIdentityM(mvpMatrix, 0);
			surfaceTexture = new SurfaceTexture(textureId);
			surfaceTexture.setOnFrameAvailableListener(this);
			decoderOutputSurface = new Surface(surfaceTexture);
		}

		Surface getDecoderSurface() {
			return decoderOutputSurface;
		}

		@Override
		public void onFrameAvailable(SurfaceTexture st) {
			synchronized (frameSync) {
				frameAvailable = true;
				frameSync.notifyAll();
			}
		}

		boolean awaitNewImage(int timeoutMs) {
			long deadline = System.currentTimeMillis() + timeoutMs;
			synchronized (frameSync) {
				while (!frameAvailable) {
					long rem = deadline - System.currentTimeMillis();
					if (rem <= 0) return false;
					try {
						frameSync.wait(rem);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						return false;
					}
				}
				frameAvailable = false;
			}
			surfaceTexture.updateTexImage();
			surfaceTexture.getTransformMatrix(stMatrix);
			return true;
		}

		void drawAndSwap(long ptsNanos) {
			GLES20.glUseProgram(program);
			GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
			GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);

			triangleVertices.position(0);
			GLES20.glVertexAttribPointer(aPositionHandle, 3, GLES20.GL_FLOAT, false, 20, triangleVertices);
			GLES20.glEnableVertexAttribArray(aPositionHandle);

			triangleVertices.position(3);
			GLES20.glVertexAttribPointer(aTextureHandle, 2, GLES20.GL_FLOAT, false, 20, triangleVertices);
			GLES20.glEnableVertexAttribArray(aTextureHandle);

			GLES20.glUniformMatrix4fv(uMVPMatrixHandle, 1, false, mvpMatrix, 0);
			GLES20.glUniformMatrix4fv(uSTMatrixHandle, 1, false, stMatrix, 0);
			GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

			android.opengl.EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNanos);
			EGL14.eglSwapBuffers(eglDisplay, eglSurface);
		}

		private static int compileShader(int type, String src) {
			int s = GLES20.glCreateShader(type);
			GLES20.glShaderSource(s, src);
			GLES20.glCompileShader(s);
			return s;
		}

		void release() {
			try {
				EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
				EGL14.eglDestroySurface(eglDisplay, eglSurface);
				EGL14.eglDestroyContext(eglDisplay, eglContext);
				EGL14.eglTerminate(eglDisplay);
			} catch (Exception ignored) {
			}
			decoderOutputSurface.release();
			surfaceTexture.release();
			encoderInputSurface.release();
		}
	}
}
