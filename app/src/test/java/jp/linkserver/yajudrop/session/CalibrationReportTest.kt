package jp.linkserver.yajudrop.session

import org.junit.Assert.*
import org.junit.Test

class CalibrationReportTest {
    @Test fun reportsRoundTripWithAndWithoutTheMap() {
        val basic = CalibrationReport(90, 48, false, time = 1234L)
        val group = basic.copy(complete = true, localIndex = 1,
            layout = SpeakerLayout(listOf("端末１", "電話", "Tablet"), listOf(160, 240, 305)))
        for (report in listOf(basic, group)) {
            assertEquals(report, CalibrationReport.decode(report.encode()))
        }
    }

    @Test fun invalidOrMissingReportIsIgnored() {
        assertNull(CalibrationReport.decode(null))
        assertNull(CalibrationReport.decode("{"))
        val report = CalibrationReport(120, 40, true, SpeakerLayout(listOf("A", "B"), listOf(145)))
        val json = org.json.JSONObject(report.encode())
        assertNull(CalibrationReport.decode(json.put("local", 2).toString()))
        assertNull(CalibrationReport.decode(json.put("local", 0).put("ranges", org.json.JSONArray()).toString()))
    }

    @Test fun onlyVisibleImprovementReplacesTheCurrentCorrection() {
        assertFalse(CalibrationReport(49, 48, true).improved)
        assertFalse(CalibrationReport(48, 53, true).improved)
        assertTrue(CalibrationReport(53, 48, true).improved)
    }
}
