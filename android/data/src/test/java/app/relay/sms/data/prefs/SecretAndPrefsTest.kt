package app.relay.sms.data.prefs

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SecretAndPrefsTest {
    // Robolectric ships no "AndroidKeyStore" JCE provider, so tests inject an
    // in-memory AES key through the SecretStore seam; the production default
    // is the Keystore key (spec asserted separately below).
    private fun testStore(): SecretStore {
        val generator = KeyGenerator.getInstance("AES")
        generator.init(256)
        val key: SecretKey = generator.generateKey()
        return SecretStore { key }
    }

    @Test
    fun secret_sealUnsealRoundTrip() {
        val store = testStore()
        val sealed = store.seal("rt_dev_example_credential")
        assertNotEquals("rt_dev_example_credential", sealed)
        assertEquals("rt_dev_example_credential", store.unseal(sealed))
    }

    @Test
    fun secret_keyGenSpecMatchesFrozenAliasPurposeModesPaddingAndSize() {
        val spec = SecretStore.buildKeyGenSpec()
        assertEquals("relay.device.v1", SecretStore.KEY_ALIAS)
        assertEquals(
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
            spec.purposes,
        )
        assertEquals(
            listOf(android.security.keystore.KeyProperties.BLOCK_MODE_GCM),
            spec.blockModes.toList(),
        )
        assertEquals(
            listOf(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE),
            spec.encryptionPaddings.toList(),
        )
        assertEquals(256, spec.keySize)
    }

    @Test
    fun secret_tamperedAndGarbageBlobsReturnNull() {
        val store = testStore()
        val sealed = store.seal("sensitive")
        // Flip a byte in the ciphertext/tag tail.
        val raw = Base64.decode(sealed, Base64.NO_WRAP)
        raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0x01).toByte()
        val tampered = Base64.encodeToString(raw, Base64.NO_WRAP)
        assertNull(store.unseal(tampered))
        assertNull(store.unseal("not-base64!!!"))
        assertNull(store.unseal(""))
        assertNull(store.unseal(Base64.encodeToString(byteArrayOf(1, 2, 3), Base64.NO_WRAP)))
    }

    @Test
    fun secret_freshIvMakesDistinctBlobs() {
        val store = testStore()
        assertNotEquals(store.seal("same"), store.seal("same"))
    }

    @Before
    fun clearPrefs() = runTest {
        val store = PrefsStore(ApplicationProvider.getApplicationContext<Context>())
        store.setServerUrl(null)
        store.setDeviceId(null)
        store.setCredentialEnc(null)
    }

    @Test
    fun prefs_roundTripAndClear() = runTest {
        val store = PrefsStore(ApplicationProvider.getApplicationContext<Context>())
        assertNull(store.serverUrl.first())
        assertNull(store.deviceId.first())
        assertNull(store.credentialEnc.first())

        store.setServerUrl("https://relay.example.test")
        store.setDeviceId("dev_1")
        store.setCredentialEnc("sealed-blob")

        assertEquals("https://relay.example.test", store.serverUrl.first())
        assertEquals("dev_1", store.deviceId.first())
        assertEquals("sealed-blob", store.credentialEnc.first())

        store.setServerUrl(null)
        assertNull(store.serverUrl.first())
        assertEquals("dev_1", store.deviceId.first())
    }
}
