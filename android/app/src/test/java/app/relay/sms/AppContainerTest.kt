package app.relay.sms

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.relay.sms.core.ClaimedMessage
import app.relay.sms.core.SubscriptionRef
import app.relay.sms.core.WireErrorCodes
import app.relay.sms.connection.sync.SyncResult
import app.relay.sms.connection.sync.SyncTrigger
import app.relay.sms.data.prefs.SecretStore
import app.relay.sms.telephony.SendOutcome
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * Real-hook wiring (no stub `{true}`/`{false}`): credential validity comes
 * from the DataStore-sealed credential unsealing non-blank, expiry from
 * `msg.expiresAt < clock.now()`. Robolectric has no AndroidKeyStore, so the
 * container is built with an in-memory-key [SecretStore] override — the same
 * seam production [SecretStore] already exposes for tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppContainerTest {
    private var now: Long = 10_000L

    private fun testSecretStore(): SecretStore {
        val generator = KeyGenerator.getInstance("AES")
        generator.init(256)
        val key: SecretKey = generator.generateKey()
        return SecretStore { key }
    }

    private fun container(): AppContainer = AppContainer(
        context = ApplicationProvider.getApplicationContext<Context>(),
        clock = { now },
        secretStoreOverride = testSecretStore(),
    )

    private fun msg(id: String, expiresAt: Long): ClaimedMessage = ClaimedMessage(
        id = id,
        to = "+15551234567",
        body = "hello",
        subscriptionRef = SubscriptionRef.Slot(0),
        expiresAt = expiresAt,
    )

    @Before
    fun setUp() {
        now = 10_000L
    }

    @After
    fun tearDown() {
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<Context>()
            AppContainer(context).prefsStore.setCredentialEnc(null)
        }
    }

    @Test
    fun realHooks_expiredIffExpiresAtBeforeClock() = runBlocking {
        val container = container()
        val hooks = realSendHooks(container.prefsStore, container.secretStore) { now }

        assertTrue(hooks.isExpired(msg("m1", expiresAt = now - 1)))
        assertFalse(hooks.isExpired(msg("m2", expiresAt = now)))
        assertFalse(hooks.isExpired(msg("m3", expiresAt = now + 1)))
    }

    @Test
    fun realHooks_credentialValidOnlyWhenSealedCredentialUnsealsNonBlank() = runBlocking {
        val container = container()
        val hooks = realSendHooks(container.prefsStore, container.secretStore) { now }

        container.prefsStore.setCredentialEnc(null)
        assertFalse(hooks.isCredentialValid())

        container.prefsStore.setCredentialEnc("not-base64!!!")
        assertFalse(hooks.isCredentialValid())

        container.prefsStore.setCredentialEnc(container.secretStore.seal("   "))
        assertFalse("blank plaintext must not count as a credential", hooks.isCredentialValid())

        container.prefsStore.setCredentialEnc(
            container.secretStore.seal("rt_dev_test_credential"),
        )
        assertTrue(hooks.isCredentialValid())
    }

    @Test
    fun expiredMessageWithRealHooks_abortedLocalNoRadio() = runBlocking {
        val container = container()
        container.prefsStore.setCredentialEnc(
            container.secretStore.seal("rt_dev_test_credential"),
        )
        val expired = msg("msg_app_expired", expiresAt = now - 1)

        val outcome = container.smsSender.send(expired)

        assertEquals(SendOutcome.ExpiredAborted, outcome)
        val rows = container.uplinkQueueRepository.forMessage(expired.id)
        assertEquals(1, rows.size)
        assertTrue(rows.single().payloadJson.contains(WireErrorCodes.ABORTED_LOCAL))
    }

    @Test
    fun syncEngine_lazySingletonAndUnpairedSyncFailsCleanly() = runBlocking {
        val container = container()
        container.prefsStore.setServerUrl(null)
        container.prefsStore.setCredentialEnc(null)
        container.prefsStore.setDeviceId(null)

        val engine = container.syncEngine
        assertSame(engine, container.syncEngine)

        // No server URL configured: typed failure, never a crash, and the
        // unpaired run must not wipe anything (there is nothing to wipe).
        val result = engine.syncNow(SyncTrigger.MANUAL)
        assertTrue(result is SyncResult.Failed)
    }

    @Test
    fun revokedState_markAndClear() {
        val container = container()

        assertFalse(container.revokedState.value)
        container.markRevoked()
        assertTrue(container.revokedState.value)
        container.clearRevoked()
        assertFalse(container.revokedState.value)
    }

    @Test
    fun cachedProviders_reflectPrefsAfterLoad() {
        val container = container()
        runBlocking {
            container.prefsStore.setServerUrl("https://relay.example")
            container.prefsStore.setCredentialEnc(container.secretStore.seal("rt_dev_test_credential"))
        }

        // Cached StateFlow providers populate asynchronously in appScope;
        // poll briefly (no runBlocking on the provider path once loaded).
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (container.currentServerUrl() == "https://relay.example" &&
                container.currentCredential() == "rt_dev_test_credential"
            ) {
                return
            }
            Thread.sleep(50)
        }
        assertEquals("https://relay.example", container.currentServerUrl())
        assertEquals("rt_dev_test_credential", container.currentCredential())
    }

    @Test
    fun formatLogLine_extractsCodeFieldSingleLineSanitized() {
        assertEquals(
            """{"unit":"relay","code":"server_5xx"}""",
            formatLogLine("heartbeat_failed code=server_5xx"),
        )
        assertEquals(
            """{"unit":"relay","code":"credential_revoked"}""",
            formatLogLine("credential_revoked"),
        )
        // Newlines/quotes in the raw message can never break the line.
        val evil = formatLogLine("x code=ok\"\n{\"injected\":1}")
        assertTrue(evil.none { it == '\n' })
        assertEquals("only the unit/code field quotes remain", 8, evil.count { it == '"' })
        assertTrue(evil.startsWith("""{"unit":"relay","code":""""))
        assertTrue(evil.endsWith("\"}"))
    }

    @Test
    fun onCredentialRevoked_clearsPrefsMarksRevokedIdempotent() = runBlocking {
        val container = container()
        container.prefsStore.setCredentialEnc(container.secretStore.seal("rt_dev_test_credential"))
        container.prefsStore.setDeviceId("dev_1")

        container.onCredentialRevoked()
        assertTrue(container.revokedState.value)
        assertEquals(null, container.prefsStore.credentialEnc.first())
        assertEquals(null, container.prefsStore.deviceId.first())

        // Second call: idempotent no-op (still revoked, prefs still clear).
        container.onCredentialRevoked()
        assertTrue(container.revokedState.value)
        assertEquals(null, container.prefsStore.credentialEnc.first())
    }

    @Test
    fun missingCredentialWithRealHooks_droppedSilently() = runBlocking {
        val container = container()
        container.prefsStore.setCredentialEnc(null)
        val fresh = msg("msg_app_nocred", expiresAt = now + 60_000L)

        val outcome = container.smsSender.send(fresh)

        assertEquals(SendOutcome.DroppedCredential, outcome)
        assertTrue(container.uplinkQueueRepository.forMessage(fresh.id).isEmpty())
    }
}
