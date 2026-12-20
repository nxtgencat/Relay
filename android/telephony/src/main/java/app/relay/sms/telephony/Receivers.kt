package app.relay.sms.telephony

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json

/**
 * Parses the per-part callback data URIs built by [SmsSender]:
 * `relay://sent/<msgId>/<part>/<partCount>` and
 * `relay://delivery/<msgId>/<part>/<partCount>`. The trailing part-count
 * segment was added in Task 4 (per-part callbacks need a truthful
 * `part_count` process-death-safely); the legacy two-segment form is still
 * accepted and derives a lower-bound count.
 */
object CallbackUri {
    data class Ref(val messageId: String, val part: Int, val partCount: Int)

    fun parse(data: Uri?, expectedHost: String): Ref? {
        if (data == null || data.host != expectedHost) return null
        val segments = data.pathSegments
        if (segments.size < 2) return null
        val messageId = segments[0]
        if (messageId.isBlank()) return null
        val part = segments[1].toIntOrNull() ?: return null
        if (part < 0) return null
        val declared = segments.getOrNull(2)?.toIntOrNull()
        val partCount = if (declared != null && declared > part) declared else maxOf(1, part + 1)
        return Ref(messageId = messageId, part = part, partCount = partCount)
    }
}

/** Log codes only — bodies, numbers and tokens are never logged (wire freeze). */
private const val RX_TAG = "RelayRx"

/**
 * The ONE app-wide receiver scope (lazy, process-lifetime): broadcasts are
 * short-lived receiver instances, so a per-broadcast scope would leak a new
 * SupervisorJob per SMS/callback. All receivers launch persist work here.
 */
private val sharedReceiverScope: CoroutineScope by lazy {
    CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, _ ->
                Log.e(RX_TAG, "receiver coroutine failed code=RECEIVER_SCOPE_FAILED")
            },
    )
}

/** Default receiver scope: the shared app-wide instance above. */
internal fun defaultReceiverScope(): CoroutineScope = sharedReceiverScope

/**
 * Inbound SMS receiver (manifest: exported=true guarded by the
 * `BROADCAST_SMS` permission, action `SMS_RECEIVED`).
 *
 * `goAsync()` + a supervised coroutine with an 8s budget (wire freeze);
 * the Room insert via `InboundQueueRepository` completes BEFORE the
 * pending result finishes. Parsing/dedupe live in [InboundParser];
 * persistence failures are logged by code and swallowed — a receiver must
 * never crash the process. [scopeFactory]/[servicesProvider]/[extractor]
 * are test seams (Robolectric cannot build real SMS PDUs, so tests inject
 * extracted parts through [extractor] or call [handleInbound] directly).
 */
class SmsReceivedReceiver : BroadcastReceiver() {

    /** Framework-independent extraction of one inbound broadcast. */
    data class ExtractedInbound(
        val parts: List<InboundParser.Part>,
        val subscriptionIndex: Int,
        val timestampMillis: Long,
    )

    internal var scopeFactory: () -> CoroutineScope = { defaultReceiverScope() }

    internal var servicesProvider: () -> ReceiverServices? = { ReceiverServicesHolder.services }

