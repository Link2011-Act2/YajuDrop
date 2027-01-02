package jp.linkserver.yajudrop.transfer.quickshare

import jp.linkserver.yajudrop.transfer.Rejected
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BleDecisionTest {
    @Test fun disconnectWithdrawsOfferBeforeAndAfterSenderApproval() = runBlocking {
        for (approved in listOf(false, true)) {
            val decision = CompletableDeferred<String?>()
            val error = runCatching {
                withTimeout(3000) {
                    whileDeciding(decision, { if (!approved) throw EOFException() },
                        { fail("Unexpected answer") }, { waiting ->
                            assertTrue(waiting())
                            throw EOFException()
                        }, {}) { fail("Unexpected transfer") }
                }
            }.exceptionOrNull()
            assertTrue(error.toString(), error is EOFException)
            assertFalse(decision.isCompleted)
        }
    }

    @Test fun refusalIsDeliveredBeforeClosingTheSocket() = runBlocking {
        val decision = CompletableDeferred<String?>()
        val answered = CountDownLatch(1)
        var aborted = false
        val error = runCatching {
            whileDeciding(decision, {}, { assertFalse(it); answered.countDown() }, {
                decision.complete(null)
                assertTrue(answered.await(3, TimeUnit.SECONDS))
                throw EOFException()
            }, { aborted = true }) { fail("Unexpected transfer") }
        }.exceptionOrNull()
        assertTrue(error.toString(), error is Rejected)
        assertFalse(aborted)
    }

    @Test fun rejectionInterruptsPendingRead() = runBlocking {
        val decision = CompletableDeferred<String?>()
        val closed = CountDownLatch(1)
        var response: Boolean? = null
        val error = runCatching {
            whileDeciding(decision, {
                decision.complete(null)
                assertTrue(closed.await(3, TimeUnit.SECONDS))
            }, { response = it }, {}, { closed.countDown() }) { fail("Unexpected transfer") }
        }.exceptionOrNull()
        assertTrue(error.toString(), error is Rejected)
        assertEquals(false, response)
        assertEquals(0L, closed.count)
    }

    @Test fun approvalWaitsForBothPeersAndKeepsStreamUsable() = runBlocking {
        val decision = CompletableDeferred<String?>()
        val answered = CountDownLatch(1)
        val result = withTimeout(3000) {
            whileDeciding(decision, {}, { assertTrue(it); answered.countDown() }, { waiting ->
                assertTrue(waiting())
                decision.complete("destination")
                assertTrue(answered.await(3, TimeUnit.SECONDS))
                assertFalse(waiting())
            }, {}) { it }
        }
        assertEquals("destination", result)
    }

    @Test fun disconnectStopsAnOrphanedDirectRead() = runBlocking {
        val stopped = CountDownLatch(1)
        val error = runCatching {
            receivePayload({ stopped.countDown() }, { throw EOFException() }, {}) {
                assertTrue(stopped.await(3, TimeUnit.SECONDS))
                throw EOFException()
            }
        }.exceptionOrNull()
        assertTrue(error.toString(), error is EOFException)
    }

    @Test fun bleOnlyHasOneReaderUntilAcknowledgement() = runBlocking {
        var staged = false
        var observed = false
        receivePayload(null, { assertTrue(staged); observed = true }, {}) { staged = true }
        assertTrue(observed)
    }

    @Test fun recoveryOnlyReleasesOurOwnEmptyGroup() {
        val name = "DIRECT-0123456789abcdef"
        assertTrue(abandonedGroup(name, name, true, true))
        assertFalse(abandonedGroup(name, name, true, false))
        assertFalse(abandonedGroup(name, name, false, true))
        assertFalse(abandonedGroup(name, "DIRECT-fedcba9876543210", true, true))
        assertFalse(abandonedGroup(name, null, true, true))
        assertFalse(abandonedGroup("", "", true, true))
    }

    @Test fun receiverAllowsLegacyProbeAndSelection() {
        assertTrue(LEGACY_PROBE_MS > 11_000L)
    }
}
