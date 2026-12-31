package jp.linkserver.yajudrop.session

import android.media.AudioManager
import android.media.AudioManager.STREAM_MUSIC
import jp.linkserver.yajudrop.transfer.quickshare.CalibrationSignal
import kotlin.math.roundToInt

/** One measurement owns a temporary change to this device's speaker volume. */
internal class CalibrationVolume(
    private val range: IntRange,
    private val read: () -> Int,
    private val write: (Int) -> Unit,
) : AutoCloseable {
    constructor(audio: AudioManager) : this(
        audio.getStreamMinVolume(STREAM_MUSIC)..audio.getStreamMaxVolume(STREAM_MUSIC),
        { audio.getStreamVolume(STREAM_MUSIC) },
        { level -> audio.setStreamVolume(STREAM_MUSIC, level, 0) },
    )

    private var original: Int? = null
    private var lastStep = 0
    private var boosts = 0
    private var closed = false

    // Called only after the AudioTrack has actually routed to the built-in speaker.
    @Synchronized
    fun prepare(step: Int, gain: Int) {
        check(!closed)
        if (step <= lastStep || lastStep > CalibrationSignal.LEVEL_CHECKS) return
        if (original == null) original = read()
        // Full-scale gain means the previous check ran out of headroom.
        // Freeze the level after the first baseline tone for consistent verification.
        if (step in 2..CalibrationSignal.LEVEL_CHECKS + 1 && gain == 100) boosts++
        lastStep = step
        val fraction = .50 + .125 * boosts.coerceAtMost(2)
        val target = range.first + ((range.last - range.first) * fraction).roundToInt()
        if (read() != target) write(target)
        check(read() > 0)
    }

    @Synchronized
    override fun close() {
        closed = true
        val saved = original ?: return
        if (read() != saved) write(saved)
        original = null
    }
}
