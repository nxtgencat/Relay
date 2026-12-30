package app.relay.sms.update

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AppUpdaterTest {
    private lateinit var cacheDir: File
    private val artifact = ByteArray(1024) { (it % 251).toByte() }
    private val artifactSha = sha256Hex(artifact)

    private class FakeFetcher(
        var feedJson: () -> ByteArray,
        var artifactBytes: ByteArray,
        var feedError: Throwable? = null,
        var streamError: Throwable? = null,
        var chunkSize: Int = 128,
    ) : UpdateFeedFetcher {
        var fetchCalls = 0
        var openCalls = 0

        override suspend fun fetchBytes(url: String): ByteArray {
            fetchCalls++
            feedError?.let { throw it }
            return feedJson()
        }

        override suspend fun openStream(url: String): InputStream {
            openCalls++
            streamError?.let { if (it is IOException) throw it else throw IOException(it) }
            return ChunkedInputStream(artifactBytes, chunkSize)
        }
    }

    private class ChunkedInputStream(
        private val data: ByteArray,
        private val chunkSize: Int,
    ) : InputStream() {
        private var pos = 0

        override fun read(): Int = if (pos >= data.size) -1 else data[pos++].toInt() and 0xFF

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            val n = minOf(chunkSize, len, data.size - pos)
            System.arraycopy(data, pos, b, off, n)
            pos += n
            return n
        }
    }

    private class FakeInstaller(
        var canRequest: Boolean = true,
        var installError: Throwable? = null,
    ) : UpdateInstaller {
        val installed = mutableListOf<File>()

        override fun canRequestPackageInstalls(): Boolean = canRequest

        override suspend fun install(apk: File) {
            installError?.let { throw it }
            installed += apk
        }
    }

    private fun feedJson(
        versionCode: Long = 2,
        sha256: String = artifactSha,
        sizeBytes: Long = artifact.size.toLong(),
    ): ByteArray = Json.encodeToString(
        Feed(
            versionCode = versionCode,
            versionName = "0.2.0",
            apkUrl = "https://github.com/nxtgencat/relay/releases/download/v0.2.0/relay-0.2.0-direct.apk",
            sha256 = sha256,
            sizeBytes = sizeBytes,
        ),
    ).encodeToByteArray()

    private fun updater(
        fetcher: FakeFetcher,
        installer: FakeInstaller,
        feedUrl: String = "https://github.com/nxtgencat/relay/releases/download/v0.2.0/stable.json",
        currentVersionCode: Long = 1,
        onCheckTimestamp: suspend (Long) -> Unit = {},
    ): AppUpdater = AppUpdater(
        feedUrl = feedUrl,
        currentVersionCode = currentVersionCode,
        cacheDir = cacheDir,
        fetcher = fetcher,
        installer = installer,
        clock = { 1_000L },
        dispatcher = Dispatchers.Unconfined,
        onCheckTimestamp = onCheckTimestamp,
    )

    private fun recordStates(updater: AppUpdater): Pair<MutableList<UpdateUiState>, Job> {
        val states = mutableListOf<UpdateUiState>()
        // Detached Unconfined scope: the collector resumes inline on every
        // emission, so no intermediate state is conflated away. (A runBlocking
        // here would deadlock waiting for the infinite collector.)
        val job = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
            .launch { updater.state.collect { states += it } }
        return states to job
    }

    @Before
    fun setUp() {
        cacheDir = Files.createTempDirectory("relay-updater-test").toFile()
    }

    @After
    fun tearDown() {
        cacheDir.deleteRecursively()
    }

    @Test
    fun checkNow_newerVersion_updateAvailable() = runBlocking {
        val updater = updater(FakeFetcher({ feedJson() }, artifact), FakeInstaller())
        updater.checkNow()
        assertEquals(UpdateUiState.UpdateAvailable("0.2.0", 2L), updater.state.value)
    }

    @Test
    fun checkNow_equalOrOlderVersion_upToDate() = runBlocking {
        val equal = updater(
            FakeFetcher({ feedJson(versionCode = 1) }, artifact),
            FakeInstaller(),
        )
        equal.checkNow()
        assertEquals(UpdateUiState.UpToDate, equal.state.value)

        val older = updater(
            FakeFetcher({ feedJson(versionCode = 0 + 1) }, artifact),
            FakeInstaller(),
            currentVersionCode = 5,
        )
        older.checkNow()
        assertEquals(UpdateUiState.UpToDate, older.state.value)
    }

    @Test
    fun checkNow_emptyFeedUrl_failedDisabledAndNoFetch() = runBlocking {
        val fetcher = FakeFetcher({ feedJson() }, artifact)
        val updater = updater(fetcher, FakeInstaller(), feedUrl = "")
        assertEquals(UpdateUiState.Failed(FailCode.DISABLED), updater.state.value)
        updater.checkNow()
        assertEquals(UpdateUiState.Failed(FailCode.DISABLED), updater.state.value)
        assertEquals(0, fetcher.fetchCalls)
    }

    @Test
    fun checkNow_emptyFeedUrl_stampsLastCheckTimestamp() = runBlocking {
        val stamps = mutableListOf<Long>()
        val updater = updater(
            FakeFetcher({ feedJson() }, artifact),
            FakeInstaller(),
            feedUrl = "",
            onCheckTimestamp = { stamps += it },
        )
        updater.checkNow()
        assertEquals(UpdateUiState.Failed(FailCode.DISABLED), updater.state.value)
        assertEquals(listOf(1_000L), stamps)
    }

    @Test
    fun checkNow_feedTooLarge_feedInvalid() = runBlocking {
        val fetcher = FakeFetcher({ feedJson() }, artifact, feedError = FeedTooLargeException())
        val updater = updater(fetcher, FakeInstaller())
        updater.checkNow()
        assertEquals(UpdateUiState.Failed(FailCode.FEED_INVALID), updater.state.value)
    }

    @Test
    fun checkNow_malformedJson_feedInvalid() = runBlocking {
        val updater = updater(FakeFetcher({ "not json".encodeToByteArray() }, artifact), FakeInstaller())
        updater.checkNow()
        assertEquals(UpdateUiState.Failed(FailCode.FEED_INVALID), updater.state.value)
    }

    @Test
    fun checkNow_networkError_network() = runBlocking {
        val fetcher = FakeFetcher({ feedJson() }, artifact, feedError = IOException("down"))
        val updater = updater(fetcher, FakeInstaller())
        updater.checkNow()
        assertEquals(UpdateUiState.Failed(FailCode.NETWORK), updater.state.value)
    }

    @Test
    fun checkNow_disallowedUrl_urlNotAllowed() = runBlocking {
        val bad = Json.encodeToString(
            Feed(
                versionCode = 2,
                versionName = "0.2.0",
                apkUrl = "https://example.com/relay.apk",
                sha256 = artifactSha,
                sizeBytes = artifact.size.toLong(),
            ),
        ).encodeToByteArray()
        val updater = updater(FakeFetcher({ bad }, artifact), FakeInstaller())
        updater.checkNow()
        assertEquals(UpdateUiState.Failed(FailCode.URL_NOT_ALLOWED), updater.state.value)
    }

    @Test
    fun downloadAndInstall_happyPath_progressReadyToInstalling() = runBlocking {
        val fetcher = FakeFetcher({ feedJson() }, artifact, chunkSize = 128)
        val installer = FakeInstaller()
        val updater = updater(fetcher, installer)
        val (states, job) = recordStates(updater)

        updater.checkNow()
        updater.downloadAndInstall()
        job.cancel()
        job.join()

        assertTrue(
            "expected Downloading(100), states=$states",
            states.contains(UpdateUiState.Downloading(100)),
        )
        // StateFlow may conflate intermediate pct values when producer and
        // collector run reentrantly on the same (Unconfined) thread, so only
        // a sub-100 progress emission (the initial Downloading(0)) is
        // guaranteed observable alongside Downloading(100) above.
        assertTrue(
            "expected some Downloading(pct<100), states=$states",
            states.any { it is UpdateUiState.Downloading && it.pct in 0..99 },
        )
        assertTrue("expected ReadyToInstall, states=$states", states.contains(UpdateUiState.ReadyToInstall))
        assertEquals(UpdateUiState.Installing, updater.state.value)

        val apk = File(cacheDir, "update-2.apk")
        assertEquals(listOf(apk), installer.installed)
        assertTrue(apk.isFile)
        assertArrayEquals(artifact, apk.readBytes())
        assertFalse("part file must be renamed away", File(cacheDir, "update-2.apk.part").exists())
    }

    @Test
    fun downloadAndInstall_checksumMismatch_deletesPartAndApkAndFails() = runBlocking {
        val wrongSha = "0".repeat(64)
        val fetcher = FakeFetcher({ feedJson(sha256 = wrongSha) }, artifact)
        val installer = FakeInstaller()
        val updater = updater(fetcher, installer)

        updater.checkNow()
        updater.downloadAndInstall()

        assertEquals(UpdateUiState.Failed(FailCode.CHECKSUM_MISMATCH), updater.state.value)
        assertFalse(File(cacheDir, "update-2.apk.part").exists())
        assertFalse(File(cacheDir, "update-2.apk").exists())
        assertTrue(installer.installed.isEmpty())
    }

    @Test
    fun downloadAndInstall_sizeMismatch_deletesAndFails() = runBlocking {
        val fetcher = FakeFetcher({ feedJson(sizeBytes = artifact.size + 5L) }, artifact)
        val installer = FakeInstaller()
        val updater = updater(fetcher, installer)

        updater.checkNow()
        updater.downloadAndInstall()

        assertEquals(UpdateUiState.Failed(FailCode.SIZE_MISMATCH), updater.state.value)
        assertFalse(File(cacheDir, "update-2.apk.part").exists())
        assertFalse(File(cacheDir, "update-2.apk").exists())
        assertTrue(installer.installed.isEmpty())
    }

    @Test
    fun downloadAndInstall_withoutPermission_needsPermissionAndNoDownload() = runBlocking {
        val fetcher = FakeFetcher({ feedJson() }, artifact)
        val installer = FakeInstaller(canRequest = false)
        val updater = updater(fetcher, installer)

        updater.checkNow()
        updater.downloadAndInstall()

        assertEquals(UpdateUiState.NeedsPermission, updater.state.value)
        assertEquals(0, fetcher.openCalls)
        assertTrue(cacheDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun downloadAndInstall_installerThrows_failedInstaller() = runBlocking {
        val fetcher = FakeFetcher({ feedJson() }, artifact)
        val installer = FakeInstaller(installError = IOException("session failed"))
        val updater = updater(fetcher, installer)

        updater.checkNow()
        updater.downloadAndInstall()

        assertEquals(UpdateUiState.Failed(FailCode.INSTALLER), updater.state.value)
    }

    @Test
    fun downloadAndInstall_streamNetworkError_deletesPartAndFailsNetwork() = runBlocking {
        val fetcher = FakeFetcher({ feedJson() }, artifact, streamError = IOException("reset"))
        val installer = FakeInstaller()
        val updater = updater(fetcher, installer)

        updater.checkNow()
        updater.downloadAndInstall()

        assertEquals(UpdateUiState.Failed(FailCode.NETWORK), updater.state.value)
        assertFalse(File(cacheDir, "update-2.apk.part").exists())
        assertTrue(installer.installed.isEmpty())
    }

    @Test
    fun installCallbacks_successReturnsToIdleAndClearsFile_failureIsInstaller() = runBlocking {
        val fetcher = FakeFetcher({ feedJson() }, artifact)
        val installer = FakeInstaller()
        val updater = updater(fetcher, installer)
        updater.checkNow()
        updater.downloadAndInstall()
        assertEquals(UpdateUiState.Installing, updater.state.value)

        updater.onInstallSuccess()
        assertEquals(UpdateUiState.Idle, updater.state.value)
        assertFalse(File(cacheDir, "update-2.apk").exists())

        val updater2 = updater(
            FakeFetcher({ feedJson() }, artifact),
            FakeInstaller(),
        )
        updater2.checkNow()
        updater2.downloadAndInstall()
        updater2.onInstallFailed()
        assertEquals(UpdateUiState.Failed(FailCode.INSTALLER), updater2.state.value)
    }
}
