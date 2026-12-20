package app.relay.sms

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented smoke (M3 Task 5): the app process launches MainActivity and
 * renders its shell on a real (emulator) device. Runs only via
 * `connectedDirectDebugAndroidTest`; see scripts/ci.sh RELAY_EMU gate.
 */
@RunWith(AndroidJUnit4::class)
class MainActivitySmokeTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun appLaunches_showsPairingTitleWhenUnpaired() {
        // Fresh install (pm clear in ci.sh): no credential -> pairing entry.
        composeRule.onNodeWithText("Pair this phone").assertIsDisplayed()
    }
}
