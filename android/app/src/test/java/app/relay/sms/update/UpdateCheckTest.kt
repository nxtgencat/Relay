package app.relay.sms.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckTest {
    private fun feed(
        versionCode: Long = 2,
        versionName: String = "0.2.0",
        apkUrl: String = "https://github.com/nxtgencat/relay/releases/download/v0.2.0/relay-0.2.0-direct.apk",
        sha256: String = "a".repeat(64),
        sizeBytes: Long = 1_000,
    ) = Feed(
        versionCode = versionCode,
        versionName = versionName,
        apkUrl = apkUrl,
        sha256 = sha256,
        sizeBytes = sizeBytes,
    )

    private fun assertFailure(expected: FailCode, feed: Feed, current: Long = 1) {
        val result = validateFeed(feed, current, APK_URL_REGEX)
        assertTrue("expected failure $expected but was $result", result is Result.Failure)
        assertEquals(expected, (result as Result.Failure).error)
    }

    @Test
    fun validateFeed_goodFeed_passes() {
        val f = feed()
        val result = validateFeed(f, currentVersionCode = 1, allowedUrlRegex = APK_URL_REGEX)
        assertEquals(Result.Success(f), result)
    }

    @Test
    fun validateFeed_badHost_rejected() {
        assertFailure(
            FailCode.URL_NOT_ALLOWED,
            feed(apkUrl = "https://example.com/nxtgencat/relay/releases/download/v0.2.0/relay.apk"),
        )
    }

    @Test
    fun validateFeed_githubSubdomainTrick_rejected() {
        assertFailure(
            FailCode.URL_NOT_ALLOWED,
            feed(apkUrl = "https://github.com.evil.com/nxtgencat/relay/releases/download/v0.2.0/relay.apk"),
        )
        assertFailure(
            FailCode.URL_NOT_ALLOWED,
            feed(apkUrl = "https://github.com@evil.com/nxtgencat/relay/releases/download/v0.2.0/relay.apk"),
        )
    }

    @Test
    fun validateFeed_badPath_rejected() {
        assertFailure(
            FailCode.URL_NOT_ALLOWED,
            feed(apkUrl = "https://github.com/nxtgencat/relay/releases/v0.2.0/relay.apk"),
        )
        assertFailure(
            FailCode.URL_NOT_ALLOWED,
            feed(apkUrl = "https://github.com/nxtgencat/relay/releases/download/v0.2.0/relay.zip"),
        )
        assertFailure(
            FailCode.URL_NOT_ALLOWED,
            feed(apkUrl = "http://github.com/nxtgencat/relay/releases/download/v0.2.0/relay.apk"),
        )
    }

    @Test
    fun validateFeed_uppercaseSha_rejected() {
        assertFailure(FailCode.FEED_INVALID, feed(sha256 = "A".repeat(64)))
        assertFailure(FailCode.FEED_INVALID, feed(sha256 = "aBcD".repeat(16)))
    }

    @Test
    fun validateFeed_badShaLengthOrChars_rejected() {
        assertFailure(FailCode.FEED_INVALID, feed(sha256 = "abc"))
        assertFailure(FailCode.FEED_INVALID, feed(sha256 = "g".repeat(64)))
        assertFailure(FailCode.FEED_INVALID, feed(sha256 = "a".repeat(65)))
    }

    @Test
    fun validateFeed_sizeZeroOrNegative_feedInvalid() {
        assertFailure(FailCode.FEED_INVALID, feed(sizeBytes = 0))
        assertFailure(FailCode.FEED_INVALID, feed(sizeBytes = -5))
    }

    @Test
    fun validateFeed_sizeTooLarge_tooLarge_andExactly100MiBPases() {
        assertFailure(FailCode.TOO_LARGE, feed(sizeBytes = MAX_APK_BYTES + 1))
        val atCap = feed(sizeBytes = MAX_APK_BYTES)
        assertEquals(
            Result.Success(atCap),
            validateFeed(atCap, currentVersionCode = 1, allowedUrlRegex = APK_URL_REGEX),
        )
    }

    @Test
    fun validateFeed_blankVersionNameOrNonPositiveVersionCode_feedInvalid() {
        assertFailure(FailCode.FEED_INVALID, feed(versionName = "  "))
        assertFailure(FailCode.FEED_INVALID, feed(versionCode = 0))
    }

    @Test
    fun isUpdateCheckStale_nullOrOlderThan24h_isStale() {
        val day = 24L * 60 * 60 * 1000
        assertTrue(isUpdateCheckStale(lastCheckAtMs = null, nowMs = 1_000))
        assertTrue(isUpdateCheckStale(lastCheckAtMs = 1_000, nowMs = 1_000 + day))
        assertTrue(!isUpdateCheckStale(lastCheckAtMs = 1_000, nowMs = 1_000 + day - 1))
        assertTrue(!isUpdateCheckStale(lastCheckAtMs = 5_000, nowMs = 1_000))
    }
}
