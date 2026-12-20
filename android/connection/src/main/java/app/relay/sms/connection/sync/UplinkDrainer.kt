package app.relay.sms.connection.sync

import app.relay.sms.connection.net.ApiError
import app.relay.sms.connection.net.RelayApi
import app.relay.sms.core.ReportDimensions
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.ReportPart
import app.relay.sms.core.WireJson
import app.relay.sms.data.db.UplinkQueueEntity
import app.relay.sms.data.db.UplinkQueueRepository
import kotlinx.coroutines.CancellationException

/** Outcome of one uplink drain pass. */
data class UplinkDrainResult(
    /** Number of (message, event) reports acked with a 2xx this pass. */
    val reported: Int,
    /** First non-401 failure code seen this pass, or null when clean. */
    val failureCode: String?,
)

/**
 * Drains due `DBR.uplink_queue` rows (in `(next_at, id)` order, limit 50)
 * to `API.device-report`.
 *
 * Row -> wire mapping (M3 queues one row per part for the per-part
 * callbacks and one aggregated row for the all-parts paths; the server
 * report is one event per call, so rows are grouped by
 * `(message_id, event)` in first-seen due order and their parts merged
 * first-wins per index — the server's duplicate rule):
 * - `radio_started` rows -> event `radio_started`, parts empty (queued by
 *   [ClaimDispatcher] after the radio accepts; nobody in `:telephony`
 *   writes this kind).
 * - `sent` rows -> event `sent` (sent-dimension `"ok"` parts).
 * - `delivered` rows -> event `delivered` (delivered-dimension parts).
 * - `failed` rows -> event `failed` with the per-index failure codes
 *   (sync exceptions, NO_SIM/ABORTED_LOCAL pre-radio reports, sent
 *   callback failures). The server maps `failed` onto the sent dimension
 *   (`domainEventFromReport`).
 * - delivery-origin `failed` rows (stored `dimension=delivered`, see
 *   [ReportDimensions.wireEvent]) -> event `delivered` with the error
 *   results, grouped with any `delivered` ok rows for the message. The
 *   server fails a terminal error in the delivered dimension; forwarding
 *   these as `failed` would land them on the sent dimension, where an
 *   already-ok sent part first-wins drops the error and the message
 *   sticks at `sent`.
 * - `duplicate_skip` rows -> event `duplicate_skip`, parts empty.
 *
 * `part_count` is the max over the group's rows (and at least
 * maxIndex+1); `at` is the max row timestamp. A 2xx ack-deletes exactly
 * the group's rows. A 401 is rethrown for the engine's credential-wipe
 * path (rows stay queued). Any other failure bumps every row in the
 * group (attempts+1, `next_at` via [retryBackoffMs]) and the drain
 * continues with the next group. Undecodable / id-less rows are bumped
 * and logged, never silently dropped.
 */
class UplinkDrainer(
    private val api: RelayApi,
    private val uplinkQueueRepository: UplinkQueueRepository,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val logger: (String) -> Unit = {},
    private val limit: Int = DEFAULT_LIMIT,
) {
    suspend fun drain(): UplinkDrainResult {
        val now = clock()
        val rows = uplinkQueueRepository.due(now = now, limit = limit)
        if (rows.isEmpty()) return UplinkDrainResult(reported = 0, failureCode = null)

        var reported = 0
        var failureCode: String? = null

        // Group decoded rows by (messageId, event), preserving due order.
        val groups = LinkedHashMap<Pair<String, String>, MutableList<Pair<UplinkQueueEntity, ReportPayload>>>()
        for (row in rows) {
            val payload = decode(row)
            if (payload == null || payload.messageId.isBlank() || payload.event.isBlank()) {
                logger("uplink_payload_undecodable id=${row.id}")
                uplinkQueueRepository.bump(row.id, nextAt = now + retryBackoffMs(row.attempts))
                if (failureCode == null) failureCode = "uplink_payload_undecodable"
                continue
            }
            val key = payload.messageId to ReportDimensions.wireEvent(payload)
            groups.getOrPut(key) { mutableListOf() } += row to payload
        }

        for ((key, group) in groups) {
            val (messageId, wireEvent) = key
            val merged = merge(group.map { it.second }, wireEvent)
            try {
                api.report(messageId, merged)
                uplinkQueueRepository.ack(group.map { it.first.id })
                reported++
            } catch (e: ApiError.Unauthorized401) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isDeadLetterError(e)) {
                    // Poison rows (400/404): delete + log, no bump-retry.
                    uplinkQueueRepository.ack(group.map { it.first.id })
                    logger("uplink_dead_letter code=${errorCodeOf(e)}")
                    continue
                }
                val backoff = retryBackoffMs(
                    attempts = group.maxOf { it.first.attempts },
                    retryAfterS = retryAfterSOf(e),
                )
                for ((row, _) in group) {
                    uplinkQueueRepository.bump(row.id, nextAt = now + backoff)
                }
                if (failureCode == null) failureCode = errorCodeOf(e)
                logger("uplink_report_failed code=${errorCodeOf(e)}")
            }
        }

        return UplinkDrainResult(reported = reported, failureCode = failureCode)
    }

    private fun decode(row: UplinkQueueEntity): ReportPayload? =
        runCatching { WireJson.json.decodeFromString<ReportPayload>(row.payloadJson) }.getOrNull()

    /** First-wins part merge (server duplicate rule), partCount/at as maxima. */
    private fun merge(payloads: List<ReportPayload>, wireEvent: String): ReportPayload {
        val first = payloads.first()
        val byIndex = LinkedHashMap<Int, String>()
        for (payload in payloads) {
            for (part in payload.parts) {
                byIndex.putIfAbsent(part.index, part.result)
            }
        }
        val maxIndex = byIndex.keys.maxOrNull() ?: -1
        val partCount = maxOf(payloads.maxOf { it.partCount }, maxIndex + 1, 1)
        return ReportPayload(
            messageId = first.messageId,
            event = wireEvent,
            partCount = partCount,
            parts = byIndex.entries.sortedBy { it.key }.map { (index, result) ->
                ReportPart(index = index, result = result)
            },
            at = payloads.maxOf { it.at },
            dimension = when (wireEvent) {
                ReportDimensions.SENT -> ReportDimensions.SENT
                ReportDimensions.DELIVERED -> ReportDimensions.DELIVERED
                else -> first.dimension
            },
        )
    }

    private companion object {
        const val DEFAULT_LIMIT: Int = 50
    }
}
