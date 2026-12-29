package jp.linkserver.yajudrop.transfer

import android.content.Context
import com.google.android.gms.nearby.connection.Payload
import kotlinx.coroutines.*

// The provider can block on disk. Let cleanup outlive a radio binding, without
// retaining a transfer, Activity or Service. One queue per application process.
private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

/** Only for received payloads. An outgoing URI can be the user's original file. */
internal fun Payload.releaseReceived(context: Context) {
    val uri = if (type == Payload.Type.FILE) asFile()?.asUri() else null
    runCatching { close() }
    if (uri != null) {
        val resolver = context.applicationContext.contentResolver
        cleanup.launch { runCatching { resolver.delete(uri, null, null) } }
    }
}
