package app.relay.sms.update

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class NoopUpdateCheckerTest {
    @Test
    fun noop_alwaysUnsupported() = runBlocking {
        val checker = NoopUpdateChecker()
        assertEquals(UpdateUiState.Unsupported, checker.state.value)
        checker.checkNow()
        assertEquals(UpdateUiState.Unsupported, checker.state.value)
        checker.downloadAndInstall()
        assertEquals(UpdateUiState.Unsupported, checker.state.value)
    }
}
