package app.relay.sms.connection.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.relay.sms.core.Sim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Pure-logic tests for the sync package helpers: retry backoff and the
 * heartbeat provider's Android-reading helpers (battery percent, number
 * last-4, payload assembly over seam providers).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncPureTest {

    @Test
    fun backoff_doublesFrom5sAndCapsAt5min() {
        assertEquals(5_000L, retryBackoffMs(attempts = 0))
        assertEquals(10_000L, retryBackoffMs(attempts = 1))
        assertEquals(20_000L, retryBackoffMs(attempts = 2))
        assertEquals(40_000L, retryBackoffMs(attempts = 3))
        assertEquals(300_000L, retryBackoffMs(attempts = 6))
        assertEquals(300_000L, retryBackoffMs(attempts = 100))
        assertEquals(5_000L, retryBackoffMs(attempts = -3))
    }

    @Test
    fun backoff_retryAfterWinsWhenLonger_andCapsAt1h() {
        assertEquals(120_000L, retryBackoffMs(attempts = 0, retryAfterS = 120))
        assertEquals(20_000L, retryBackoffMs(attempts = 2, retryAfterS = 10))
        assertEquals(3_600_000L, retryBackoffMs(attempts = 0, retryAfterS = 7_200))
        assertEquals(5_000L, retryBackoffMs(attempts = 0, retryAfterS = null))
    }

    @Test
    fun batteryPercentFromLevelScale() {
        assertEquals(50, batteryPercentFromLevelScale(level = 50, scale = 100))
        assertEquals(33, batteryPercentFromLevelScale(level = 1, scale = 3))
        assertEquals(0, batteryPercentFromLevelScale(level = 0, scale = 100))
        assertEquals(100, batteryPercentFromLevelScale(level = 100, scale = 100))
        assertNull(batteryPercentFromLevelScale(level = 50, scale = 0))
        assertNull(batteryPercentFromLevelScale(level = -1, scale = 100))
    }

    @Test
    fun last4Digits_extractsLastFourDigitsOrNull() {
        assertEquals("4567", last4Digits("+1 (555) 123-4567"))
        assertEquals("4567", last4Digits("+15551234567"))
        assertEquals("4567", last4Digits("4567"))
        assertNull(last4Digits(null))
        assertNull(last4Digits(""))
        assertNull(last4Digits("12"))
        assertNull(last4Digits("no digits"))
    }

    @Test
    fun androidHeartbeatProvider_assemblesPayloadFromSeams() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sims = listOf(Sim(slot = 1, subId = 9, carrier = "CarrierTwo", numberLast4 = "9999"))
        val provider = AndroidHeartbeatProvider(
            context = context,
            batteryPercentProvider = { null },
            simsProvider = { sims },
            appVersionProvider = { "9.9.9" },
        )

        val payload = provider.build()

        assertEquals(0, payload.battery)
        assertEquals(sims, payload.sims)
        assertEquals("9.9.9", payload.appVersion)
    }

    @Test
    fun androidHeartbeatProvider_clampsBatteryToWireRange() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val provider = AndroidHeartbeatProvider(
            context = context,
            batteryPercentProvider = { 150 },
            simsProvider = { emptyList() },
            appVersionProvider = { "1.0" },
        )

        assertEquals(100, provider.build().battery)
    }
}
