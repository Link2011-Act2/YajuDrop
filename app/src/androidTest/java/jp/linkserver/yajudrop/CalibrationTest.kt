package jp.linkserver.yajudrop

import android.os.SystemClock.elapsedRealtime
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.pyrite.theme.PyriteTheme
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal
import jp.linkserver.yajudrop.ui.CalibrationInvitations
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CalibrationTest {
    @get:Rule val rule = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val signals = MutableSharedFlow<Pair<CalibrationSignal, Long>>(extraBufferCapacity = 8)
    private val dismissed = linkedSetOf<Int>()
    private var joined: Int? = null

    private fun show(host: Int) {
        val signal = CalibrationSignal(host, name = "端末 $host", count = 1)
        val message = context.getString(R.string.speaker_invite_from, signal.name)
        rule.waitUntil(8_000) {
            signals.tryEmit(signal to elapsedRealtime())
            rule.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun declineOnlySuppressesThisInvitationAndAcceptJoinsTheNamedHost() {
        rule.setContent {
            PyriteTheme { CalibrationInvitations(signals, dismissed) { joined = it.invitedBy } }
        }
        show(81)
        assertNull(joined)
        rule.onNodeWithText(context.getString(R.string.speaker_decline)).performClick()
        rule.waitForIdle()
        signals.tryEmit(CalibrationSignal(81, name = "端末 81", count = 1) to elapsedRealtime())
        rule.onNodeWithText(context.getString(R.string.speaker_invitation)).assertDoesNotExist()
        assertNull(joined)
        show(82)
        rule.onNodeWithText(context.getString(R.string.speaker_join)).performClick()
        rule.waitForIdle()
        assertEquals(82, joined)
    }

    @Test fun pendingInvitationClosesWhenMeasurementStarts() {
        rule.setContent {
            PyriteTheme { CalibrationInvitations(signals, dismissed) { joined = it.invitedBy } }
        }
        show(81)
        signals.tryEmit(CalibrationSignal(81, step = 1, slots = mapOf(31 to 0)) to elapsedRealtime())
        rule.waitUntil(3_000) {
            rule.onAllNodesWithText(context.getString(R.string.speaker_invitation)).fetchSemanticsNodes().isEmpty()
        }
        assertNull(joined)
    }
}
