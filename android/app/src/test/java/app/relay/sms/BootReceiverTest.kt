package app.relay.sms

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import app.relay.sms.connection.service.GatewayStarter
import app.relay.sms.connection.sync.SyncTrigger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * M4 Task 3: BootReceiver starts the gateway FGS only when a credential is
 * present; a platform refusal (ForegroundServiceStartNotAllowedException —
 * an IllegalStateException) or no credential falls back to an expedited
 * WorkManager sync (BOOT trigger).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BootReceiverTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private class FakeStarter(var error: Throwable? = null) : GatewayStarter {
        var starts: Int = 0
            private set
        var stops: Int = 0
            private set

        override fun startGateway() {
            starts++
            error?.let { throw it }
        }

        override fun stopGateway() {
            stops++
        }
    }

    private class Harness(hasCredential: Boolean, starterError: Throwable? = null) {
        val receiver = BootReceiver()
        val starter = FakeStarter(starterError)
        val expeditedTriggers = mutableListOf<SyncTrigger>()

        init {
            receiver.credentialPresentProvider = { hasCredential }
            receiver.starterProvider = { starter }
            receiver.expeditedEnqueuer = { _, trigger -> expeditedTriggers.add(trigger) }
        }
    }

    @Test
    fun credentialPresent_startsGatewayNoExpedited() = runBlocking {
        val harness = Harness(hasCredential = true)

        harness.receiver.handleBoot(context)

        assertEquals(1, harness.starter.starts)
        assertTrue(harness.expeditedTriggers.isEmpty())
    }

    @Test
    fun starterThrowsFgsNotAllowed_enqueuesExpeditedBoot() = runBlocking {
        val harness = Harness(
            hasCredential = true,
            starterError = ForegroundServiceStartNotAllowedException("refused"),
        )

        harness.receiver.handleBoot(context)

        assertEquals(1, harness.starter.starts)
        assertEquals(listOf(SyncTrigger.BOOT), harness.expeditedTriggers)
    }

    @Test
    fun starterThrowsIllegalState_enqueuesExpeditedBoot() = runBlocking {
        val harness = Harness(hasCredential = true, starterError = IllegalStateException("refused"))

        harness.receiver.handleBoot(context)

        assertEquals(listOf(SyncTrigger.BOOT), harness.expeditedTriggers)
    }

    @Test
    fun noCredential_enqueuesExpeditedBootAndSkipsStarter() = runBlocking {
        val harness = Harness(hasCredential = false)

        harness.receiver.handleBoot(context)

        assertEquals(0, harness.starter.starts)
        assertEquals(listOf(SyncTrigger.BOOT), harness.expeditedTriggers)
    }

    @Test
    fun wrongAction_onReceiveIgnored() {
        val harness = Harness(hasCredential = true)

        harness.receiver.onReceive(context, Intent(Intent.ACTION_AIRPLANE_MODE_CHANGED))

        assertEquals(0, harness.starter.starts)
        assertTrue(harness.expeditedTriggers.isEmpty())
    }
}
