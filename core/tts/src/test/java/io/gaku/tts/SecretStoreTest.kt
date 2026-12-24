package io.gaku.tts

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecretStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    /** Pure-JVM AES-256-GCM SecretCipher mirroring AndroidKeystoreSecretCipher's wire format. */
    private class JvmAesGcmCipher : SecretCipher {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply {
            init(256, SecureRandom())
        }.generateKey()
        private val rng = SecureRandom()

        override fun encrypt(plaintext: ByteArray): ByteArray {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            val encrypted = cipher.doFinal(plaintext)
            return ByteArray(1 + iv.size + encrypted.size).apply {
                this[0] = iv.size.toByte()
                System.arraycopy(iv, 0, this, 1, iv.size)
                System.arraycopy(encrypted, 0, this, 1 + iv.size, encrypted.size)
            }
        }

        override fun decrypt(ciphertext: ByteArray): ByteArray {
            if (ciphertext.size < 2) throw GeneralSecurityException("Too short")
            val ivLen = ciphertext[0].toInt() and 0xFF
            if (ivLen == 0 || ciphertext.size <= 1 + ivLen) throw GeneralSecurityException("Bad IV")
            val iv = ciphertext.copyOfRange(1, 1 + ivLen)
            val body = ciphertext.copyOfRange(1 + ivLen, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            return cipher.doFinal(body)
        }
    }

    @Test
    fun `encrypts and round-trips Gemini and Cloud TTS API keys without plaintext on disk`() = runTest {
        val storeFile = File(tempFolder.newFolder("ds"), SecretStore.DATASTORE_FILE_NAME)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { storeFile },
        )
        val store = SecretStore(dataStore, JvmAesGcmCipher())

        val geminiSecret = "AIzaSyTest-Helium-Secret-Key-12345"
        val cloudSecret = "AIzaSyTest-CloudTts-Key-67890"

        store.setGeminiApiKey("  $geminiSecret  ")
        store.setGoogleCloudTtsApiKey(cloudSecret)

        assertEquals(geminiSecret, store.getGeminiApiKey())
        assertEquals(geminiSecret, store.geminiApiKeyFlow().first())
        assertEquals(cloudSecret, store.getGoogleCloudTtsApiKey())
        assertTrue(store.hasSecret(SecretStore.KEY_GEMINI_API_KEY))

        // Verify the underlying DataStore file does not contain plaintext API keys
        val rawDiskText = storeFile.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("Plaintext Gemini key must not appear on disk", rawDiskText.contains(geminiSecret))
        assertFalse("Plaintext Cloud key must not appear on disk", rawDiskText.contains(cloudSecret))

        // Clearing via blank value removes the key
        store.setGeminiApiKey("   ")
        assertNull(store.getGeminiApiKey())
        assertFalse(store.hasSecret(SecretStore.KEY_GEMINI_API_KEY))
        assertEquals(cloudSecret, store.getGoogleCloudTtsApiKey())
    }

    @Test
    fun `corrupt ciphertext or rotated key returns null safely instead of crashing`() = runTest {
        val storeFile = File(tempFolder.newFolder("ds2"), SecretStore.DATASTORE_FILE_NAME)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = backgroundScope,
            produceFile = { storeFile },
        )
        val storeWithOldKey = SecretStore(dataStore, JvmAesGcmCipher())
        storeWithOldKey.setGeminiApiKey("secret-value")

        // New cipher with different 256-bit key simulates AndroidKeyStore key invalidation
        val storeWithNewKey = SecretStore(dataStore, JvmAesGcmCipher())
        assertNull(storeWithNewKey.getGeminiApiKey())
        assertNull(storeWithNewKey.geminiApiKeyFlow().first())
    }

    @Test
    fun `AES-GCM uses randomized IV per encryption and exposes backup rules hint`() {
        val cipher = JvmAesGcmCipher()
        val plaintext = "same-secret".toByteArray(Charsets.UTF_8)
        val ct1 = cipher.encrypt(plaintext)
        val ct2 = cipher.encrypt(plaintext)
        assertNotEquals(ct1.toList(), ct2.toList())
        assertEquals("same-secret", cipher.decrypt(ct1).toString(Charsets.UTF_8))
        assertEquals("same-secret", cipher.decrypt(ct2).toString(Charsets.UTF_8))

        assertTrue(SecretStore.BACKUP_RULES_HINT.contains(SecretStore.DATASTORE_FILE_NAME))
    }
}
