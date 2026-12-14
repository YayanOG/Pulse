package org.pulse.mesh.security;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import org.pulse.mesh.diagnostics.PulseDiagnosticsStore;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;

import javax.annotation.Nullable;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.inject.Inject;
import javax.inject.Singleton;

/**
 * Manages hardware-backed Android Keystore automatic sign-in vs. forced password mode.
 *
 * - Mode "auto" (Acceso automático): Encrypts the account unlock password with an AES-256-GCM
 *   non-exportable key inside AndroidKeyStore so Pulse opens directly without prompting every time.
 * - Mode "password" (Contraseña forzosa): Immediately deletes the AndroidKeyStore key and wipes
 *   any stored ciphertext so the user must type their password on every app launch.
 * - Manual Sign-Out ("Cerrar sesión") also wipes the stored Keystore credential for safety.
 */
@Singleton
public class PulseAutoUnlockManager {

	private static final String TAG = "PulseSecurity";
	private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
	private static final String KEY_ALIAS = "pulse_auto_unlock_aes256_gcm_v1";
	private static final String TRANSFORMATION = "AES/GCM/NoPadding";
	private static final int GCM_TAG_BITS = 128;

	private static final String PREFS_FILE = "pulse_keystore_unlock_prefs";
	public static final String PREF_KEY_UNLOCK_MODE = "pref_key_startup_unlock_mode";
	private static final String KEY_ENCRYPTED_BLOB = "enc_unlock_blob";

	public static final String MODE_PASSWORD_REQUIRED = "password";
	public static final String MODE_AUTO_UNLOCK = "auto";

	interface CryptoBackend {
		String encrypt(byte[] plainBytes) throws Exception;
		@Nullable
		byte[] decrypt(String blob) throws Exception;
		void deleteKey();
	}

	@Nullable
	private final Context appContext;
	private final SharedPreferences prefs;
	private final CryptoBackend cryptoBackend;
	@Nullable
	private char[] sessionPasswordChars;

