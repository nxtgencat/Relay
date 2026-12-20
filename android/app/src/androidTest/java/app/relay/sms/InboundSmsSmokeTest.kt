package app.relay.sms

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.relay.sms.core.InboundPayload
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented smoke (M3 Task 5c): an SMS injected through the emulator
 * console (`adb emu sms send +15551234567 "relay-smoke-body"`, done by
 * scripts/ci.sh before this test runs — the app cannot send itself a
 * protected SMS_RECEIVED broadcast) must land as an inbound_queue row.
 *
 * This test runs in the app process and polls the SAME production database
 * (RelayApplication's AppContainer) that SmsReceivedReceiver writes, so a
 * row appearing here proves the manifest receiver + parser + Room enqueue
 * path end-to-end on device. ci.sh runs `pm clear` before injecting, so a
 * matching row cannot be stale leftovers from a previous run.
 */
@RunWith(AndroidJUnit4::class)
class InboundSmsSmokeTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test(timeout = 90_000)
    fun injectedSms_landsInInboundQueueWithHexDedupeKey() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = (context as RelayApplication).container.inboundQueueRepository

        var payload: InboundPayload? = null
        val deadlineNanos = System.nanoTime() + POLL_TIMEOUT_MS * 1_000_000L
        while (payload == null && System.nanoTime() < deadlineNanos) {
            val rows = repo.due(Long.MAX_VALUE, MAX_ROWS)
            for (row in rows) {
                val parsed = runCatching {
                    json.decodeFromString<InboundPayload>(row.payloadJson)
                }.getOrNull()
                if (parsed != null && parsed.body == SMOKE_BODY) {
                    payload = parsed
                    break
                }
            }
            if (payload == null) delay(POLL_INTERVAL_MS)
        }
        if (payload == null) {
            throw AssertionError(
                "no inbound_queue row with body=$SMOKE_BODY appeared within ${POLL_TIMEOUT_MS}ms",
            )
        }

        assertTrue(
            "dedupe_key must be 64 lowercase hex chars, was: ${payload.dedupeKey}",
            DEDUPE_KEY_REGEX.matches(payload.dedupeKey),
        )
        assertTrue(
            "originating address must be the injected number, was: ${payload.from}",
            payload.from.contains("5551234567"),
        )
    }

    companion object {
        const val SMOKE_BODY: String = "relay-smoke-body"
        private const val POLL_TIMEOUT_MS: Long = 30_000L
        private const val POLL_INTERVAL_MS: Long = 500L
        private const val MAX_ROWS: Int = 1000
        private val DEDUPE_KEY_REGEX = Regex("[0-9a-f]{64}")
    }
}
