package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationLobby
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationPhase
import jp.linkserver.yajudrop.transfer.quickshare.LogoSignal
import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class SpeakerCalibrationTest {
    @Test fun previousRoundBoundsResistSlowBleScansButCanBeRefined() {
        fun countdown(step: Int, ms: Int, reply: Int) =
            LogoSignal(step, ms, replies = mapOf(31 to reply))
        val first = LogoSync.follow(countdown(1, 2000, 0), 1000, 31)
        first.receive(countdown(1, 1900, 1996), 1100)
        val next = LogoSync.follow(countdown(2, 2000, 0), 5030, 31)
        next.continueFrom(first, 4000)
        assertEquals(6998L, next.start)
        next.receive(countdown(2, 1899, 1968), 5100)
        assertEquals(6998500000L, next.startNanos)
        val late = LogoSync.follow(countdown(3, 1900, 0), 9300, 31)
        late.continueFrom(next, 100)
        assertEquals(11200L, late.start)
    }

    @Test fun firstOpenerHostsEvenWithHigherIdAndADifferentUptime() {
        val first = CalibrationLobby(81, 300_000)
        val second = CalibrationLobby(31, 10_000)
        first.see(second.announcement(10_100, "B"), 302_120)
        second.see(first.announcement(302_100, "A"), 10_120)
        assertFalse(first.canStart)
        assertEquals(81, second.host)
        first.see(second.announcement(10_250, "B"), 302_270)
        assertTrue(first.canStart)
        assertFalse(second.canStart)
        assertEquals(listOf(31), first.peers)
    }

    @Test fun guestsOnlyJoinTheHostTheyAcceptedAndNeverTakeOver() {
        val host = CalibrationLobby(89, 500)
        val guest = CalibrationLobby(14, 1000, 89)
        val other = CalibrationLobby(1, 0)
        val reply = guest.announcement(1010, "guest")
        assertFalse(reply.invitation)
        other.see(reply, 2000)
        assertFalse(other.canStart)
        host.see(reply, 2000)
        host.see(reply, 2200)
        assertEquals(2, host.count)
        guest.see(other.announcement(80_000, "Other"), 2100)
        assertEquals(89, guest.host)
        val signal = CalibrationSignal(89, 89, 1, slots = mapOf(14 to 0), gains = mapOf(14 to 60),
            phase = CalibrationPhase.READY, attempt = 1)
        assertTrue(guest.accepts(signal))
        assertFalse(guest.accepts(signal.copy(step = 2)))
        assertFalse(guest.accepts(signal.copy(phase = CalibrationPhase.TONE)))
        assertFalse(guest.accepts(signal.copy(sender = 1, host = 1)))
        assertFalse(guest.accepts(signal.copy(slots = mapOf(2 to 0))))
        assertTrue(guest.active(18_000))
        assertTrue(host.active(18_000))
        assertTrue(host.canStart)
        assertFalse(guest.active(70_000))
        assertFalse(guest.canStart)
        assertTrue(host.active(70_000))
        assertFalse(host.canStart)
    }

    @Test fun guestLeavingLobbyDoesNotBlockStartOrRejoinViaDelayedAdvertisement() {
        val lobby = CalibrationLobby(10, 0)
        val joined = CalibrationSignal(11, 10)
        lobby.see(joined, 100)
        lobby.see(CalibrationSignal(12, 10), 150)
        lobby.see(joined.copy(step = CalibrationSignal.CANCELLED), 300)
        lobby.see(joined, 200)
        assertEquals(listOf(12), lobby.peers)
        assertTrue(lobby.canStart)
    }

    @Test fun inviteIsDistinctFromOldVotesAndMeasurementTraffic() {
        val host = CalibrationLobby(98, 120)
        val invite = host.announcement(95_321, "測定端末")
        assertEquals(invite, CalibrationSignal.decode(invite.encode()))
        assertTrue(invite.invitation)
        assertNull(CalibrationSignal.decode(invite.encode().dropLast(1).toByteArray()))
        assertNull(CalibrationSignal.decode(invite.copy(count = 0).encode()))
        assertNull(CalibrationSignal.decode(invite.copy(age = -1).encode()))
        assertNull(CalibrationSignal.decode(invite.copy(name = "不正\nな名前").encode()))
        val join = CalibrationSignal(1, 98).encode()
        assertNull(CalibrationSignal.decode(join.apply { this[8] = 0 }))
    }

    private fun capture(start: Int, offsets: List<Int>): ShortArray {
        val noise = Random(19)
        val samples = ShortArray(start + 48 * 200 * offsets.size) { noise.nextInt(-150, 151).toShort() }
        offsets.forEachIndexed { slot, offset ->
            val at = start + slot * 48 * 200 + offset
            for (i in SpeakerTest.sweep.indices) {
                val value = (SpeakerTest.sweep[i] * 16000).toInt() / (slot + 1)
                samples[at + i] = (samples[at + i] + value).toShort()
            }
        }
        return samples
    }

    @Test fun inputLatencyAndPositionDoNotChangeTheRelativeMeasurement() {
        val offsets = listOf(0, -413, 257)
        for (start in listOf(1357, 22014)) {
            assertEquals(offsets, SpeakerTest.offsets(capture(start, offsets), 3))
        }
    }

    @Test fun checkLevelsInSpeakerOrderAndOnlyAttenuateTheTestClip() {
        val offsets = listOf(0, 240, -372)
        val row = SpeakerTest.capture(capture(22014, offsets), offsets.size)!!
        assertEquals(offsets, row.offsets)
        val gains = row.levels.map { it.adjustedGain(60) }
        assertTrue(gains[0] < 60)
        assertTrue(gains[0] < gains[1] && gains[1] < gains[2])
        assertEquals(100, SpeakerTest.Level(50, 200).adjustedGain(60))
        assertEquals(60, SpeakerTest.Level(2000, 7000).adjustedGain(60))
        assertEquals(99, SpeakerTest.Level(2000, 7000).adjustedGain(100))
        assertTrue(SpeakerTest.Level(8500, 32768).adjustedGain(60) <= 15)
    }

    @Test fun relativeDelayUsesPairwiseMediansWhenDifferentSpeakersJitter() {
        val noisy = listOf(listOf(0, 100, 200), listOf(0, 100, 200), listOf(0, 350, 450),
            listOf(0, -100, 200), listOf(0, 100, -200))
        assertEquals(listOf(100, 0, -100), SpeakerTest.corrections(noisy))
    }

    @Test fun rejectSilenceMissingUnexpectedAndMisplacedTones() {
        assertNull(SpeakerTest.offsets(ShortArray(96000), 3))
        assertNull(SpeakerTest.offsets(capture(20000, listOf(0, 400)), 3))
        assertNull(SpeakerTest.offsets(capture(20000, listOf(0, 400, 600)), 2))
        assertNull(SpeakerTest.offsets(capture(20000, listOf(0, SpeakerTest.LIMIT + 1)), 2))
    }

    @Test fun echoesBelowTheDirectPeaksDoNotAddSpeakers() {
        val offsets = listOf(0, 420, 215)
        val samples = capture(10000, offsets)
        val random = Random(5)
        for (i in SpeakerTest.sweep.indices) {
            samples[13000 + i] = (SpeakerTest.sweep[i] * 1500 + random.nextInt(-2400, 2401)).toInt().toShort()
        }
        assertEquals(offsets, SpeakerTest.offsets(samples, 3))
    }

    @Test fun rangingChecksEchoAgainstItsOwnSlotRatherThanADistantSpeaker() {
        val offsets = listOf(0, 420, 215, -130)
        fun recording(extra: Int, amplitude: Int): ShortArray {
            val pcm = capture(10000, offsets)
            val noise = Random(9)
            val last = 10000 + 3 * SpeakerTest.STEP + offsets.last()
            for (i in SpeakerTest.sweep.indices) {
                pcm[last + i] = (SpeakerTest.sweep[i] * 1600 + noise.nextInt(-2300, 2301)).toInt().toShort()
                pcm[extra + i] = (SpeakerTest.sweep[i] * amplitude + noise.nextInt(-2300, 2301)).toInt().toShort()
            }
            return pcm
        }
        val echo = recording(12400, 1400)
        assertNull(SpeakerTest.capture(echo, 4))
        assertEquals(offsets, SpeakerTest.capture(echo, 4, ranging = true)?.offsets)
        // An early competitor or an extra full-strength chirp is not a late echo.
        assertNull(SpeakerTest.capture(recording(7600, 1400), 4, ranging = true))
        assertNull(SpeakerTest.capture(recording(12400, 15000), 4, ranging = true))
        assertNull(SpeakerTest.capture(capture(10000, offsets), 3, ranging = true))
    }

    @Test fun lateSpeakersAdvanceAndAnOutlierDoesNotSetTheCorrection() {
        val baseline = listOf(listOf(0, -600, 300), listOf(0, -600, 300), listOf(0, 1200, -80))
        val correction = SpeakerTest.corrections(baseline)
        assertEquals(listOf(-150, 450, -450), correction)
        assertEquals(900, SpeakerTest.spread(baseline))
        val verified = baseline.map { row -> row.zip(correction) { a, b -> a + b } }
        assertEquals(0, SpeakerTest.spread(verified))
    }

    @Test fun wirePreservesSlotOrderAndRejectsInvalidRanges() {
        val request = CalibrationSignal(27, 27, 9, 1200, linkedMapOf(90 to -141, 6 to 448), mapOf(6 to 2142),
            age = 132_050, gains = mapOf(90 to 41, 6 to 100))
        val result = request.copy(step = CalibrationSignal.RESULT, age = 0, before = 800, after = 73)
        val cancel = CalibrationSignal(6, 27, CalibrationSignal.CANCELLED)
        for (signal in listOf(CalibrationSignal(16, 27), CalibrationSignal(6, 27, 2, 85), request, result, cancel)) {
            val copy = CalibrationSignal.decode(signal.encode())
            assertEquals(signal, copy)
            assertEquals(signal.slots.keys.toList(), copy!!.slots.keys.toList())
            assertNull(CalibrationSignal.decode(signal.encode().dropLast(1).toByteArray()))
        }
        assertNull(CalibrationSignal.decode(request.copy(slots = mapOf(27 to 0)).encode()))
        assertNull(CalibrationSignal.decode(request.copy(slots = mapOf(6 to SpeakerTest.LIMIT + 1)).encode()))
        assertNull(CalibrationSignal.decode(request.copy(millis = -1).encode()))
        assertNull(CalibrationSignal.decode(request.copy(step = 55).encode()))
        assertNull(CalibrationSignal.decode(request.copy(gains = mapOf(90 to 101)).encode()))
        assertNull(CalibrationSignal.decode(request.copy(host = 1).encode()))
    }
}
