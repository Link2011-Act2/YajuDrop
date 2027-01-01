package jp.linkserver.yajudrop

import android.os.SystemClock.elapsedRealtime
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.pyrite.theme.PyriteTheme
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal
import jp.linkserver.yajudrop.ui.CalibrationInvitations
import jp.linkserver.yajudrop.ui.CalibrationScreen
import jp.linkserver.yajudrop.session.CalibrationReport
import jp.linkserver.yajudrop.session.Preferences
import jp.linkserver.yajudrop.ui.SpeakerMap
import jp.linkserver.yajudrop.session.SpeakerLayout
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

    @Test fun rangingInvitationDisclosesRecordingAndKeepsTheSelectedMode() {
        var advanced = false
        rule.setContent {
            PyriteTheme {
                CalibrationInvitations(signals, dismissed) { advanced = it.advanced; joined = it.invitedBy }
            }
        }
        val offer = CalibrationSignal(77, name = "Host", count = 1, advanced = true)
        val prompt = context.getString(R.string.speaker_invite_advanced, "Host")
        rule.waitUntil(8000) {
            signals.tryEmit(offer to elapsedRealtime())
            rule.onAllNodesWithText(prompt).fetchSemanticsNodes().isNotEmpty()
        }
        assertNull(joined)
        rule.onNodeWithText(context.getString(R.string.speaker_join)).performClick()
        rule.runOnIdle { assertTrue(advanced); assertEquals(77, joined) }
    }

    @Test fun selectingAnotherSpeakerShowsItsDistances() {
        val layout = SpeakerLayout(listOf("Alpha", "Beta", "Gamma"), listOf(130, 280, 150))
        rule.setContent { PyriteTheme { androidx.compose.foundation.layout.Column { SpeakerMap(layout, 0) } } }
        rule.onNodeWithText(context.getString(R.string.speaker_cm, 28)).assertExists()
        rule.onNodeWithText("Beta").performClick()
        rule.onNodeWithText(context.getString(R.string.speaker_cm, 15)).assertExists()
        rule.onNodeWithText(context.getString(R.string.speaker_cm, 28)).assertDoesNotExist()
    }

    @Test fun resetClearsPersistedMeasurementAndMapEvenWhenCorrectionIsZero() {
        val key = "calibration-test-" + java.util.UUID.randomUUID()
        val isolated = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int) =
                context.getSharedPreferences(key, mode)
        }
        try {
            val prefs = Preferences(isolated)
            val layout = SpeakerLayout(listOf("A", "B"), listOf(150))
            val report = CalibrationReport(480, 96, true, layout)
            for (frames in listOf(48, 0)) {
                prefs.saveCalibration(report, frames)
                assertEquals(report, Preferences(isolated).lastCalibration.value)
                prefs.resetSpeakerCorrection()
                for (state in listOf(prefs, Preferences(isolated))) {
                    assertEquals(0, state.speakerCorrection.value)
                    assertNull(state.lastCalibration.value)
                }
            }
        } finally {
            context.deleteSharedPreferences(key)
        }
    }

    @Test fun calibrationPageStartsEitherModeAndResetsTheCorrectionAndReport() {
        val correction = androidx.compose.runtime.mutableIntStateOf(48)
        val last = androidx.compose.runtime.mutableStateOf<CalibrationReport?>(CalibrationReport(480, 96, true))
        val starts = mutableListOf<Boolean>()
        rule.setContent {
            PyriteTheme {
                CalibrationScreen(correction.intValue, last.value, {}, {
                    correction.intValue = 0
                    last.value = null
                }) { starts.add(it) }
            }
        }
        fun label(id: Int) = rule.onNodeWithText(context.getString(id))
        label(R.string.speaker_late).assertExists()
        rule.onNodeWithText(context.getString(R.string.speaker_scale_max, 10)).assertExists()
        rule.runOnIdle { correction.intValue = -3840 }
        label(R.string.speaker_early).assertExists()
        rule.onNodeWithText(context.getString(R.string.speaker_scale_min, 80)).assertExists()
        label(R.string.speaker_start).performScrollTo().performClick()
        label(R.string.speaker_advanced).performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf(false, true), starts) }
        rule.runOnIdle { correction.intValue = 0 }
        label(R.string.speaker_reset).assertIsEnabled()
        rule.onNodeWithText(context.getString(R.string.speaker_gain, 8.0)).assertExists()
        label(R.string.speaker_reset).performScrollTo().performClick()
        label(R.string.speaker_off).assertExists()
        label(R.string.speaker_reset).assertIsNotEnabled()
        rule.onNodeWithText(context.getString(R.string.speaker_gain, 8.0)).assertDoesNotExist()
        label(R.string.speaker_empty).assertExists()
    }
}
