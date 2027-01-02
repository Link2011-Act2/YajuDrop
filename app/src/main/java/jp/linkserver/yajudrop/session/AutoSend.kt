package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.SocketException
import java.security.cert.CertificateException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

private class RadioReady : CancellationException()

private fun IOException.linkFailure(): Boolean {
    if (generateSequence<Throwable>(this) { it.cause }.any {
        it is SSLException || it is CertificateException || it is PeerChanged || it is Rejected
    }) return false
    return this is SocketException || this is SocketTimeoutException || this is EOFException ||
        this is TransferStopped || this is LinkUnavailable
}

// The receiver times the tail after the first TLS record. Tiny spans may be
// entirely buffered. A legacy ACK includes scheduling and one RTT, so it
// needs a much larger margin before it justifies leaving a working LAN.
internal fun LanSample.coarseRate(): Double {
    val ack = nanos.coerceAtLeast(1)
    val tail = tailNanos.takeIf { it in 1..ack }
    val bytes = if (tail != null) LinkSample.SIZE - LinkSample.WARMUP else LinkSample.SIZE * 8
    return (bytes.toDouble() / MIB * 1e9 / (tail ?: ack)).coerceIn(.02, 500.0)
}

private fun directSaving(bytes: Long, rate: Double, estimate: DirectEstimate, refined: Boolean,
    overlap: Double): Double {
    if (bytes < 8L * MIB || !rate.isFinite() || rate <= 0) return 0.0
    val lan = bytes.toDouble() / MIB / rate
    val direct = estimate.seconds(bytes, overlap)
    // Allow for startup bursts, TCP ramp-up, and uncertainty in a single short read.
    return lan - direct * (if (refined) 1.18 else 1.5) - .35
}

internal fun preferDirect(bytes: Long, rate: Double, estimate: DirectEstimate, refined: Boolean,
    overlap: Double = 0.0) = directSaving(bytes, rate, estimate, refined, overlap) > 0

internal fun shouldRefine(bytes: Long, rate: Double, ackNanos: Long = 0): Boolean {
    if (bytes < 8L * MIB || rate < .65) return false
    // A sub-millisecond tail can be a buffered read. If the whole exchange
    // took over 100 ms, resolve that disagreement even on medium uploads.
    // On large ones a smaller error can already cost several seconds.
    if (bytes >= 24L * MIB && rate > 18 && ackNanos >= 100_000_000L) return true
    if (bytes >= 96L * MIB && ackNanos >= 45_000_000L) return true
    if (rate > 18.0) return false
    // Reserve at most one third of the first estimate for measurement error.
    // At 32 MiB a healthy LAN already beats setup plus the best plausible
    // improvement, even if its sustained rate is somewhat lower.
    val potential = bytes.toDouble() / MIB / (rate * .7) - (2.25 + bytes.toDouble() / MIB / 30)
    return potential > .35
}

// A nearby-only tap may precede the LAN advertisement. Only a failed
// socket open can change routes here, never an ambiguous delivery or refusal.
internal suspend fun nearbyFirst(send: suspend (QuickTrial) -> Unit, recover: suspend () -> Boolean) {
    val trial = QuickTrial()
    trial.selected.complete(Unit)
    try {
        send(trial)
    } catch (failure: LinkUnavailable) {
        currentCoroutineContext().ensureActive()
        if (trial.ready.isCompleted || !recover()) throw failure
    }
}

/** Race only non-offer work. The LAN header callback and the radio gate
 * are the two mutually exclusive points of no return. */
