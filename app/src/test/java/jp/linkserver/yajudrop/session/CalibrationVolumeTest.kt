package jp.linkserver.yajudrop.session

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CalibrationVolumeTest {
    private var level = 1
    private val writes = mutableListOf<Int>()

    private fun volume(max: Int = 16) = CalibrationVolume(0..max, { level }) {
        writes += it
        level = it
    }

    @Test fun waitingAndDecliningNeverChangeTheVolume() {
        volume().close()
        assertTrue(writes.isEmpty())
    }

    @Test fun leavingTheScreenRestoresVolumeAndDiscardsLateAudioCallbacks() {
        val volume = volume()
        volume.prepare(1, 60)
        volume.close()
        assertThrows(IllegalStateException::class.java) { volume.prepare(2, 100) }
        assertEquals(listOf(8, 1), writes)
    }

    @Test fun boostOnlyAfterSaturationAndHoldTheSameLevelForVerification() {
        volume().use {
            it.prepare(1, 60)
            assertEquals(8, level)
            it.prepare(2, 100)
            it.prepare(2, 100)
            assertEquals(10, level)
            it.prepare(3, 100)
            assertEquals(12, level)
            for (step in 4..12) it.prepare(step, 100)
            assertEquals(12, level)
            it.close()
            assertEquals(1, level)
        }
        assertEquals(listOf(8, 10, 12, 1), writes)
    }

    @Test fun adequateLevelDoesNotRaiseSystemVolumeAgain() {
        level = 137
        volume(160).use {
            it.prepare(1, 60)
            it.prepare(2, 81)
            it.prepare(3, 78)
            assertEquals(80, level)
        }
        assertEquals(listOf(80, 137), writes)
    }

    @Test fun cancellationRestoresMute() = runBlocking {
        level = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            volume(15).use {
                it.prepare(1, 60)
                awaitCancellation()
            }
        }
        assertEquals(8, level)
        job.cancelAndJoin()
        assertEquals(0, level)
    }

    @Test fun restoreEvenOnFailureAfterALateJoin() {
        assertThrows(IllegalStateException::class.java) {
            volume().use {
                it.prepare(4, 100)
                assertEquals(8, level)
                error("measurement failed")
            }
        }
        assertEquals(1, level)
    }
}
