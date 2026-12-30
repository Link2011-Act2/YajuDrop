package jp.linkserver.yajudrop.transfer.quickshare

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class NearbyExtraTest {
    private val id = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16))
    @Test fun namesAndFinalAnglesSurviveSequenceWrap() {
        for (name in listOf("Nothing Phone (4a)", "機".repeat(32), "🌏".repeat(16))) {
            val hint = NearbyExtra(id, name, 32768, -90f, true)
            assertEquals(hint.copy(sequence = 0, angle = 270f), NearbyExtra.decode(hint.encode()))
            val idle = NearbyExtra(id, name, 2, null)
            assertEquals(idle, NearbyExtra.decode(idle.encode()))
        }
    }

    @Test fun releaseTimeWrapsButIgnoresUnrelatedClocks() {
        val release = NearbyExtra(id, "Phone", 5, 180f, true, 23950)
        assertEquals(150, release.releaseDelay(24100))
        assertEquals(0, release.releaseDelay(23000))
    }

    @Test fun malformedDataCannotBecomeAnAngleOrName() {
        assertNull(NearbyExtra.decode(ByteArray(20)))
        assertNull(NearbyExtra.decode(ByteArray(119)))
        val bytes = NearbyExtra(id, "ABC", 2, 10f).encode()
        assertNull(NearbyExtra.decode(bytes.clone().apply { this[18] = -2 }))
        assertNull(NearbyExtra.decode(bytes.clone().apply { this[22] = -1 }))
    }
}
