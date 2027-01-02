package jp.linkserver.yajudrop

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.yajudrop.ui.FirstRun
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class FirstRunTest {
    @get:Rule val rule = createComposeRule()
    private fun label(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    @Test fun skipDoesNotRequestAccess() {
        var finished = false
        rule.setContent { FirstRun(request = { error("Unexpected permission request") }) { finished = true } }
        rule.onNodeWithText(label(R.string.setup_later)).performScrollTo().performClick()
        rule.runOnIdle { assertTrue(finished) }
    }

    @Test fun unavailableCanRetry() {
        var available = false
        var finished = false
        rule.setContent { FirstRun(request = { if (available) true else null }) { finished = true } }
        rule.onNodeWithText(label(R.string.setup_allow)).performScrollTo().performClick()
        rule.onNodeWithText(label(R.string.setup_unavailable)).assertExists()
        rule.runOnIdle { assertFalse(finished); available = true }
        rule.onNodeWithText(label(R.string.setup_allow)).performScrollTo().performClick()
        rule.runOnIdle { assertTrue(finished) }
    }
}
