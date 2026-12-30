package app.relay.sms.update

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Self-update contract (M6 Task 3, direct flavor only at runtime; the
 * F-Droid flavor ships [app.relay.sms.update.NoopUpdateChecker] behind this
 * same interface so no updater code paths run there).
 *
 * The feed JSON is produced by `server/scripts/gen-feed.sh`:
 * `{version_code, version_name, apk_url, sha256, size_bytes}`.
 */
interface UpdateChecker {
    val state: StateFlow<UpdateUiState>

    /** Fetch + validate the feed. Never downloads the APK. */
    suspend fun checkNow()

    /** Download (if needed), verify SHA-256/size, then hand off to the installer. */
    suspend fun downloadAndInstall()
}

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data object UpToDate : UpdateUiState
    data class UpdateAvailable(val versionName: String, val versionCode: Long) : UpdateUiState
    data class Downloading(val pct: Int) : UpdateUiState
    data object ReadyToInstall : UpdateUiState
    data object Installing : UpdateUiState
    data object NeedsPermission : UpdateUiState

    /** F-Droid flavor: updates come from F-Droid, never from this code. */
    data object Unsupported : UpdateUiState
    data class Failed(val code: FailCode) : UpdateUiState
}

enum class FailCode {
    NETWORK,
    FEED_INVALID,
    URL_NOT_ALLOWED,
    TOO_LARGE,
    CHECKSUM_MISMATCH,
    SIZE_MISMATCH,
    INSTALLER,
    DISABLED,
}

/** Feed DTO — field names are the gen-feed.sh JSON contract, frozen. */
@Serializable
data class Feed(
    @SerialName("version_code") val versionCode: Long,
    @SerialName("version_name") val versionName: String,
    @SerialName("apk_url") val apkUrl: String,
    @SerialName("sha256") val sha256: String,
    @SerialName("size_bytes") val sizeBytes: Long,
)

/** Two-parameter result for [validateFeed] (kotlin.Result carries only a value-or-Throwable). */
sealed interface Result<out S, out E> {
    data class Success<S>(val value: S) : Result<S, Nothing>
    data class Failure<E>(val error: E) : Result<Nothing, E>
}

/** Pinned GitHub Releases download URL: exact host `github.com`, https only, `.apk` only. */
val APK_URL_REGEX: Regex =
    Regex("""^https://github\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/releases/download/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+\.apk$""")

/** Lowercase hex only — gen-feed.sh emits `sha256sum` output, which is lowercase. */
val SHA256_REGEX: Regex = Regex("""^[0-9a-f]{64}$""")

const val MAX_APK_BYTES: Long = 100L * 1024 * 1024

/** Feed JSON cap: a legitimate stable.json is a few hundred bytes; anything over 256KB is not a feed. */
const val MAX_FEED_BYTES: Int = 256 * 1024
const val UPDATE_CHECK_INTERVAL_MS: Long = 24L * 60 * 60 * 1000

/**
 * Pure feed-format validation. Version comparison is deliberately NOT an
 * error here: a feed whose `version_code <= currentVersionCode` is a valid
 * feed that the caller maps to [UpdateUiState.UpToDate] (see AppUpdater),
 * which keeps "no update" distinct from "bad feed".
 */
fun validateFeed(
    feed: Feed,
    currentVersionCode: Long,
    allowedUrlRegex: Regex,
): Result<Feed, FailCode> {
    if (!allowedUrlRegex.matches(feed.apkUrl)) return Result.Failure(FailCode.URL_NOT_ALLOWED)
    if (!SHA256_REGEX.matches(feed.sha256)) return Result.Failure(FailCode.FEED_INVALID)
    if (feed.sizeBytes <= 0L) return Result.Failure(FailCode.FEED_INVALID)
    if (feed.sizeBytes > MAX_APK_BYTES) return Result.Failure(FailCode.TOO_LARGE)
    if (feed.versionName.isBlank()) return Result.Failure(FailCode.FEED_INVALID)
    if (feed.versionCode < 1L) return Result.Failure(FailCode.FEED_INVALID)
    return Result.Success(feed)
}

/** True when the last successful/attempted check is missing or at least 24h old. */
fun isUpdateCheckStale(lastCheckAtMs: Long?, nowMs: Long): Boolean =
    lastCheckAtMs == null || nowMs - lastCheckAtMs >= UPDATE_CHECK_INTERVAL_MS
