package app.relay.sms.ui.log

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.relay.sms.core.ReportPayload
import app.relay.sms.core.WireJson
import app.relay.sms.data.db.InboundQueueEntity
import app.relay.sms.data.db.OutboxEntity
import app.relay.sms.data.db.UplinkQueueEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class LogSection { OUTBOX, INBOUND, UPLINK }

/**
 * One minimized log row (wire/security freeze): ids, kind, times, attempts
 * and uplink error codes ONLY — never message bodies, never phone numbers.
 * Inbound ids are truncated dedupe hashes (the full key embeds no content,
 * but the truncated form keeps the screen scannable).
 */
data class LogRowUi(
    val section: LogSection,
    val idLabel: String,
    val kind: String? = null,
    val timeMs: Long? = null,
    val attempts: Int? = null,
    val nextAt: Long? = null,
    val errorCode: String? = null,
)

data class LogUiState(
    val outbox: List<LogRowUi> = emptyList(),
    val inbound: List<LogRowUi> = emptyList(),
    val uplink: List<LogRowUi> = emptyList(),
)

/** First non-"ok" part result in a stored uplink payload, or null (ok/undecodable). */
fun uplinkErrorCode(payloadJson: String): String? {
    val payload = try {
        WireJson.json.decodeFromString<ReportPayload>(payloadJson)
    } catch (e: Exception) {
        return null
    }
    return payload.parts.firstOrNull { it.result != "ok" }?.result
}

const val LOG_ROW_CAP: Int = 100

/**
 * Local log ViewModel over the Room observe flows (capped at [LOG_ROW_CAP]
 * per section). Row mapping is the minimization boundary: payload JSON is
 * read only for uplink part error codes, never for outbox/inbound display.
 */
class LogViewModel(
    outbox: Flow<List<OutboxEntity>>,
    inbound: Flow<List<InboundQueueEntity>>,
    uplink: Flow<List<UplinkQueueEntity>>,
) : ViewModel() {

    private var outboxRows: List<LogRowUi> = emptyList()
    private var inboundRows: List<LogRowUi> = emptyList()
    private var uplinkRows: List<LogRowUi> = emptyList()

    private val _state = MutableStateFlow(LogUiState())
    val state: StateFlow<LogUiState> = _state.asStateFlow()

    init {
        viewModelScope.launch {
            outbox.collect { rows ->
                outboxRows = rows.take(LOG_ROW_CAP).map { row ->
                    LogRowUi(
                        section = LogSection.OUTBOX,
                        idLabel = row.messageId,
                        timeMs = row.claimedAt,
                    )
                }
                recompute()
            }
        }
        viewModelScope.launch {
            inbound.collect { rows ->
                inboundRows = rows.take(LOG_ROW_CAP).map { row ->
                    LogRowUi(
                        section = LogSection.INBOUND,
                        idLabel = row.dedupeKey.take(12),
                        attempts = row.attempts,
                        nextAt = row.nextAt,
                    )
                }
                recompute()
            }
        }
        viewModelScope.launch {
            uplink.collect { rows ->
                uplinkRows = rows.take(LOG_ROW_CAP).map { row ->
                    LogRowUi(
                        section = LogSection.UPLINK,
                        idLabel = row.id.toString(),
                        kind = row.kind,
                        attempts = row.attempts,
                        nextAt = row.nextAt,
                        errorCode = uplinkErrorCode(row.payloadJson),
                    )
                }
                recompute()
            }
        }
    }

    private fun recompute() {
        _state.value = LogUiState(outbox = outboxRows, inbound = inboundRows, uplink = uplinkRows)
    }
}
