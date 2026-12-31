package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.quickshare.LogoSignal
import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class LogoSyncTest {
    @Test fun onlyRapidTapsAccumulate() {
        val taps = LogoTaps()
        repeat(18) { assertEquals(it + 1, taps.tap(it * 200L)) }
        assertEquals(1, taps.tap(3601))
        repeat(18) { assertEquals(it + 2, taps.tap(3701 + it * 100L)) }
        assertEquals(19, LogoTaps.TARGET)
        assertEquals(1, taps.tap(5501))
    }

    @Test fun differentUptimesAndVariableRadioDelay() {
        val host = LogoSync.lead(1000)
        val first = host.signal(1000)!!
        val one = LogoSync.follow(first, 10_080)
        val two = LogoSync.follow(first, 40_130)
        host.receive(one.signal(10_150)!!, 1180)
        host.receive(two.signal(40_200)!!, 1210)
        val next = host.signal(1250)!!
        one.receive(next, 10_280)
        two.receive(next, 40_260)
        assertEquals(host.start + 9_000, one.start)
        assertEquals(host.start + 39_000, two.start)
        // Delivery of slower duplicates or an unrelated session cannot push playback back.
        one.receive(next, 10_380)
        one.receive(next.copy(token = next.token + 1, millis = 1), 10_400)
        assertEquals(12_200L, one.start)
        assertNull(one.signal(one.start))
        assertNull(host.signal(host.start))
    }

    @Test fun oneWayOnlyUsesEarliestDeadline() {
        val first = LogoSignal(12, 1800)
        val follower = LogoSync.follow(first, 5000)
        follower.receive(first.copy(millis = 1500), 5230)
        follower.receive(first.copy(millis = 1400), 5450)
        assertEquals(6730L, follower.start)
    }

    @Test fun legacyCountdownCanStartAndThenRefineWithExtendedReply() {
        val id = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16) { it.toByte() })
        val host = LogoSync.lead(1_000)
        val packet = host.signal(1_100)!!.countdown(id)
        assertEquals(13, packet.size)
        val first = LogoSignal.fromPeer(packet, setOf(id))!!
        val follower = LogoSync.follow(first, 10_112)
        assertEquals(12_212L, follower.start)
        host.receive(follower.signal(10_200)!!, 1_207)
        val next = host.signal(1_300)!!.encode(id)
        follower.receive(LogoSignal.fromPeer(next, setOf(id))!!, 10_306)
        assertEquals(13L, follower.roundTrip)
        assertEquals(12_199_500_000L, follower.startNanos)
        // A delayed, one-way repeat must not discard a completed round trip.
        follower.receive(first, 10_400)
        assertEquals(12_199_500_000L, follower.startNanos)
    }

    @Test fun countdownNeedsOneKnownPeerAndAValidDeadline() {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val id = encoder.encodeToString(ByteArray(16))
        val other = encoder.encodeToString(ByteArray(16).apply { this[15] = 1 })
        val collision = encoder.encodeToString(ByteArray(16).apply { this[0] = 1 })
        val signal = LogoSignal(-7, 2200, replies = mapOf(123 to 2100))
        val packet = signal.countdown(id)
        assertNull(LogoSignal.fromPeer(packet, emptySet()))
        assertNull(LogoSignal.fromPeer(packet, setOf(other)))
        assertNull(LogoSignal.fromPeer(packet, setOf(id, collision)))
        assertNull(LogoSignal.fromPeer(signal.encode(id), setOf(collision)))
        assertNull(LogoSignal.fromPeer(packet.copyOf(12), setOf(id)))
        for (invalid in listOf(-1, 0, 2201)) {
            assertNull(LogoSignal.fromPeer(signal.copy(millis = invalid).countdown(id), setOf(id)))
        }
        assertEquals(LogoSignal(-7, 2200), LogoSignal.fromPeer(packet, setOf(id, other)))
        assertEquals(signal, LogoSignal.fromPeer(signal.encode(id), setOf(id, other)))
    }

    @Test fun validateSignalsBeforeUsingTimes() {
        val id = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16))
        val countdown = LogoSignal(-1, 2000, replies = mapOf(10 to 2090, 5 to 2110))
        for (packet in listOf(countdown, LogoSignal(10, 0, probe = 15))) {
            assertEquals(id to packet, LogoSignal.decode(packet.encode(id)))
            assertNull(LogoSignal.decode(packet.encode(id).dropLast(1).toByteArray()))
        }
        assertNull(LogoSignal.decode(countdown.copy(millis = -1).encode(id)))
        assertNull(LogoSignal.decode(countdown.copy(millis = 2201).encode(id)))
        assertNull(LogoSignal.decode(countdown.copy(probe = 3).encode(id)))
        assertNull(LogoSignal.decode(countdown.copy(replies = mapOf(1 to 6000)).encode(id)))
    }
}
