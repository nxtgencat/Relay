package app.relay.sms

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.relay.sms.data.prefs.SecretStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented smoke (M3 Task 5): SecretStore against the REAL Android
 * Keystore on device (default constructor — no in-memory seam). This closes
 * the Robolectric caveat from Task 2, where tests inject an AES key because
 * Robolectric ships no AndroidKeyStore provider: seal/unseal roundtrip and
 * tamper -> null are now proven on a real Keystore.
 */
@RunWith(AndroidJUnit4::class)
class SecretStoreDeviceTest {

    @Test
    fun realKeystore_sealUnsealRoundTrip() {
        val store = SecretStore()
        val sealed = store.seal("rt_dev_device_credential")
        assertNotEquals("rt_dev_device_credential", sealed)
        assertEquals("rt_dev_device_credential", store.unseal(sealed))
    }

    @Test
    fun realKeystore_tamperedBlobReturnsNull() {
        val store = SecretStore()
        val sealed = store.seal("sensitive-device-secret")
        val raw = Base64.decode(sealed, Base64.NO_WRAP)
        raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0x01).toByte()
        val tampered = Base64.encodeToString(raw, Base64.NO_WRAP)
        assertNull(store.unseal(tampered))
        assertNull(store.unseal("not-base64!!!"))
        assertNull(store.unseal(""))
    }

    @Test
    fun realKeystore_freshIvMakesDistinctBlobs() {
        val store = SecretStore()
        assertNotEquals(store.seal("same"), store.seal("same"))
    }
}
