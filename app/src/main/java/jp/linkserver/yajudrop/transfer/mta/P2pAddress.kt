package jp.linkserver.yajudrop.transfer.mta

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import androidx.annotation.Keep
import kotlinx.coroutines.*
import rikka.shizuku.Shizuku
import java.net.NetworkInterface
import kotlin.system.exitProcess

/** Runs only in the short-lived Shizuku user service. No caller-supplied interface or command. */
@Keep
class P2pAddress : IP2pAddress.Stub() {
    override fun destroy() = exitProcess(0)
    override fun address(): String? = NetworkInterface.getByName("p2p0")?.hardwareAddress
        ?.takeIf { it.size == 6 }?.joinToString(":") { "%02x".format(it) }
}

internal suspend fun requestMtaPermission(): Boolean? = try {
    if (Shizuku.pingBinder()) permission() else null
} catch (e: Exception) {
    currentCoroutineContext().ensureActive()
    null
}

private suspend fun permission(): Boolean {
    if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
    if (Shizuku.shouldShowRequestPermissionRationale()) return false
    val decision = CompletableDeferred<Boolean>()
    val request = 9955
    val listener = Shizuku.OnRequestPermissionResultListener { id, grant ->
        if (id == request) decision.complete(grant == PackageManager.PERMISSION_GRANTED)
    }
    Shizuku.addRequestPermissionResultListener(listener)
    try {
        Shizuku.requestPermission(request)
        return withTimeoutOrNull(60000) { decision.await() } == true
    } finally { Shizuku.removeRequestPermissionResultListener(listener) }
}

internal suspend fun Context.mtaAddress(): String? {
    try {
        if (requestMtaPermission() != true) return null
        val result = CompletableDeferred<IP2pAddress?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                result.complete(IP2pAddress.Stub.asInterface(binder))
            }
            override fun onServiceDisconnected(name: ComponentName) { result.complete(null) }
        }
        val args = Shizuku.UserServiceArgs(ComponentName(this, P2pAddress::class.java))
            .daemon(false).processNameSuffix("mta").version(1)
        try {
            Shizuku.bindUserService(args, connection)
            return withTimeoutOrNull(4000) { result.await()?.address() }
        } finally { Shizuku.unbindUserService(args, connection, true) }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        return null
    }
}
