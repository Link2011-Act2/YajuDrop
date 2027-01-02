package jp.linkserver.yajudrop.transfer.quickshare

import android.content.Context
import android.net.wifi.WifiManager
import androidx.core.content.edit
import jp.linkserver.yajudrop.transfer.MIB

// The authenticated peers each remember only their own throughput as owner.
// -1 leaves the normal station-aware plan intact, 0 means not measured yet.
internal class DirectOwner(context: Context, private val peer: String, private val tieBreak: Boolean) {
    private val prefs = context.getSharedPreferences("directOwnerRates", Context.MODE_PRIVATE)
    @Suppress("DEPRECATION")
    private val idle = try {
        context.getSystemService(WifiManager::class.java)?.connectionInfo?.frequency == -1
    } catch (_: SecurityException) { false }
    val rate = if (idle) prefs.getInt(peer, 0) else -1

    fun prefer(remote: Int, bytes: Long, localCount: Int, peerCount: Int): Boolean? =
        choose(rate, remote, bytes, localCount, peerCount, tieBreak)

    fun record(bytes: Long, millis: Long) {
        if (bytes < MIN_BYTES || millis <= 0) return
        val sample = (bytes.toDouble() * 1000 / millis / 1024).toInt().coerceIn(1, MAX_RATE)
        val next = if (rate <= 0) sample else (2 * rate + sample) / 3
        prefs.edit { putInt(peer, next) }
        linkTrace { "owner measured KiBps=$sample average=$next" }
    }

    companion object {
        private const val MIN_BYTES = 8L * MIB
        const val MAX_RATE = 1_000_000

        fun choose(local: Int, remote: Int, bytes: Long, localCount: Int, peerCount: Int,
            tieBreak: Boolean): Boolean? = when {
            local < 0 || remote < 0 -> null
            // Sample the unmeasured owner once, on a real bulk transfer.
            (local == 0) != (remote == 0) && bytes >= MIN_BYTES -> local == 0
            local != remote -> local > remote
            localCount != peerCount -> localCount < peerCount
            else -> tieBreak
        }
    }
}
