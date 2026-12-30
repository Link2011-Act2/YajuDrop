package jp.linkserver.yajudrop.session

import android.graphics.Bitmap
import android.os.SystemClock
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.transfer.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

const val MORPH_MS = 1200L
internal const val LANDING_MS = 260L
enum class Action(val label: String) {
    SEND("送信"), RECEIVE("受信"), ENCODE("PNGに変換"), EXTRACT("ファイルを復元")
}

enum class Phase(val label: String) {
    PREPARE("準備中"), ENCODE("PNGに変換中"), READY("変換しました"), CONNECT("接続中"),
    APPROVAL("相手の承認を待っています"), TRANSFER("転送中"),
    READ("ファイルを読み込み中"), VERIFY("ファイルを確認中"),
    EXPAND("展開中"), DECODE("復元中"), SAVE("保存中"),
    COMMIT("保存中"), DONE("完了"), FAILED("失敗"), CANCELLED("キャンセルしました");
    val ended get() = this == DONE || this == FAILED || this == CANCELLED
    val connecting get() = this == CONNECT || this == APPROVAL
}

data class Request(
    val action: Action,
    val preset: Preset,
    val sources: List<Source> = emptyList(),
    val peer: Peer? = null,
    val incoming: Incoming? = null,
    val preview: FilePreview? = null,
    val alternative: Peer? = null,
)

data class Frame(
    val action: Action,
    val phase: Phase,
    val title: String,
    val peer: String? = null,
    val count: Int = 1,
    val original: FilePreview? = null,
    val cover: Bitmap? = null,
    val bytes: Long = 0,
    val total: Long = 0,
    val speed: Long = 0,
    val measuredAt: Long = 0,
    val highBandwidth: Boolean? = null,
    val finished: Boolean = false,
    val interruptedTransfer: Boolean = false,
    val started: Long = SystemClock.elapsedRealtime(),
    val saved: List<Saved> = emptyList(),
    val note: String? = null,
    val error: String? = null,
    val route: Route? = null,
    val messageText: String? = null,
    val outgoingCover: Preset? = null,
    val lanSampleNanos: Long? = null,
    val quickSampleNanos: Long? = null,
    val pairingCode: String? = null,
) {
    val coverRatio get() = cover?.let { it.width.toFloat() / it.height } ?: outgoingCover?.aspectRatio
    val fraction get() = when {
        finished -> 1f
        total <= 0 -> 0f
        else -> (bytes.toDouble() / total).toFloat().coerceIn(0f, .99f)
    }
    // The format caps accepted input at 1 TiB. Use integer arithmetic so a rounded
    // float cannot display the next percentage or turn 53/100 into "52%".
    val percent get() = when {
        finished -> 100
        total <= 0 -> 0
        else -> (bytes * 100 / total).coerceIn(0, 99).toInt()
    }
    val remainingSeconds: Long? get() {
        if (speed <= 0 || bytes >= total || finished || measuredAt - started < 2_000) return null
        // A hotspot retry can take almost a minute, well past the first MiB on
        // Bluetooth. Suppress only the prediction, never the measured speed.
        if (phase == Phase.TRANSFER && route != Route.LAN) {
            val elapsed = measuredAt - started
            if (highBandwidth == false && total > 1_000_000 && elapsed < 60_000) return null
            if (highBandwidth == null && bytes < 1024 * 1024 && elapsed < 30_000) return null
        }
        return ((total - bytes + speed - 1) / speed).takeIf { it > 5 }
    }
    val receiving get() = action == Action.RECEIVE
    val canCancel get() = !phase.ended && phase != Phase.COMMIT &&
        !(action == Action.SEND && (phase == Phase.SAVE || (phase == Phase.TRANSFER && finished)))
    val status get() = when {
        phase == Phase.TRANSFER -> if (receiving) "受信中" else "送信中"
        phase == Phase.DONE -> when (action) {
            Action.SEND -> "送信しました"
            Action.RECEIVE -> "受信しました"
            Action.ENCODE -> "PNGを保存しました"
            Action.EXTRACT -> "復元しました"
        }
        else -> phase.label
    }
}

internal class Meter(
    private val state: MutableStateFlow<Frame?>,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    private var last = 0L
    private var previous = 0L
    private var previousTime = clock()
    private var speed = 0L
    private var landingUntil = 0L

    @Synchronized fun phase(phase: Phase, change: (Frame) -> Frame = { it }) {
        val now = clock()
        state.update { it?.copy(pairingCode = null)?.let(change)?.copy(phase = phase, started = now, finished = false,
            bytes = 0, total = 0, speed = 0, measuredAt = 0, highBandwidth = null) }
        previous = 0
        previousTime = now
        speed = 0
        last = 0
        landingUntil = 0
    }

    /** The last radio packet and the private copy can be seconds apart. Let the
     * image land before reporting bytes read locally on a separate scale. */
    @Synchronized fun verifying(done: Long, total: Long, motion: Boolean) {
        val current = state.value ?: return
        if (!current.receiving) return
        if (current.phase == Phase.TRANSFER) {
            if (!current.finished) {
                finish()
                if (motion) landingUntil = clock() + LANDING_MS
            }
            if (clock() < landingUntil) return
            phase(Phase.READ)
        }
        if (state.value?.phase == Phase.READ) progress(done, total)
    }

    @Synchronized fun progress(done: Long, total: Long, highBandwidth: Boolean? = null) {
        val now = clock()
        val current = state.value ?: return
        if (current.finished || current.phase.ended || done < current.bytes) return
        val hint = highBandwidth ?: current.highBandwidth
        // Never hide the first bytes behind the initial zero. Quick Share already
        // coalesces radio counters before sending them across the process boundary.
        val firstBytes = current.bytes == 0L && done > 0
        // The first high-bandwidth FILE packet can follow several seconds of
        // negotiation, even if the quality callback arrived before that packet.
        val newLink = hint == true && (firstBytes || current.highBandwidth != true)
        val sampled = current.phase == Phase.TRANSFER && current.route?.needsRediscovery == true
        if (!firstBytes && !sampled && !newLink && now - last < 65 && done != total) return
        if (newLink) {
            // Do not mix the old medium's elapsed time with bytes on the new link.
            previous = done
            previousTime = now
            speed = 0
        }
        if (now - previousTime >= 350 && done > previous) {
            val sample = (done - previous) * 1000 / (now - previousTime)
            // Smooth normal packet bursts, but follow a change of medium immediately.
            speed = if (speed > 0 && sample in (speed / 4)..(speed * 4)) (speed + sample) / 2 else sample
            previous = done
            previousTime = now
        }
        last = now
        state.update { it?.copy(bytes = done, total = total, speed = speed, measuredAt = previousTime,
            highBandwidth = hint) }
    }

    fun finish() = state.update { it?.copy(finished = true, bytes = it.total) }
}
