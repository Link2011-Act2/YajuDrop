package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

private const val EXTRA_WAIT_MS = 400L

private fun Exception.linkFailure() = this is SocketException || this is SocketTimeoutException ||
    this is EOFException || this is TransferStopped || this is LinkUnavailable

/** Only the selected path may announce a file. Both samples use the same number of bytes. */
internal suspend fun autoSend(
    compare: Boolean,
    animate: suspend () -> Unit,
    sampleLan: suspend () -> Long,
    sendLan: suspend (started: () -> Unit) -> Unit,
    sendQuick: suspend (QuickTrial?) -> Unit,
    select: (Route, Long?, Long?) -> Unit,
) = supervisorScope {
    val trial = QuickTrial()
    val lan = if (compare) async { sampleLan() } else null
    val quick = if (compare) async {
        try { sendQuick(trial) } finally { trial.elapsed.complete(null) }
    } else null
    try {
        animate()
        if (compare) withTimeoutOrNull(EXTRA_WAIT_MS) {
            lan?.join()
            trial.elapsed.join()
        }
        var unreachable = false
        val localTime = if (lan?.isCompleted == true) {
            try {
                lan.await()
            } catch (e: IOException) {
                // Never use a second route to get around a certificate or identity failure.
                if (e is SSLException || !e.linkFailure()) throw e
                unreachable = true
                null
            }
        } else null
        lan?.cancel()
        if (quick?.isCompleted == true) {
            try {
                quick.await()
            } catch (e: IOException) {
                if (!e.linkFailure() && e !is Busy) throw e
                if (unreachable) throw e
            }
        }
        val radioTime = if (trial.elapsed.isCompleted && quick?.isCompleted != true) trial.elapsed.await() else null
        val viaRadio = unreachable || (radioTime != null && (localTime == null || radioTime < localTime))
        suspend fun useQuick() {
            select(Route.QUICK_SHARE, localTime, radioTime)
            if (quick == null) sendQuick(null)
            else {
                trial.selected.complete(Unit)
                quick.await()
            }
        }
        if (viaRadio) {
            try {
                useQuick()
                return@supervisorScope
            } catch (e: LinkUnavailable) {
                if (unreachable) throw e
                // The radio process positively confirmed that it never sent the offer.
            }
        }
        currentCoroutineContext().ensureActive()
        select(Route.LAN, localTime, radioTime)
        val started = AtomicBoolean()
        try {
            sendLan {
                // OkHttp calls this before writing even the first request header.
                if (started.compareAndSet(false, true)) quick?.cancel()
            }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            if (viaRadio || started.get() || !e.linkFailure()) throw e
            useQuick()
        }
    } finally {
        lan?.cancel()
        quick?.cancel()
    }
}
