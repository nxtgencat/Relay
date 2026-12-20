package app.relay.sms.connection.sync

import app.relay.sms.connection.net.ApiError
import app.relay.sms.connection.net.RelayApi
import app.relay.sms.core.InboundPayload
import app.relay.sms.core.WireJson
import app.relay.sms.data.db.InboundQueueRepository
import kotlinx.coroutines.CancellationException

/** Outcome of one inbound upload pass. */
data class InboundUploadResult(
    /** Number of inbound rows acked with a 2xx this pass. */
    val uploaded: Int,
    /** First non-401 failure code seen this pass, or null when clean. */
    val failureCode: String?,
)

/**
 * Drains due `DBR.inbound_queue` rows (in `(next_at, rowid)` order,
 * limit 50) to `API.device-inbound`, posting each stored
 * [InboundPayload] verbatim. A 2xx (201 fresh or 200 `deduplicated`
 * replay) deletes the row — the dedupe key makes replays safe, so the
 * phone never needs to distinguish them. A 401 is rethrown for the
 * engine's credential-wipe path; any other failure bumps
 * attempts/`next_at` via [retryBackoffMs] and the pass continues.
 * Undecodable rows are bumped and logged, never silently dropped.
 */
class InboundUploader(
    private val api: RelayApi,
    private val inboundQueueRepository: InboundQueueRepository,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val logger: (String) -> Unit = {},
    private val limit: Int = DEFAULT_LIMIT,
) {
    suspend fun upload(): InboundUploadResult {
        val now = clock()
        val rows = inboundQueueRepository.due(now = now, limit = limit)
        var uploaded = 0
        var failureCode: String? = null

        for (row in rows) {
            val payload = runCatching {
                WireJson.json.decodeFromString<InboundPayload>(row.payloadJson)
            }.getOrNull()
            if (payload == null) {
                logger("inbound_payload_undecodable")
                inboundQueueRepository.bump(
                    row.dedupeKey,
                    nextAt = now + retryBackoffMs(row.attempts),
                )
                if (failureCode == null) failureCode = "inbound_payload_undecodable"
                continue
            }
            try {
                api.uploadInbound(payload)
                inboundQueueRepository.delete(row.dedupeKey)
                uploaded++
            } catch (e: ApiError.Unauthorized401) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isDeadLetterError(e)) {
                    // Poison rows (400/404): delete + log, no bump-retry.
                    inboundQueueRepository.delete(row.dedupeKey)
                    logger("inbound_dead_letter code=${errorCodeOf(e)}")
                    continue
                }
                inboundQueueRepository.bump(
                    row.dedupeKey,
                    nextAt = now + retryBackoffMs(row.attempts, retryAfterSOf(e)),
                )
                if (failureCode == null) failureCode = errorCodeOf(e)
                logger("inbound_upload_failed code=${errorCodeOf(e)}")
            }
        }

        return InboundUploadResult(uploaded = uploaded, failureCode = failureCode)
    }

    private companion object {
        const val DEFAULT_LIMIT: Int = 50
    }
}
