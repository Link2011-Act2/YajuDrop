package jp.linkserver.yajudrop.transfer.quickshare

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.RemoteException
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.*
import java.io.File
import java.net.SocketTimeoutException
import java.util.UUID

/**
 * Play services permits one advertising service ID per Connections client process. Keep this
 * binding separate from YajuDrop Nearby, and never start this service in the background.
 * All radio operations, including updates from a replaced binding, are serialized on Main.
 */
class QuickShareService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var binding: Binding? = null

    private inner class Binding(
        val owner: Long, val callback: IQuickEvents, val radio: QuickRadio,
    ) : IBinder.DeathRecipient {
        override fun binderDied() {
            scope.launch { if (binding === this@Binding) release() }
        }
    }

    private fun release() {
        val old = binding ?: return
        binding = null
        runCatching { old.callback.asBinder().unlinkToDeath(old, 0) }
        old.radio.close()
    }

    private fun command(owner: Long, block: QuickRadio.() -> Unit) {
        scope.launch {
            val client = binding?.takeIf { it.owner == owner } ?: return@launch
            try {
                client.radio.block()
            } catch (_: RemoteException) {
                release()
            }
        }
    }

    private val binder = object : IQuickRadio.Stub() {
        override fun open(owner: Long, alias: String, callback: IQuickEvents) {
            scope.launch {
                release()
                val radio = QuickRadio(this@QuickShareService, alias, callback)
                val client = Binding(owner, callback, radio)
                binding = client
                try {
                    callback.asBinder().linkToDeath(client, 0)
                    radio.start()
                } catch (_: RemoteException) {
                    release()
                }
            }
        }

        override fun discover(owner: Long, enabled: Boolean) = command(owner) { discover(enabled) }
        override fun stopAdvertising(owner: Long) = command(owner) { stopAdvertising() }
        override fun send(owner: Long, session: Long, endpoint: String, alias: String, directory: String, name: String) =
            command(owner) { send(session, endpoint, alias, directory, name) }
        override fun answer(owner: Long, session: Long, allow: Boolean, directory: String) =
            command(owner) { answer(session, allow, directory) }
        override fun cancel(owner: Long, session: Long) = command(owner) { cancel(session) }
        override fun close(owner: Long) = command(owner) { release() }
    }

    override fun onBind(intent: Intent): IBinder = binder
    override fun onUnbind(intent: Intent): Boolean {
        release()
        return false
    }

    override fun onDestroy() {
        release()
        scope.cancel()
        super.onDestroy()
    }
}

// Only an opaque directory ID crosses Binder. The peer never supplies a local filesystem path.
internal fun File.quickDirectory(id: String) = File(this, UUID.fromString(id).toString()).also {
    require(it.isDirectory && it.canonicalFile.parentFile == canonicalFile)
}
internal fun File.quickFile(index: Int) = File(this, "quick-$index")

internal enum class QuickFailure {
    STOPPED, REJECTED, BUSY, SPACE, TIMEOUT, IDENTITY, PERMISSION, UNSUPPORTED;

    fun exception(): Exception = when (this) {
        STOPPED -> TransferStopped()
        REJECTED -> Rejected()
        BUSY -> Busy()
        SPACE -> NoSpace()
        TIMEOUT -> SocketTimeoutException()
        IDENTITY -> PeerChanged()
        PERMISSION -> SecurityException()
        UNSUPPORTED -> UnsupportedShare()
    }

    companion object {
        fun from(error: Exception) = when (error) {
            is Rejected -> REJECTED
            is Busy -> BUSY
            is NoSpace -> SPACE
            is TimeoutCancellationException, is SocketTimeoutException -> TIMEOUT
            is PeerChanged -> IDENTITY
            is SecurityException -> PERMISSION
            is UnsupportedShare -> UNSUPPORTED
            else -> if (error.message?.contains("ENOSPC") == true) SPACE else STOPPED
        }
    }
}
