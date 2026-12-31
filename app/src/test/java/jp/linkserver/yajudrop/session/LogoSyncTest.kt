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
