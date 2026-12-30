package app.relay.sms.update

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** HTTP seam for [AppUpdater]: feed bytes + APK byte stream. Production is OkHttp. */
interface UpdateFeedFetcher {
    suspend fun fetchBytes(url: String): ByteArray
    suspend fun openStream(url: String): InputStream
}

/** Feed body exceeded [MAX_FEED_BYTES]; [AppUpdater] maps this to `Failed(FEED_INVALID)`, not NETWORK. */
class FeedTooLargeException(message: String = "feed exceeds size cap") : IOException(message)

/**
 * Installer seam for [AppUpdater]. Production is PackageInstaller:
 * [install] commits the session and returns once committed — the terminal
 * verdict arrives asynchronously via InstallResultReceiver, which calls
 * [AppUpdater.onInstallSuccess] / [AppUpdater.onInstallFailed].
 */
interface UpdateInstaller {
    fun canRequestPackageInstalls(): Boolean
    suspend fun install(apk: File)
}

/** Lowercase hex SHA-256 of [bytes] (pure; also the gen-feed.sh output format). */
internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

internal fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().toHex()
}

private fun ByteArray.toHex(): String =
    joinToString("") { "%02x".format(it.toInt() and 0xFF) }

/**
 * Direct-flavor [UpdateChecker]. Flow: `checkNow` fetches + validates the
 * gen-feed JSON; `downloadAndInstall` gates on the install permission,
 * streams the APK to `cacheDir/update-<vc>.apk.part` while hashing, verifies
 * size + SHA-256, atomically renames to `update-<vc>.apk`, then commits a
 * PackageInstaller session. User data is never touched; a failed download
 * or verification deletes only the `.part` (and never-renamed) files.
 *
 * A blank [feedUrl] (no `-Prelay.feedUrl` at build time) starts in
 * `Failed(DISABLED)` and never touches the network; the Settings UI hides
 * the row in that state. A DISABLED short-circuit still stamps
 * `last_update_check_at` (via [onCheckTimestamp]) so auto-check throttling
 * sees the attempt.
 */
