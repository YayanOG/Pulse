package org.pulse.mesh.security;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyPermanentlyInvalidatedException;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.nio.charset.StandardCharsets;
import java.security.ProviderException;

import javax.annotation.Nullable;
import javax.crypto.AEADBadTagException;

import androidx.test.core.app.ApplicationProvider;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class PulseAutoUnlockManagerTest {

	private SharedPreferences prefs;

	private static final class FakeCryptoBackend implements PulseAutoUnlockManager.CryptoBackend {
		@Nullable
		Exception nextDecryptFailure = null;
		boolean keyDeleted = false;
		@Nullable
		byte[] lastEncryptedBytes = null;

		@Override
		public String encrypt(byte[] plainBytes) {
			lastEncryptedBytes = plainBytes.clone();
			return "iv:" + new String(plainBytes, StandardCharsets.UTF_8);
		}

		@Override
		public byte[] decrypt(String blob) throws Exception {
			if (nextDecryptFailure != null) {
				throw nextDecryptFailure;
			}
			int sep = blob.indexOf(':');
			return blob.substring(sep + 1).getBytes(StandardCharsets.UTF_8);
		}

		@Override
		public void deleteKey() {
			keyDeleted = true;
		}
	}

	@Before
	public void setUp() {
		Context ctx = ApplicationProvider.getApplicationContext();
		prefs = ctx.getSharedPreferences("test_auto_unlock_prefs", Context.MODE_PRIVATE);
		prefs.edit().clear().commit();
	}

	@Test
	public void testTransientProviderExceptionDoesNotWipeKeystoreOrPrefs() {
		FakeCryptoBackend backend = new FakeCryptoBackend();
		PulseAutoUnlockManager mgr = new PulseAutoUnlockManager(null, prefs, backend);

		assertTrue(mgr.enableAutoUnlockWithPassword("secret-pass-123"));
		assertTrue(mgr.isAutoUnlockEnabled());
		// Password buffer must not be retained after enabling auto-unlock
		assertFalse(mgr.hasSessionPassword());

		// Simulate transient Keymaster/TrustZone error on reboot
		backend.nextDecryptFailure = new ProviderException("Keystore temporarily locked");
		assertNull(mgr.tryDecryptSavedPassword());

		// Key and auto-unlock setting MUST remain intact
		assertFalse(backend.keyDeleted);
		assertTrue(mgr.isAutoUnlockEnabled());

		// Recovery on subsequent attempt succeeds
		backend.nextDecryptFailure = null;
		assertEquals("secret-pass-123", mgr.tryDecryptSavedPassword());
	}

	@Test
	public void testAeadBadTagExceptionResetsToForcedPasswordMode() {
		FakeCryptoBackend backend = new FakeCryptoBackend();
		PulseAutoUnlockManager mgr = new PulseAutoUnlockManager(null, prefs, backend);

		assertTrue(mgr.enableAutoUnlockWithPassword("secret-pass-456"));
		backend.nextDecryptFailure = new AEADBadTagException("Tag mismatch");

		assertNull(mgr.tryDecryptSavedPassword());
		assertTrue(backend.keyDeleted);
		assertFalse(mgr.isAutoUnlockEnabled());
		assertEquals(PulseAutoUnlockManager.MODE_PASSWORD_REQUIRED, mgr.getUnlockMode());
	}

	@Test
	public void testKeyPermanentlyInvalidatedResetsToForcedPasswordMode() {
		FakeCryptoBackend backend = new FakeCryptoBackend();
		PulseAutoUnlockManager mgr = new PulseAutoUnlockManager(null, prefs, backend);

		assertTrue(mgr.enableAutoUnlockWithPassword("secret-pass-789"));
		backend.nextDecryptFailure = new KeyPermanentlyInvalidatedException("Biometric changed");

		assertNull(mgr.tryDecryptSavedPassword());
		assertTrue(backend.keyDeleted);
		assertFalse(mgr.isAutoUnlockEnabled());
	}

	@Test
	public void testSessionPasswordBufferIsClearedAfterEnablingAutoUnlock() {
		FakeCryptoBackend backend = new FakeCryptoBackend();
		PulseAutoUnlockManager mgr = new PulseAutoUnlockManager(null, prefs, backend);

		mgr.onSessionUnlocked("session-secret");
		assertTrue(mgr.hasSessionPassword());

		assertTrue(mgr.enableAutoUnlockFromSession());
		assertFalse(mgr.hasSessionPassword());
		assertFalse(mgr.enableAutoUnlockFromSession());
	}
}
