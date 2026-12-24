package io.gaku.tts

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Symmetric authenticated encryption interface for secrets persisted in [SecretStore].
 *
 * Abstracted so pure JVM unit tests can supply a software JCA AES/GCM implementation without
 * requiring the `AndroidKeyStore` provider.
 */
interface SecretCipher {
    fun encrypt(plaintext: ByteArray): ByteArray
    fun decrypt(ciphertext: ByteArray): ByteArray
}

/**
 * Hardware-backed `AndroidKeyStore` cipher using AES-256-GCM (`AES/GCM/NoPadding`).
 *
 * Wire format of encrypted payload: `[1-byte ivLength][iv bytes][ciphertext + 128-bit GCM auth tag]`.
 */
class AndroidKeystoreSecretCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : SecretCipher {

    private val lock = Any()

    override fun encrypt(plaintext: ByteArray): ByteArray = synchronized(lock) {
        val secretKey = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        require(iv.size in 1..255) { "Unexpected GCM IV length: ${iv.size}" }
        val encrypted = cipher.doFinal(plaintext)
        ByteArray(1 + iv.size + encrypted.size).apply {
            this[0] = iv.size.toByte()
            System.arraycopy(iv, 0, this, 1, iv.size)
            System.arraycopy(encrypted, 0, this, 1 + iv.size, encrypted.size)
        }
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray = synchronized(lock) {
        if (ciphertext.size < 2) {
            throw GeneralSecurityException("Ciphertext payload too short")
        }
        val ivLen = ciphertext[0].toInt() and 0xFF
        if (ivLen == 0 || ciphertext.size <= 1 + ivLen) {
            throw GeneralSecurityException("Malformed IV header in ciphertext payload")
        }
        val iv = ciphertext.copyOfRange(1, 1 + ivLen)
        val body = ciphertext.copyOfRange(1 + ivLen, ciphertext.size)
        val secretKey = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.doFinal(body)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(AES_KEY_BITS)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        const val DEFAULT_KEY_ALIAS = "gaku_secret_store_aes256_gcm_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val AES_KEY_BITS = 256
        private const val GCM_TAG_BITS = 128
    }
}

/**
 * Encrypted API-key storage backed by Jetpack Preferences DataStore + [SecretCipher]
 * (Android Keystore AES-256-GCM in production — replacing deprecated `EncryptedSharedPreferences`).
 *
 * The DataStore file is placed inside `context.noBackupFilesDir` (`datastore/gaku_secrets.preferences_pb`)
 * so Android Auto Backup / device-to-device cloud transfer automatically excludes it.
 *
 * App-level backup rules guidance ([BACKUP_RULES_HINT]):
 * Also exclude `datastore/gaku_secrets.preferences_pb` in `res/xml/backup_rules.xml` and
 * `res/xml/data_extraction_rules.xml` for defense-in-depth.
 */
class SecretStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: SecretCipher,
) {
    /**
     * Retrieves and decrypts the secret stored under [key], or returns `null` if absent or if
     * the stored ciphertext can no longer be decrypted (e.g., keystore reset).
     */
    suspend fun getSecret(key: String): String? {
        val prefKey = stringPreferencesKey(key)
        val encoded = dataStore.data.first()[prefKey] ?: return null
        return decryptEncoded(encoded)
    }

    /**
     * Reactive stream of decrypted secret values for [key]. Emits `null` when unset or undecryptable.
     */
    fun secretFlow(key: String): Flow<String?> {
        val prefKey = stringPreferencesKey(key)
        return dataStore.data.map { prefs ->
            prefs[prefKey]?.let { decryptEncoded(it) }
        }
    }

    /**
     * Encrypts and persists [value] under [key]. If [value] is null or blank, removes [key].
     */
    suspend fun putSecret(key: String, value: String?) {
        val prefKey = stringPreferencesKey(key)
        val trimmed = value?.trim()
        if (trimmed.isNullOrEmpty()) {
            removeSecret(key)
            return
        }
        val encrypted = cipher.encrypt(trimmed.toByteArray(Charsets.UTF_8))
        val encoded = Base64.getEncoder().encodeToString(encrypted)
        dataStore.edit { prefs ->
            prefs[prefKey] = encoded
        }
    }

    suspend fun removeSecret(key: String) {
        val prefKey = stringPreferencesKey(key)
        dataStore.edit { prefs ->
            prefs.remove(prefKey)
        }
    }

    suspend fun hasSecret(key: String): Boolean = !getSecret(key).isNullOrBlank()

    suspend fun clearAll() {
        dataStore.edit { prefs ->
            prefs.clear()
        }
    }

    // Convenience accessors shared by Gemini TTS and Google Helium AI
    suspend fun getGeminiApiKey(): String? = getSecret(KEY_GEMINI_API_KEY)
    suspend fun setGeminiApiKey(apiKey: String?) = putSecret(KEY_GEMINI_API_KEY, apiKey)
    fun geminiApiKeyFlow(): Flow<String?> = secretFlow(KEY_GEMINI_API_KEY)

    // Optional Google Cloud Text-to-Speech API key
    suspend fun getGoogleCloudTtsApiKey(): String? = getSecret(KEY_GOOGLE_CLOUD_TTS_API_KEY)
    suspend fun setGoogleCloudTtsApiKey(apiKey: String?) = putSecret(KEY_GOOGLE_CLOUD_TTS_API_KEY, apiKey)
    fun googleCloudTtsApiKeyFlow(): Flow<String?> = secretFlow(KEY_GOOGLE_CLOUD_TTS_API_KEY)

    private fun decryptEncoded(encoded: String): String? {
        return try {
            val raw = Base64.getDecoder().decode(encoded)
            val plain = cipher.decrypt(raw)
            plain.toString(Charsets.UTF_8).takeIf { it.isNotBlank() }
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    companion object {
        const val KEY_GEMINI_API_KEY = "gemini_api_key"
        const val KEY_GOOGLE_CLOUD_TTS_API_KEY = "google_cloud_tts_api_key"

        /**
         * Stored in `context.noBackupFilesDir/datastore/gaku_secrets.preferences_pb`.
         */
        const val DATASTORE_SUBDIR = "datastore"
        const val DATASTORE_FILE_NAME = "gaku_secrets.preferences_pb"

        /**
         * Reference snippet for app-level `res/xml/backup_rules.xml` & `res/xml/data_extraction_rules.xml`.
         */
        const val BACKUP_RULES_HINT =
            """<!-- Exclude encrypted API key DataStore from cloud backup & device transfer -->
<exclude domain="file" path="datastore/gaku_secrets.preferences_pb" />
<exclude domain="root" path="no_backup/datastore/gaku_secrets.preferences_pb" />"""

        @Volatile
        private var cachedInstance: SecretStore? = null

        /**
         * Returns a process-wide [SecretStore] singleton backed by `noBackupFilesDir` DataStore
         * and [AndroidKeystoreSecretCipher].
         */
        fun getInstance(context: Context): SecretStore {
            cachedInstance?.let { return it }
            return synchronized(this) {
                cachedInstance ?: create(context).also { cachedInstance = it }
            }
        }

        fun create(
            context: Context,
            cipher: SecretCipher = AndroidKeystoreSecretCipher(),
        ): SecretStore {
            val appContext = context.applicationContext
            val storeFile = File(File(appContext.noBackupFilesDir, DATASTORE_SUBDIR), DATASTORE_FILE_NAME)
            val dataStore = PreferenceDataStoreFactory.create(
                produceFile = {
                    storeFile.parentFile?.mkdirs()
                    storeFile
                },
            )
            return SecretStore(dataStore = dataStore, cipher = cipher)
        }
    }
}