class AppUpdater(
    private val feedUrl: String,
    private val currentVersionCode: Long,
    private val cacheDir: File,
    private val fetcher: UpdateFeedFetcher,
    private val installer: UpdateInstaller,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onCheckTimestamp: suspend (Long) -> Unit = {},
    private val allowedUrlRegex: Regex = APK_URL_REGEX,
    private val json: Json = Json { ignoreUnknownKeys = true },
) : UpdateChecker {

    private val _state = MutableStateFlow<UpdateUiState>(
        if (feedUrl.isBlank()) UpdateUiState.Failed(FailCode.DISABLED) else UpdateUiState.Idle,
    )
    override val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    private val mutex = Mutex()
    private var availableFeed: Feed? = null

    override suspend fun checkNow() {
        mutex.withLock { checkNowLocked() }
    }

    private suspend fun checkNowLocked() {
        if (feedUrl.isBlank()) {
            recordCheck()
            _state.value = UpdateUiState.Failed(FailCode.DISABLED)
            return
        }
        _state.value = UpdateUiState.Checking
        try {
            val body = withContext(dispatcher) { fetcher.fetchBytes(feedUrl) }
            val feed = try {
                json.decodeFromString<Feed>(body.decodeToString())
            } catch (e: SerializationException) {
                recordCheck()
                _state.value = UpdateUiState.Failed(FailCode.FEED_INVALID)
                return
            } catch (e: IllegalArgumentException) {
                recordCheck()
                _state.value = UpdateUiState.Failed(FailCode.FEED_INVALID)
                return
            }
            recordCheck()
            when (val result = validateFeed(feed, currentVersionCode, allowedUrlRegex)) {
                is Result.Failure -> {
                    availableFeed = null
                    _state.value = UpdateUiState.Failed(result.error)
                }
                is Result.Success -> {
                    if (result.value.versionCode <= currentVersionCode) {
                        availableFeed = null
                        _state.value = UpdateUiState.UpToDate
                    } else {
                        availableFeed = result.value
                        _state.value = UpdateUiState.UpdateAvailable(
                            versionName = result.value.versionName,
                            versionCode = result.value.versionCode,
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: FeedTooLargeException) {
            recordCheck()
            availableFeed = null
            _state.value = UpdateUiState.Failed(FailCode.FEED_INVALID)
        } catch (e: Exception) {
            recordCheck()
            availableFeed = null
            _state.value = UpdateUiState.Failed(FailCode.NETWORK)
        }
    }

    override suspend fun downloadAndInstall() {
        mutex.withLock { downloadAndInstallLocked() }
    }

    private suspend fun downloadAndInstallLocked() {
        if (feedUrl.isBlank()) {
            recordCheck()
            _state.value = UpdateUiState.Failed(FailCode.DISABLED)
            return
        }
        // Permission gate first (before any download): the UI sends the user
        // to ACTION_MANAGE_UNKNOWN_APP_SOURCES from the NeedsPermission state.
        if (!installer.canRequestPackageInstalls()) {
            _state.value = UpdateUiState.NeedsPermission
            return
        }
        val feed = availableFeed ?: run {
            checkNowLocked()
            availableFeed ?: return
        }

        val apkFile = File(cacheDir, "update-${feed.versionCode}.apk")
        val partFile = File(cacheDir, "update-${feed.versionCode}.apk.part")

        val alreadyDownloaded = withContext(dispatcher) {
            apkFile.isFile &&
                apkFile.length() == feed.sizeBytes &&
                runCatching { sha256Hex(apkFile) }.getOrNull() == feed.sha256
        }
        if (!alreadyDownloaded) {
            val failure = downloadLocked(feed, partFile, apkFile)
            if (failure != null) {
                _state.value = UpdateUiState.Failed(failure)
                return
            }
        }

        _state.value = UpdateUiState.ReadyToInstall
        yield()
        _state.value = UpdateUiState.Installing
        try {
            withContext(dispatcher) { installer.install(apkFile) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _state.value = UpdateUiState.Failed(FailCode.INSTALLER)
        }
        // Production installer returns after commit; InstallResultReceiver
        // drives Installing -> Idle / Failed(INSTALLER) asynchronously.
    }

    /** Streams to [partFile], verifies, renames to [apkFile]. Returns the failure code, or null on success. */
    private suspend fun downloadLocked(feed: Feed, partFile: File, apkFile: File): FailCode? {
        _state.value = UpdateUiState.Downloading(0)
        val digest = MessageDigest.getInstance("SHA-256")
        var downloaded = 0L
        var lastPct = -1
        try {
            withContext(dispatcher) {
                cacheDir.mkdirs()
                val input = fetcher.openStream(feed.apkUrl)
                input.use { stream ->
                    partFile.outputStream().buffered().use { out ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            val read = stream.read(buffer)
                            if (read < 0) break
                            downloaded += read
                            if (downloaded > MAX_APK_BYTES) {
                                throw TooLargeException()
                            }
                            digest.update(buffer, 0, read)
                            out.write(buffer, 0, read)
                            val pct = if (feed.sizeBytes <= 0L) {
                                0
                            } else {
                                ((downloaded * 100) / feed.sizeBytes).toInt().coerceIn(0, 100)
                            }
                            if (pct != lastPct) {
                                lastPct = pct
                                _state.value = UpdateUiState.Downloading(pct)
                            }
                        }
                        out.flush()
                    }
                }
            }
        } catch (e: CancellationException) {
            partFile.delete()
            throw e
        } catch (e: TooLargeException) {
            partFile.delete()
            return FailCode.TOO_LARGE
        } catch (e: Exception) {
            partFile.delete()
            return FailCode.NETWORK
        }

        if (downloaded != feed.sizeBytes) {
            partFile.delete()
            return FailCode.SIZE_MISMATCH
        }
        if (digest.digest().toHex() != feed.sha256) {
            partFile.delete()
            return FailCode.CHECKSUM_MISMATCH
        }
        val renamed = partFile.renameTo(apkFile)
        if (!renamed) {
            try {
                partFile.copyTo(apkFile, overwrite = true)
                partFile.delete()
            } catch (e: Exception) {
                apkFile.delete()
                return FailCode.INSTALLER
            }
        }
        return null
    }

    /** Receiver callback: install succeeded — clear the downloaded APK and reset. */
    fun onInstallSuccess() {
        availableFeed?.let { feed ->
            File(cacheDir, "update-${feed.versionCode}.apk").delete()
            File(cacheDir, "update-${feed.versionCode}.apk.part").delete()
        }
        availableFeed = null
        _state.value = UpdateUiState.Idle
    }

    /** Receiver callback: install failed/blocked/aborted — keep the verified APK for a retry. */
    fun onInstallFailed() {
        _state.value = UpdateUiState.Failed(FailCode.INSTALLER)
    }

    private suspend fun recordCheck() {
        try {
            onCheckTimestamp(clock())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Timestamp persistence must never break the check itself.
        }
    }

    private class TooLargeException : IOException("download exceeds size cap")
}