	@Inject
	public PulseAutoUnlockManager(Application app) {
		this(app, app.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE),
				new AndroidKeystoreCryptoBackend());
	}

	PulseAutoUnlockManager(@Nullable Context appContext, SharedPreferences prefs,
			CryptoBackend cryptoBackend) {
		this.appContext = appContext;
		this.prefs = prefs;
		this.cryptoBackend = cryptoBackend;
	}

	public String getUnlockMode() {
		String mode = prefs.getString(PREF_KEY_UNLOCK_MODE, MODE_PASSWORD_REQUIRED);
		if (MODE_AUTO_UNLOCK.equals(mode) && prefs.contains(KEY_ENCRYPTED_BLOB)) {
			return MODE_AUTO_UNLOCK;
		}
		return MODE_PASSWORD_REQUIRED;
	}

	public boolean isAutoUnlockEnabled() {
		return MODE_AUTO_UNLOCK.equals(getUnlockMode());
	}

	public synchronized boolean hasSessionPassword() {
		return sessionPasswordChars != null && sessionPasswordChars.length > 0;
	}

	private void clearSessionPasswordCharsLocked() {
		if (sessionPasswordChars != null) {
			Arrays.fill(sessionPasswordChars, '\0');
			sessionPasswordChars = null;
		}
	}

	/**
	 * Called whenever the account password is verified during sign-in, account creation,
	 * or password change. Stores the password in a wipeable {@code char[]} buffer and
	 * clears it immediately after encrypting into AndroidKeyStore if auto-unlock is enabled.
	 */
	public synchronized void onSessionUnlocked(String password) {
		if (password == null || password.isEmpty()) return;
		clearSessionPasswordCharsLocked();
		char[] chars = password.toCharArray();
		String configured = prefs.getString(PREF_KEY_UNLOCK_MODE, MODE_PASSWORD_REQUIRED);
		if (MODE_AUTO_UNLOCK.equals(configured)) {
			try {
				encryptAndStorePassword(chars);
			} finally {
				Arrays.fill(chars, '\0');
			}
		} else {
			this.sessionPasswordChars = chars;
		}
	}

	/**
	 * Enables automatic sign-in using the current verified session password, then
	 * zeroes the in-memory {@code char[]} buffer immediately.
	 */
	public synchronized boolean enableAutoUnlockFromSession() {
		if (sessionPasswordChars == null || sessionPasswordChars.length == 0) {
			return false;
		}
		try {
			if (encryptAndStorePassword(sessionPasswordChars)) {
				prefs.edit().putString(PREF_KEY_UNLOCK_MODE, MODE_AUTO_UNLOCK).apply();
				Log.i(TAG, "Auto-unlock enabled using hardware-backed Android Keystore");
				return true;
			}
			return false;
		} finally {
			clearSessionPasswordCharsLocked();
		}
	}

	public synchronized boolean enableAutoUnlockWithPassword(String password) {
		if (password == null || password.isEmpty()) return false;
		char[] chars = password.toCharArray();
		try {
			if (encryptAndStorePassword(chars)) {
				prefs.edit().putString(PREF_KEY_UNLOCK_MODE, MODE_AUTO_UNLOCK).apply();
				Log.i(TAG, "Auto-unlock enabled using hardware-backed Android Keystore");
				return true;
			}
			return false;
		} finally {
			Arrays.fill(chars, '\0');
			clearSessionPasswordCharsLocked();
		}
	}

	/**
	 * Switches to forced-password mode ("Exigir contraseña siempre"), deleting the key
	 * from AndroidKeyStore and erasing the encrypted credential from disk.
	 */
	public synchronized void setForcedPasswordMode() {
		clearSessionPasswordCharsLocked();
		cryptoBackend.deleteKey();
		prefs.edit()
				.putString(PREF_KEY_UNLOCK_MODE, MODE_PASSWORD_REQUIRED)
				.remove(KEY_ENCRYPTED_BLOB)
				.apply();
		Log.i(TAG, "Forced password mode enabled; Android Keystore credential wiped");
	}

	/**
	 * Called when the user explicitly taps "Cerrar sesión" or deletes their account:
	 * wipes the AndroidKeyStore credential, in-memory password buffer, and local diagnostics.
	 */
	public synchronized void onManualSignOut() {
		clearSessionPasswordCharsLocked();
		setForcedPasswordMode();
		if (appContext != null) {
			PulseDiagnosticsStore.clearAll(appContext);
		}
	}

	@Nullable
	public synchronized String tryDecryptSavedPassword() {
		String mode = prefs.getString(PREF_KEY_UNLOCK_MODE, MODE_PASSWORD_REQUIRED);
		if (!MODE_AUTO_UNLOCK.equals(mode)) {
			return null;
		}
		String blob = prefs.getString(KEY_ENCRYPTED_BLOB, null);
		if (blob == null || !blob.contains(":")) {
			return null;
		}
		byte[] plain = null;
		try {
			plain = cryptoBackend.decrypt(blob);
			if (plain == null) {
				return null;
			}
			return new String(plain, StandardCharsets.UTF_8);
		} catch (Exception e) {
			if (isPermanentKeystoreFailure(e)) {
				Log.w(TAG, "Permanent Keystore failure during auto-unlock, resetting to password mode: "
						+ e.getClass().getSimpleName());
				setForcedPasswordMode();
			} else {
				Log.w(TAG, "Transient Keystore error during auto-unlock (preserving key): "
						+ e.getClass().getSimpleName() + ": " + e.getMessage());
			}
			return null;
		} finally {
			if (plain != null) {
				Arrays.fill(plain, (byte) 0);
			}
		}
	}

	static boolean isPermanentKeystoreFailure(@Nullable Throwable t) {
		Throwable cur = t;
		int depth = 0;
		while (cur != null && depth < 10) {
			if (cur instanceof AEADBadTagException) {
				return true;
			}
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
					&& cur instanceof KeyPermanentlyInvalidatedException) {
				return true;
			}
			if ("android.security.keystore.KeyPermanentlyInvalidatedException"
					.equals(cur.getClass().getName())) {
				return true;
			}
			cur = cur.getCause();
			depth++;
		}
		return false;
	}

	private synchronized boolean encryptAndStorePassword(char[] passwordChars) {
		byte[] plainBytes = null;
		ByteBuffer encodedBuf = null;
		try {
			encodedBuf = StandardCharsets.UTF_8.encode(CharBuffer.wrap(passwordChars));
			plainBytes = new byte[encodedBuf.remaining()];
			encodedBuf.get(plainBytes);
			String encoded = cryptoBackend.encrypt(plainBytes);
			prefs.edit().putString(KEY_ENCRYPTED_BLOB, encoded).apply();
			return true;
		} catch (Exception e) {
			Log.w(TAG, "AndroidKeyStore encryption error: " + e.getMessage());
			return false;
		} finally {
			if (plainBytes != null) {
				Arrays.fill(plainBytes, (byte) 0);
			}
			if (encodedBuf != null && encodedBuf.hasArray()) {
				Arrays.fill(encodedBuf.array(), (byte) 0);
			}
		}
	}

	private static final class AndroidKeystoreCryptoBackend implements CryptoBackend {
		@Override
		public String encrypt(byte[] plainBytes) throws Exception {
			if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
				throw new IllegalStateException("AndroidKeyStore AES requires API 23+");
			}
			SecretKey secretKey = getOrCreateSecretKey();
			Cipher cipher = Cipher.getInstance(TRANSFORMATION);
			cipher.init(Cipher.ENCRYPT_MODE, secretKey);
			byte[] iv = cipher.getIV();
			byte[] ct = cipher.doFinal(plainBytes);
			return Base64.encodeToString(iv, Base64.NO_WRAP)
					+ ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
		}

		@Override
		@Nullable
		public byte[] decrypt(String blob) throws Exception {
			if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
				return null;
			}
			int sep = blob.indexOf(':');
			byte[] iv = Base64.decode(blob.substring(0, sep), Base64.NO_WRAP);
			byte[] ct = Base64.decode(blob.substring(sep + 1), Base64.NO_WRAP);

			KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
			ks.load(null);
			KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
			if (!(entry instanceof KeyStore.SecretKeyEntry)) {
				return null;
			}
			SecretKey secretKey = ((KeyStore.SecretKeyEntry) entry).getSecretKey();
			Cipher cipher = Cipher.getInstance(TRANSFORMATION);
			cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
			return cipher.doFinal(ct);
		}

		@Override
		public void deleteKey() {
			try {
				KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
				ks.load(null);
				if (ks.containsAlias(KEY_ALIAS)) {
					ks.deleteEntry(KEY_ALIAS);
				}
			} catch (Exception e) {
				Log.w(TAG, "Failed deleting AndroidKeyStore key: " + e.getMessage());
			}
		}

		private SecretKey getOrCreateSecretKey() throws Exception {
			if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
				throw new IllegalStateException("AndroidKeyStore AES requires API 23+");
			}
			KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
			ks.load(null);
			if (ks.containsAlias(KEY_ALIAS)) {
				KeyStore.Entry existing = ks.getEntry(KEY_ALIAS, null);
				if (existing instanceof KeyStore.SecretKeyEntry) {
					return ((KeyStore.SecretKeyEntry) existing).getSecretKey();
				}
			}
			KeyGenerator keyGen = KeyGenerator.getInstance(
					KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
			KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
					KEY_ALIAS,
					KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
					.setBlockModes(KeyProperties.BLOCK_MODE_GCM)
					.setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
					.setKeySize(256)
					.setRandomizedEncryptionRequired(true)
					.build();
			keyGen.init(spec);
			return keyGen.generateKey();
		}
	}
}
