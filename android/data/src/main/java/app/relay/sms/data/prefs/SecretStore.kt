package app.relay.sms.data.prefs

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Device-credential seal/unseal with an Android Keystore AES-256-GCM key
 * (alias `relay.device.v1`, non-exportable; blob = base64(iv || ct+tag),
 * no-wrap). The ciphertext lives in DataStore (`credential_enc`); the key
 * never leaves the Keystore.
 *
 * [unseal] returns null on ANY failure (bad base64, truncated blob, GCM tag
 * mismatch, missing key) and never throws into the UI. [seal] may throw if
 * the Keystore is unavailable — callers (pairing flow, M4) surface that.
 *
 * The [keyProvider] seam exists only so JVM/Robolectric tests can supply an
 * in-memory AES key if the platform Keystore is absent; production code
 * always uses [androidKeyStoreKey] via the default constructor.
 */
class SecretStore(
    private val keyProvider: () -> SecretKey = { androidKeyStoreKey() },
) {
    @Volatile
    private var cachedKey: SecretKey? = null

    private fun key(): SecretKey {
        cachedKey?.let { return it }
        return synchronized(this) {
            cachedKey ?: keyProvider().also { cachedKey = it }
        }
    }

    fun seal(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv ?: ByteArray(IV_LENGTH_BYTES)
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
    }

    fun unseal(blob: String?): String? {
        if (blob.isNullOrEmpty()) return null
        return try {
            val raw = Base64.decode(blob, Base64.NO_WRAP)
            if (raw.size <= IV_LENGTH_BYTES) return null
            val iv = raw.copyOfRange(0, IV_LENGTH_BYTES)
            val ciphertext = raw.copyOfRange(IV_LENGTH_BYTES, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        const val KEY_ALIAS: String = "relay.device.v1"
        private const val TRANSFORMATION: String = "AES/GCM/NoPadding"
        private const val IV_LENGTH_BYTES: Int = 12
        private const val GCM_TAG_BITS: Int = 128

        private const val KEYSTORE_PROVIDER: String = "AndroidKeyStore"

        /** The frozen KeyGenParameterSpec (PURPOSE_ENCRYPT|DECRYPT, GCM, no padding, 256-bit). */
        fun buildKeyGenSpec(alias: String = KEY_ALIAS): KeyGenParameterSpec =
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()

        /** Existing Keystore key, or generates it once with the frozen spec. */
        fun androidKeyStoreKey(): SecretKey {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER)
            keyStore.load(null)
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
            generator.init(buildKeyGenSpec())
            return generator.generateKey()
        }
    }
}
