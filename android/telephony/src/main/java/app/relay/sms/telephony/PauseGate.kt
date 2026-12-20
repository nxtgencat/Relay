package app.relay.sms.telephony

/**
 * Phone-local 60 s dispatch pause after a `LIMIT_EXCEEDED` sent result
 * (wire Round-3: "LIMIT_EXCEEDED 60s pause is phone-local dispatch pause
 * only"). While paused, [SmsSender.send] returns `PausedRetryable` without
 * writing a marker, touching the radio, or enqueueing an uplink report —
 * delaying the retry is the M4 scheduler's job. The clock is injectable for
 * tests; in-memory only (a restart clears the pause, which is safe: the
 * carrier limit, not local state, is the real gate).
 */
class PauseGate(
    private val clock: () -> Long,
    private val durationMs: Long = LIMIT_PAUSE_MS,
) {
    @Volatile
    private var pausedUntilMs: Long = 0L

    fun trip() {
        pausedUntilMs = clock() + durationMs
    }

    fun isPaused(): Boolean = clock() < pausedUntilMs

    fun remainingMs(): Long = (pausedUntilMs - clock()).coerceAtLeast(0L)

    companion object {
        const val LIMIT_PAUSE_MS: Long = 60_000L
    }
}