internal suspend fun autoSend(
    bytes: Long,
    compare: Boolean,
    sampleLan: suspend () -> LanSample,
    sendLan: suspend (started: () -> Unit) -> Unit,
    findRadio: suspend () -> Peer?,
    sendRadio: suspend (Peer, QuickTrial) -> Unit,
    selected: (Route, Long?, String) -> Unit,
    hasRadio: () -> Boolean = { true },
    discoveryMs: Long = 4000,
    // Below the comparison threshold BLE only helps on a LAN failure.
    // Larger uploads can repay an earlier parallel handshake.
    headStartMs: Long = when {
        bytes < 8L * MIB -> 320
        bytes < 96L * MIB -> 180
        else -> 60
    },
    trace: (String) -> Unit = {},
    overlap: Double = 0.0,
    preferLan: Boolean = false,
) = supervisorScope {
    val trial = QuickTrial()
    val candidate = CompletableDeferred<Peer?>()
    val probe = if (compare && (preferLan || bytes >= DIRECT_MIN)) async { sampleLan() } else null
    val radio = async(start = CoroutineStart.LAZY) {
        try {
            val peer = findRadio()
            candidate.complete(peer)
            if (peer != null) sendRadio(peer, trial)
        } finally {
            candidate.complete(null)
            trial.ready.complete(null)
        }
    }
    var sample: Long? = null
    suspend fun useRadio(reason: String, failure: IOException? = null) {
        radio.start()
        if (withTimeoutOrNull(discoveryMs) { candidate.await() } == null) {
            if (radio.isCompleted) radio.await()
            throw failure ?: LinkUnavailable()
        }
        currentCoroutineContext().ensureActive()
        if (radio.isCompleted) radio.await()
        selected(Route.NEARBY, sample, reason)
        trial.selected.complete(Unit)
        radio.await()
    }

    try {
        if (probe != null) {
            // A fast LAN does not have to wait for discovery or authentication.
            // A BLE handshake does not prove that a 5 GHz group can form.
            // On high-band Wi-Fi keep a verified LAN even after a slow first burst.
            if (!preferLan && withTimeoutOrNull(headStartMs) { probe.join() } == null) {
                radio.start()
                select<Unit> {
                    probe.onJoin {}
                    trial.ready.onAwait {}
                }
            }
            // A validated hello can beat a pending LAN. If LAN finished at
            // the same instant, still check its result (including identity).
            if (!probe.isCompleted && trial.ready.isCompleted && trial.ready.await() == true) {
                probe.cancel(RadioReady())
            }
            val measured = try {
                probe.await()
            } catch (_: RadioReady) {
                currentCoroutineContext().ensureActive()
                useRadio("radio ready before LAN")
                return@supervisorScope
            } catch (e: IOException) {
                if (!e.linkFailure()) throw e
                useRadio("LAN probe failed", e)
                return@supervisorScope
            }
            sample = measured.nanos
            val available = !preferLan && measured.direct != false && hasRadio() &&
                (!trial.ready.isCompleted || trial.ready.await() == true)
            var rate = measured.coarseRate()
            var refined = false
            try {
                val refine = measured.refine
                if (available && refine != null && shouldRefine(bytes, rate, measured.nanos)) {
                    // Overlap a slow burst only if even a conservative prior
                    // favours Direct. The burst can still overrule it.
                    if (preferDirect(bytes, rate, DirectEstimate(), false, overlap)) radio.start()
                    val tail = try {
                        withTimeoutOrNull(350) { refine() }
                    } catch (e: IOException) {
                        if (!e.linkFailure()) throw e
                        null
                    }
                    if (tail != null && tail > 0) {
                        rate = ((LinkSample.BURST - LinkSample.SIZE).toDouble() / MIB * 1e9 / tail).coerceIn(.02, 500.0)
                        refined = true
                    } else {
                        // The first probe succeeded. An inconclusive optional measurement
                        // must not be mistaken for a LAN outage.
                        trace("sample inconclusive")
                    }
                }
            } finally {
                measured.release()
            }
            val lanSeconds = bytes.toDouble() / MIB / rate
            trace("prediction lan rate=$rate seconds=$lanSeconds refined=$refined available=$available bytes=$bytes")
            // Don't wait for a hello if even an optimistic Direct estimate loses.
            val optimistic = DirectEstimate(fiveChance = .95, fiveRate = 35.0, setup = 2.0)
            val potential = trial.estimate ?: optimistic
            val saving = directSaving(bytes, rate, potential, refined, overlap)
            if (available && saving > 0) {
                radio.start()
                // A marginal win cannot repay a full BLE handshake. Reserve
                // the same uncertainty margin used for the final decision.
                val waitMs = (saving * 1000).toLong().coerceIn(1, 1800)
                trace("radio wait budgetMs=$waitMs")
                if (withTimeoutOrNull(waitMs) { trial.ready.await() } == true) {
                    val estimate = trial.estimate ?: DirectEstimate()
                    val choose = preferDirect(bytes, rate, estimate, refined, overlap)
                    trace("prediction compare lan=$lanSeconds direct=${estimate.seconds(bytes, overlap)} overlap=$overlap chooseDirect=$choose")
                    if (choose) {
                        useRadio("slow LAN, Direct available")
                        return@supervisorScope
                    }
                }
            }
        }
        // This check also covers authentication failures during the
        // slow-LAN grace period. Never treat a changed identity as a race loss.
        if (trial.ready.isCompleted && trial.ready.await() == null) {
            try {
                radio.await()
            } catch (e: IOException) {
                if (!e.linkFailure() && e !is Busy) throw e
            }
        }
        currentCoroutineContext().ensureActive()
        selected(Route.LAN, sample, if (sample != null) "LAN verified" else "LAN first")
        val started = AtomicBoolean()
        try {
            sendLan {
                if (started.compareAndSet(false, true)) {
                    // Close the offer gate immediately. Aborting an in-flight
                    // L2CAP connect can leave an unowned GATT slot on Android.
                    // Let it finish and close without TLS, in parallel with LAN.
                    trial.selected.cancel()
                    // The existing socket deadline and the finally block below
                    // bound its lifetime even if connect() stalls.
                    if (!trial.opening.get()) radio.cancel()
                }
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            if (started.get() || !e.linkFailure()) throw e
            useRadio("LAN failed before headers", e)
        }
    } finally {
        probe?.cancel()
        radio.cancel()
    }
}