    internal var extractor: (Intent) -> ExtractedInbound? = { intent -> defaultExtract(intent) }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent == null || intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val pending = try {
            goAsync()
        } catch (t: Throwable) {
            Log.e(RX_TAG, "inbound goAsync failed code=INBOUND_GOASYNC_FAILED")
            null
        }
        scopeFactory().launch {
            try {
                withTimeout(INBOUND_BUDGET_MS) {
                    val extracted = extractor(intent)
                    if (extracted == null) {
                        Log.w(RX_TAG, "inbound broadcast without PDUs dropped code=INBOUND_NO_PDUS")
                    } else {
                        handleInbound(
                            parts = extracted.parts,
                            subscriptionIndex = extracted.subscriptionIndex,
                            timestampMillis = extracted.timestampMillis,
                        )
                    }
                }
            } catch (e: CancellationException) {
                Log.e(RX_TAG, "inbound persist timed out code=INBOUND_TIMEOUT")
                throw e
            } catch (t: Throwable) {
                Log.e(RX_TAG, "inbound persist failed code=INBOUND_PERSIST_FAILED")
            } finally {
                pending?.finish()
            }
        }
    }

    /** Parses + persists one inbound SMS; duplicate broadcasts collapse via the dedupe key. */
    internal suspend fun handleInbound(
        parts: List<InboundParser.Part>,
        subscriptionIndex: Int,
        timestampMillis: Long,
    ) {
        val services = servicesProvider()
        if (services == null) {
            Log.e(RX_TAG, "inbound services unavailable code=INBOUND_NO_SERVICES")
            return
        }
        val payload = InboundParser.parse(parts, subscriptionIndex, timestampMillis)
        if (payload == null) {
            Log.w(RX_TAG, "inbound unparseable dropped code=INBOUND_UNPARSEABLE")
            return
        }
        val payloadJson = json.encodeToString(payload)
        services.inboundQueueRepository.enqueue(payload.dedupeKey, payloadJson)
    }

    private val json = Json { encodeDefaults = true }

    companion object {
        const val INBOUND_BUDGET_MS: Long = 8_000L

        private fun defaultExtract(intent: Intent): ExtractedInbound? = try {
            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
            if (messages.isNullOrEmpty()) {
                null
            } else {
                ExtractedInbound(
                    parts = messages.map { message ->
                        InboundParser.Part(message.originatingAddress, message.messageBody)
                    },
                    subscriptionIndex = intent.getIntExtra(
                        SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, -1,
                    ),
                    // Carrier timestamp of the (first-part) message. The wire
                    // freeze names Telephony.Sms.Intents.getTimestampMillis;
                    // SDK 37's stub exposes only getMessagesFromIntent there,
                    // so the equivalent SmsMessage timestamp is used.
                    timestampMillis = try {
                        messages.first().timestampMillis
                    } catch (t: Throwable) {
                        0L
                    },
                )
            }
        } catch (t: Throwable) {
            null
        }
    }
}

/**
 * Per-part sent-result receiver (exported=false, explicit PendingIntents
 * from [SmsSender]). Reads the callback `resultCode` + msgId/part from the
 * `relay://sent/...` data URI and routes through
 * [SmsSender.onSentResultPart] (marker reset / pause logic lives there);
 * the uplink row is durable Room state — process death between radio and
 * callback is safe. Unparseable intents are logged by code and dropped.
 */
class SentResultReceiver : BroadcastReceiver() {

    internal var scopeFactory: () -> CoroutineScope = { defaultReceiverScope() }

    internal var servicesProvider: () -> ReceiverServices? = { ReceiverServicesHolder.services }

    /** Test seam: production reads the broadcast [resultCode]; Robolectric cannot set it externally. */
    internal var resultCodeProvider: () -> Int = { resultCode }

    /** Persist budget (wire freeze: 8s, as inbound); overridable only by tests. */
    internal var callbackBudgetMs: Long = CALLBACK_BUDGET_MS

    /** Test seam for the persist step (timeout tests make it hang). */
    internal var sentHandler: suspend (String, Int, Int, Int) -> Unit = { messageId, part, partCount, resultCode ->
        val sender = servicesProvider()?.smsSender
        if (sender == null) {
            Log.e(RX_TAG, "sent callback services unavailable code=SENT_NO_SENDER")
        } else {
            sender.onSentResultPart(messageId, part, partCount, resultCode)
        }
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        val pending = try {
            goAsync()
        } catch (t: Throwable) {
            Log.e(RX_TAG, "sent callback goAsync failed code=SENT_GOASYNC_FAILED")
            null
        }
        scopeFactory().launch {
            try {
                withTimeout(callbackBudgetMs) {
                    val ref = CallbackUri.parse(intent?.data, HOST)
                    if (ref == null) {
                        Log.w(RX_TAG, "sent callback unparseable dropped code=SENT_CALLBACK_UNPARSEABLE")
                    } else {
                        handleSent(ref.messageId, ref.part, ref.partCount, resultCodeProvider())
                    }
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(RX_TAG, "sent callback persist timed out code=SENT_TIMEOUT")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(RX_TAG, "sent callback failed code=SENT_CALLBACK_FAILED")
            } finally {
                pending?.finish()
            }
        }
    }

    internal suspend fun handleSent(messageId: String, part: Int, partCount: Int, resultCode: Int) {
        sentHandler(messageId, part, partCount, resultCode)
    }

    companion object {
        const val HOST: String = "sent"
        const val CALLBACK_BUDGET_MS: Long = 8_000L
    }
}

/**
 * Per-part delivery-result receiver (exported=false, explicit
 * PendingIntents from [SmsSender]). `RESULT_OK` records a delivered part;
 * `RESULT_CANCELED` is IGNORED entirely (Round-3 freeze — no row, the
 * delivered dimension stays incomplete); any other result code records a
 * failed part mapped from the `errorCode` int extra when present, else
 * terminal `RADIO_UNKNOWN`. The `pdu` extra is never consulted (it may be
 * absent on some OEMs).
 */
class DeliveryResultReceiver : BroadcastReceiver() {

