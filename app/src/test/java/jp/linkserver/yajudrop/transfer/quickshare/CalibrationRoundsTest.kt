package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.transfer.quickshare.CalibrationPhase.*
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal.Companion.RESULT
import org.junit.Assert.*
import org.junit.Test

class CalibrationRoundsTest {
    private val members = listOf(2, 3)
    private val plan = CalibrationSignal(1, slots = members.associateWith { 0 }, step = 1,
        phase = READY, gains = members.associateWith { 60 }, attempt = 1)
    private fun guest(id: Int) = CalibrationGuest(id, 1, members)
    private fun wire(p: CalibrationSignal) = checkNotNull(CalibrationSignal.decode(p.encode()))

    @Test fun socketClockSamplesAdvanceWhileQueuedAndExpire() {
        val cue = plan.copy(phase = TONE, millis = 400)
        assertEquals(360, cue.atSendTime(40)!!.millis)
        assertEquals(440, cue.copy(sender = 2).atSendTime(40)!!.millis)
        assertNull(cue.atSendTime(201))
        assertNull(cue.copy(millis = 10).atSendTime(11))
        assertSame(plan, plan.atSendTime(5000))
    }

    @Test fun noAdvanceDuringLossAndNoDuplicatePlaybackAfterResend() {
        val a = guest(2)
        val b = guest(3)
        val round = CalibrationBarrier(plan)
        a.receive(wire(plan), 0)
        repeat(30) { round.receive(wire(a.response()!!)) }
        round.receive(a.response()!!.copy(sender = 4))
        round.receive(a.response()!!.copy(sender = 3, host = 4))
        round.receive(a.response()!!.copy(sender = 3, attempt = 2))
        assertFalse(round.allReady)
        b.receive(wire(plan), 16000)
        round.receive(wire(b.response()!!))
        assertTrue(round.allReady)
        val play = wire(plan.copy(phase = TONE, millis = 2100))
        for (speaker in listOf(a, b)) {
            speaker.receive(play, 16200)
            assertNotNull(speaker.takeTone(16210))
            speaker.receive(play, 16220)
            speaker.played()
            speaker.receive(play, 16230)
            assertNull(speaker.takeTone(16240))
        }
        repeat(50) { round.receive(a.response()!!) }
        assertFalse(round.complete)
        b.receive(wire(plan.copy(phase = POLL)), 33000)
        round.receive(wire(b.response()!!))
        assertTrue(round.complete)
    }

    @Test fun missingOrExpiredCountdownForcesSameStepWithFreshAttempt() {
        for (lost in listOf(true, false)) {
            val a = guest(2)
            a.receive(plan, 1)
            a.receive(plan.copy(step = 2, attempt = 2), 2)
            assertEquals(1, a.step)
            if (!lost) a.receive(plan.copy(phase = TONE, millis = 120), 10)
            assertNull(a.takeTone(200))
            a.receive(plan.copy(phase = POLL), 2500)
            val round = CalibrationBarrier(plan)
            for (id in members) round.receive(CalibrationSignal(id, 1, 1, phase = READY, attempt = 1))
            round.receive(a.response()!!)
            assertTrue(round.missed)
            assertFalse(round.complete)
            val retry = plan.copy(attempt = 2)
            a.receive(retry, 3000)
            a.receive(plan.copy(phase = TONE, millis = 2000), 3010)
            a.receive(plan.copy(phase = POLL), 3020)
            assertNull(a.takeTone(3020))
            assertEquals(READY, a.response()!!.phase)
            a.receive(retry.copy(phase = TONE, millis = 2000), 3100)
            assertNotNull(a.takeTone(3101))
        }
    }

    @Test fun resultRequiresAllRoundsAndStableRosterAndCorrection() {
        val a = guest(2)
        val summary = plan.copy(step = RESULT, attempt = RESULT, gains = emptyMap(), before = 90, after = 10)
        a.receive(summary, 1)
        assertNull(a.plan)
        for (step in 1 until RESULT) {
            val next = plan.copy(step = step, attempt = step)
            a.receive(wire(next), 10)
            a.receive(wire(next.copy(phase = TONE, millis = 1800)), 20)
            assertNotNull(a.takeTone(30))
            a.played()
        }
        a.receive(summary.copy(slots = linkedMapOf(3 to 0, 2 to 0)), 100)
        a.receive(summary.copy(slots = mapOf(2 to 1, 3 to 0)), 110)
        assertEquals(RESULT - 1, a.step)
        a.receive(wire(summary), 120)
        a.receive(summary.copy(phase = CLOSED), 130)
        assertFalse(a.closed)
        a.receive(summary.copy(phase = COMMIT, after = 55), 140)
        assertEquals(READY, a.phase)
        a.receive(wire(summary.copy(phase = COMMIT)), 150)
        assertEquals(COMMIT, wire(a.response()!!).phase)
        a.receive(wire(summary.copy(phase = CLOSED)), 160)
        assertTrue(a.closed)
    }

    @Test fun controlEndpointAndPhaseAreBounded() {
        val addr = CalibrationEndpoint("AAAAAAAAAAAAAAAAAAAAAA", 151)
        val offer = plan.copy(endpoint = addr)
        assertEquals(offer, wire(offer))
        val packet = offer.encode()
        for (length in 0 until packet.size) {
            if (length == packet.size - 9 || length == packet.size - 18) continue
            assertNull(CalibrationSignal.decode(packet.copyOf(length)))
        }
        assertNull(CalibrationSignal.decode(offer.copy(endpoint = addr.copy(psm = 1)).encode()))
        assertNull(CalibrationSignal.decode(offer.copy(phase = TONE).encode()))
        assertNull(CalibrationSignal.decode(plan.encode().apply { this[15] = -1 }))
    }
}
