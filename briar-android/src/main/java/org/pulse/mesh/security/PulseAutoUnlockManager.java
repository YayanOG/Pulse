package org.pulse.mesh.security;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.annotation.Nullable;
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

	private final SharedPreferences prefs;
	@Nullable
	private volatile String sessionPassword;

	@Inject
	public PulseAutoUnlockManager(Application app) {
		this.prefs = app.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE);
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

	public boolean hasSessionPassword() {
		String p = sessionPassword;
		return p != null && !p.isEmpty();
	}

	/**
	 * Called whenever the account password is verified during sign-in, account creation,
	 * or password change. Keeps the password in volatile RAM for the active session and
	 * updates the hardware Keystore blob if automatic access is enabled.
	 */
	public void onSessionUnlocked(String password) {
		if (password == null || password.isEmpty()) return;
		this.sessionPassword = password;
		String configured = prefs.getString(PREF_KEY_UNLOCK_MODE, MODE_PASSWORD_REQUIRED);
		if (MODE_AUTO_UNLOCK.equals(configured)) {
			encryptAndStorePassword(password);
		}
	}

	/**
	 * Enables automatic sign-in using the current verified session password.
	 */
	public boolean enableAutoUnlockFromSession() {
		String pwd = this.sessionPassword;
		if (pwd == null || pwd.isEmpty()) {
			return false;
		}
		return enableAutoUnlockWithPassword(pwd);
	}

	public synchronized boolean enableAutoUnlockWithPassword(String password) {
		if (password == null || password.isEmpty()) return false;
		this.sessionPassword = password;
		if (encryptAndStorePassword(password)) {
			prefs.edit().putString(PREF_KEY_UNLOCK_MODE, MODE_AUTO_UNLOCK).apply();
			Log.i(TAG, "Auto-unlock enabled using hardware-backed Android Keystore");
			return true;
		}
		return false;
	}

	/**
	 * Switches to forced-password mode ("Exigir contraseña siempre"), deleting the key
	 * from AndroidKeyStore and erasing the encrypted credential from disk.
	 */
	public synchronized void setForcedPasswordMode() {
		wipeKeystoreAndCiphertext();
		prefs.edit()
				.putString(PREF_KEY_UNLOCK_MODE, MODE_PASSWORD_REQUIRED)
				.remove(KEY_ENCRYPTED_BLOB)
				.apply();
		Log.i(TAG, "Forced password mode enabled; Android Keystore credential wiped");
	}

	/**
	 * Called when the user explicitly taps "Cerrar sesión" or deletes their account:
	 * wipes both the AndroidKeyStore credential and in-memory session password so the
	 * next launch strictly requires entering the password.
	 */
	public synchronized void onManualSignOut() {
		this.sessionPassword = null;
		setForcedPasswordMode();
	}

	@Nullable
	public synchronized String tryDecryptSavedPassword() {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
			return null;
		}
		String mode = prefs.getString(PREF_KEY_UNLOCK_MODE, MODE_PASSWORD_REQUIRED);
		if (!MODE_AUTO_UNLOCK.equals(mode)) {
			return null;
		}
		String blob = prefs.getString(KEY_ENCRYPTED_BLOB, null);
		if (blob == null || !blob.contains(":")) {
			return null;
		}
		try {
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
			byte[] plain = cipher.doFinal(ct);
			String pwd = new String(plain, StandardCharsets.UTF_8);
			this.sessionPassword = pwd;
			return pwd;
		} catch (Exception e) {
			Log.w(TAG, "Failed to decrypt Keystore auto-unlock credential, falling back to password: "
					+ e.getMessage());
			setForcedPasswordMode();
			return null;
		}
	}

	private synchronized boolean encryptAndStorePassword(String password) {
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
			return false;
		}
		try {
			SecretKey secretKey = getOrCreateSecretKey();
			Cipher cipher = Cipher.getInstance(TRANSFORMATION);
			cipher.init(Cipher.ENCRYPT_MODE, secretKey);
			byte[] iv = cipher.getIV();
			byte[] ct = cipher.doFinal(password.getBytes(StandardCharsets.UTF_8));
			String encoded = Base64.encodeToString(iv, Base64.NO_WRAP)
					+ ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
			prefs.edit().putString(KEY_ENCRYPTED_BLOB, encoded).apply();
			return true;
		} catch (Exception e) {
			Log.w(TAG, "AndroidKeyStore encryption error: " + e.getMessage());
			return false;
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

	private void wipeKeystoreAndCiphertext() {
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
}
