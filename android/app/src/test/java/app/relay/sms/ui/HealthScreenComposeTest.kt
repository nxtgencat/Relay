package app.relay.sms.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.relay.sms.ui.health.HealthCheckId
import app.relay.sms.ui.health.HealthContent
import app.relay.sms.ui.health.HealthRow
import app.relay.sms.ui.health.HealthStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Compose smoke (Robolectric, no emulator): the stateless health list
 * renders verdicts from fake state; a failing row offers its Fix action.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HealthScreenComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun healthContent_rendersRowsAndFixForFailingCheck() {
        var fixed: HealthCheckId? = null
        composeRule.setContent {
            HealthContent(
                rows = listOf(
                    HealthRow(HealthCheckId.CREDENTIAL, HealthStatus.PASS),
                    HealthRow(HealthCheckId.BATTERY, HealthStatus.FAIL),
                ),
                onFix = { fixed = it },
                onRefresh = {},
            )
        }

        composeRule.onNodeWithText("Device credential").assertIsDisplayed()
        composeRule.onNodeWithText("Battery unrestricted").assertIsDisplayed()
        composeRule.onNodeWithText("Fix").performClick()
        assertEquals(HealthCheckId.BATTERY, fixed)
    }
}
