package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.quickshare.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class AcousticRangingTest {
    // Synthetic microphones have different recording origins and different travel times.
    private fun arrivals(x: List<Int>, delays: List<Int>) = x.indices.map { mic ->
        val samples = x.indices.map { source ->
            1300 + mic * 177 + source * SpeakerTest.STEP + delays[source] + abs(x[source] - x[mic])
        }
        samples.mapIndexed { source, sample -> sample - samples.first() - source * SpeakerTest.STEP }
    }

    @Test fun distanceAndEmissionTimeAreIndependentOfEachOtherAndRecordingOrigin() {
        val x = listOf(40, 20, 60, 0)
        val delays = listOf(0, 473, -145, 41)
        val take = AcousticRanging.take(arrivals(x, delays))!!
        val layout = AcousticRanging.layout(listOf("a", "b", "c", "d"), List(3) { take })!!
        assertEquals(delays, AcousticRanging.emissions(layout, take))
        assertEquals(listOf(143, 143, 286, 286, 143, 429), take.ranges)
        val correction = SpeakerTest.corrections(List(5) { AcousticRanging.emissions(layout, take)!! })
        val corrected = delays.zip(correction, Int::plus)
        val after = AcousticRanging.take(arrivals(x, corrected))!!
        assertEquals(take.ranges, after.ranges)
        val times = AcousticRanging.emissions(layout, after)!!
        assertEquals(listOf(0, 0, 0, 0), times)
        // No delay should be applied to synchronized speakers at different distances.
        assertEquals(listOf(0, 0, 0, 0), SpeakerTest.corrections(listOf(times)))
    }

    @Test fun realSweepDetectorFeedsTwoWayTiming() {
        val x = listOf(0, 75, 32)
        val delays = listOf(0, -430, 200)
        val rows = arrivals(x, delays).mapIndexed { i, offsets ->
            val pcm = ShortArray(SpeakerTest.STEP * 4)
            for ((j, frames) in offsets.withIndex()) {
                val start = 1500 + 625 * i + j * SpeakerTest.STEP + frames
                for (k in SpeakerTest.sweep.indices) pcm[start + k] = (SpeakerTest.sweep[k] * 9500).toInt().toShort()
            }
            SpeakerTest.offsets(pcm, 3)!!
        }
        val take = AcousticRanging.take(rows)!!
        val layout = AcousticRanging.layout(listOf("a","b","c"), List(3) { take })!!
        assertEquals(delays, AcousticRanging.emissions(layout, take))
        assertEquals(listOf(536, 229, 307), take.ranges)
    }

    @Test fun strongerDelayedPathBetweenTwoDevicesDoesNotStretchTheLayout() {
        val delays = listOf(0, -120, 245, 680)
        val rows = arrivals(listOf(36, 0, 64, 21), delays)
        fun detect(mic: Int, ranging: Boolean): List<Int> {
            val samples = ShortArray(SpeakerTest.STEP * 5)
            fun put(at: Int, gain: Int) {
                for (k in SpeakerTest.sweep.indices) {
                    samples[at + k] = (samples[at + k] + SpeakerTest.sweep[k] * gain).toInt().toShort()
                }
            }
            for ((speaker, offset) in rows[mic].withIndex()) {
                val at = 3000 + speaker * SpeakerTest.STEP + offset
                val echo = (mic == 1 && speaker == 2) || (mic == 2 && speaker == 1)
                put(at, if (echo) 5600 else 12000)
                if (echo) put(at + (if (mic == 1) 440 else 446), 12000)
                else put(at - 260, 450) // weak noise must not pull the detection forward
            }
            return SpeakerTest.capture(samples, 4, ranging)!!.offsets
        }
        val loudest = rows.indices.map { detect(it, false) }
        val names = listOf("a", "b", "c", "d")
        assertNull(AcousticRanging.layout(names, List(3) { AcousticRanging.take(loudest)!! }))
        val recovered = rows.indices.map { detect(it, true) }
        assertEquals(rows, recovered)
        val take = AcousticRanging.take(recovered)!!
        val layout = AcousticRanging.layout(names, List(3) { take })!!
        assertEquals(457, layout.distance(1, 2))
        assertEquals(delays, AcousticRanging.emissions(layout, take))
    }

    @Test fun rejectsMissingInconsistentAndUnstableObservations() {
        assertNull(AcousticRanging.take(listOf(listOf(0, 120), emptyList())))
        assertNull(AcousticRanging.take(listOf(listOf(0, 0), listOf(0, 1000))))
        val names = listOf("a", "b", "c")
        fun take(vararg mm: Int) = AcousticRanging.Take(emptyList(), mm.toList())
        val ok = take(300, 500, 400)
        val echo = take(1900, 500, 400)
        assertNull(AcousticRanging.layout(names, List(5) { take(0, 0, 0) }))
        assertEquals(ok.ranges, AcousticRanging.layout(names, listOf(ok, echo, ok, ok))!!.ranges)
        assertNull(AcousticRanging.layout(names, listOf(ok, echo, take(1100, 500, 400))))
        assertNull(AcousticRanging.layout(names, listOf(echo, echo, echo)))
    }

    @Test fun oneMissingMicrophoneNeverCreatesARangeButCanStillVerifyTiming() {
        val x = listOf(0, 20, 40, 60)
        val delays = listOf(0, 220, -100, 300)
        val rows = arrivals(x, delays)
        val names = listOf("a", "b", "c", "d")
        val missing = AcousticRanging.take(rows.mapIndexed { i, row -> if (i == 1) emptyList() else row })!!
        assertNull(AcousticRanging.layout(names, List(5) { missing }))
        val layout = AcousticRanging.layout(names, List(3) { AcousticRanging.take(rows)!! } + missing)!!
        assertEquals(delays, AcousticRanging.emissions(layout, missing))
        val moved = AcousticRanging.take(arrivals(listOf(0, 20, 40, 120), delays))!!
        assertNull(AcousticRanging.emissions(layout, moved))
    }

    @Test fun singleEchoNeedsThreeIndependentConsistentMicrophones() {
        val delays = listOf(0, 220, -100, 300)
        val rows = arrivals(listOf(0, 20, 40, 60), delays)
        val layout = AcousticRanging.layout(listOf("a", "b", "c", "d"),
            List(3) { AcousticRanging.take(rows)!! })!!
        fun estimate(vararg changes: Pair<Int, List<Int>>): List<Int>? {
            val trial = rows.toMutableList()
            for ((i, row) in changes) trial[i] = row
            return AcousticRanging.emissions(layout, AcousticRanging.take(trial)!!)
        }
        val echo = 1 to rows[1].mapIndexed { j, t -> if (j == 2) t + 72 else t }
        assertEquals(delays, estimate(echo))
        assertNull(estimate(echo, 3 to emptyList()))
        assertNull(estimate(echo, 2 to rows[2].mapIndexed { j, t -> if (j == 1) t + 72 else t }))
        assertNull(estimate(echo, 3 to rows[3].mapIndexed { j, t -> if (j == 2) t + 72 else t }))
    }

    @Test fun reconstructsRectangleAndLineUpToReflection() {
        val rectangle = SpeakerLayout(listOf("a","b","c","d"), listOf(300, 400, 500, 500, 400, 300))
        val line = rectangle.copy(ranges = listOf(150, 300, 450, 150, 300, 150))
        for (layout in listOf(rectangle, line, SpeakerLayout(listOf("a","b"), listOf(120)))) {
            val points = layout.positions()
            for (i in points.indices) for (j in points.indices) {
                assertEquals(layout.distance(i,j).toDouble(),
                    hypot(points[i].x - points[j].x, points[i].y - points[j].y), 1.0)
            }
        }
    }

    @Test fun separateConsentAndCompactResultPackets() {
        val host = CalibrationLobby(1, 0, advanced = true)
        val invite = host.announcement(500, "親")
        assertEquals(invite, CalibrationSignal.decode(invite.encode()))
        val basic = CalibrationLobby(2, 2000)
        basic.see(invite, 2010)
        assertEquals(2, basic.host)
        host.see(CalibrationSignal(3, 1), 600)
        assertFalse(host.canStart)
        val response = CalibrationLobby(4, 120, 1, true).announcement(620, "子")
        host.see(CalibrationSignal.decode(response.encode())!!, 630)
        assertEquals(listOf("子"), host.names)
        val plan = CalibrationSignal(1, step = 1, slots = mapOf(4 to 0), gains = mapOf(4 to 60),
            phase = CalibrationPhase.READY, attempt = 1, advanced = true)
        assertFalse(CalibrationLobby(4, 120, 1).accepts(plan))
        for (n in 2..AcousticRanging.MAX_DEVICES) {
            val labels = List(n) { "端末" }
            val layout = SpeakerLayout(labels, List(n * (n - 1) / 2) { 140 + it })
            val result = plan.copy(step = CalibrationSignal.RESULT, slots = (2..n).associateWith { 0 },
                gains = emptyMap(), layout = layout, endpoint = CalibrationEndpoint("AAAAAAAAAAAAAAAAAAAAAA", 151))
            val bytes = result.encode()
            assertTrue(bytes.size <= 230)
            assertEquals(result, CalibrationSignal.decode(bytes))
            for (k in bytes.indices) assertNull(CalibrationSignal.decode(bytes.copyOf(k)))
        }
    }

    @Test fun stalledInviteCanRefreshWhileStillBoundToItsHost() {
        val guest = CalibrationLobby(2, 100, 1, true)
        val host = CalibrationLobby(1, 0, advanced = true)
        assertFalse(host.awaitingHost(9000))
        assertFalse(guest.awaitingHost(8000))
        assertTrue(guest.awaitingHost(9000))
        assertTrue(guest.active(9000))
        guest.see(host.announcement(10000, "Host"), 10000)
        assertFalse(guest.awaitingHost(10001))
        assertEquals(1, guest.host)
    }

    @Test fun retryAtEndOfBaselineDiscardsPreviousObservations() {
        val guest = CalibrationGuest(2, 1, listOf(2))
        fun plan(step: Int, attempt: Int) = CalibrationSignal(1, step = step, slots = mapOf(2 to 0),
            gains = mapOf(2 to 60), phase = CalibrationPhase.READY, attempt = attempt, advanced = true)
        val last = CalibrationSignal.BASELINE
        for (step in 1..last) {
            val round = plan(step, step)
            guest.receive(round, 10)
            guest.receive(round.copy(phase = CalibrationPhase.TONE, millis = 1000), 11)
            assertNotNull(guest.takeTone(12))
            guest.played(listOf(0, 250))
        }
        val retry = plan(last, last + 1)
        guest.receive(retry, 13)
        assertEquals(last, guest.step)
        assertEquals(CalibrationPhase.READY, guest.phase)
        assertTrue(guest.response()!!.offsets.isEmpty())
        guest.receive(plan(last, last).copy(phase = CalibrationPhase.TONE, millis = 1000), 14)
        assertNull(guest.takeTone(15))
        guest.receive(retry.copy(phase = CalibrationPhase.TONE, millis = 1000), 16)
        assertNotNull(guest.takeTone(17))
        guest.played(listOf(0, 5))
        assertEquals(listOf(0, 5), guest.response()!!.offsets)
        guest.receive(plan(last + 1, last + 2), 18)
        assertEquals(last + 1, guest.step)
    }

    @Test fun observationsMustMatchTheSameRound() {
        val plan = CalibrationSignal(1, step = 2, slots = mapOf(2 to 0), gains = mapOf(2 to 60),
            phase = CalibrationPhase.READY, attempt = 3, advanced = true)
        val round = CalibrationBarrier(plan)
        val ready = CalibrationSignal(2, 1, step = 2, phase = CalibrationPhase.READY, attempt = 3, advanced = true)
        round.receive(ready.copy(advanced = false))
        assertFalse(round.allReady)
        round.receive(ready)
        val data = ready.copy(phase = CalibrationPhase.PLAYED, offsets = listOf(0, -450))
        round.receive(data.copy(attempt = 2))
        round.receive(data.copy(offsets = listOf(0, 7, 8)))
        assertFalse(round.complete)
        round.receive(CalibrationSignal.decode(data.encode())!!)
        assertTrue(round.complete)
        assertEquals(listOf(data.offsets), round.observations())
        assertNull(CalibrationSignal.decode(data.copy(offsets = listOf(0, 5000)).encode()))
    }
}