    internal var scopeFactory: () -> CoroutineScope = { defaultReceiverScope() }

    internal var servicesProvider: () -> ReceiverServices? = { ReceiverServicesHolder.services }

    /** Test seam: production reads the broadcast [resultCode]; Robolectric cannot set it externally. */
    internal var resultCodeProvider: () -> Int = { resultCode }

    /** Persist budget (wire freeze: 8s, as inbound); overridable only by tests. */
    internal var callbackBudgetMs: Long = CALLBACK_BUDGET_MS

    /** Test seam for the persist step (timeout tests make it hang). */
    internal var deliveryHandler:
        suspend (String, Int, Int, Int, Int?) -> Unit =
        { messageId, part, partCount, resultCode, errorCode ->
            val sender = servicesProvider()?.smsSender
            if (sender == null) {
                Log.e(RX_TAG, "delivery callback services unavailable code=DELIVERY_NO_SENDER")
            } else {
                sender.onDeliveryResultPart(messageId, part, partCount, resultCode, errorCode)
            }
        }

    override fun onReceive(context: Context?, intent: Intent?) {
        val pending = try {
            goAsync()
        } catch (t: Throwable) {
            Log.e(RX_TAG, "delivery callback goAsync failed code=DELIVERY_GOASYNC_FAILED")
            null
        }
        scopeFactory().launch {
            try {
                withTimeout(callbackBudgetMs) {
                    val ref = CallbackUri.parse(intent?.data, HOST)
                    if (ref == null) {
                        Log.w(RX_TAG, "delivery callback unparseable dropped code=DELIVERY_CALLBACK_UNPARSEABLE")
                    } else {
                        // RESULT_CANCELED gating lives in handleDelivery.
                        val code = resultCodeProvider()
                        val errorCode: Int? = try {
                            if (intent != null && intent.hasExtra(EXTRA_ERROR_CODE)) {
                                intent.getIntExtra(EXTRA_ERROR_CODE, 0)
                            } else {
                                null
                            }
                        } catch (t: Throwable) {
                            null
                        }
                        handleDelivery(ref.messageId, ref.part, ref.partCount, code, errorCode)
                    }
                }
            } catch (e: TimeoutCancellationException) {
                Log.e(RX_TAG, "delivery callback persist timed out code=DELIVERY_TIMEOUT")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.e(RX_TAG, "delivery callback failed code=DELIVERY_CALLBACK_FAILED")
            } finally {
                pending?.finish()
            }
        }
    }

    internal suspend fun handleDelivery(
        messageId: String,
        part: Int,
        partCount: Int,
        resultCode: Int,
        errorCode: Int?,
    ) {
        if (resultCode == Activity.RESULT_CANCELED) {
            // Round-3 freeze: ignored entirely — no row, dimension incomplete.
            Log.i(RX_TAG, "delivery canceled ignored code=DELIVERY_CANCELED_IGNORED")
            return
        }
        deliveryHandler(messageId, part, partCount, resultCode, errorCode)
    }

    companion object {
        const val HOST: String = "delivery"
        const val EXTRA_ERROR_CODE: String = "errorCode"
        const val CALLBACK_BUDGET_MS: Long = 8_000L
    }
}

/**
 * Minimal boot receiver (M4 owns the real foreground-service restart):
 * registered for `BOOT_COMPLETED` only (wire freeze), exported=true;
 * it only logs that a boot broadcast arrived.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        Log.i(RX_TAG, "boot broadcast received code=BOOT_RECEIVED")
    }
}
