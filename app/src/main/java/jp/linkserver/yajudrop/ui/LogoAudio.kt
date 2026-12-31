package jp.linkserver.yajudrop.ui

import android.content.Context
import android.media.*
import android.os.Build
import android.os.SystemClock
import jp.linkserver.yajudrop.R
import jp.linkserver.yajudrop.session.LogoSync
import jp.linkserver.yajudrop.session.SpeakerClock
import jp.linkserver.yajudrop.session.SpeakerClock.Companion.RATE
import jp.linkserver.yajudrop.transfer.quickshare.linkTrace
import kotlinx.coroutines.*
import java.nio.ByteBuffer

// The bundled clip starts with 36 silent black frames at 24 fps.
internal const val PREROLL = 1500L
private const val FRAME_BYTES = 4 // stereo, PCM16

/** Keep MediaPlayer as the fallback for routes without speaker timestamps. */
internal suspend fun playLogoAudio(context: Context, sync: LogoSync, correction: Int,
    resource: Int = R.raw.inmu_king, gain: Int = 100, onSpeakerReady: (() -> Unit)? = null): Unit = withContext(Dispatchers.IO) {
    val extractor = MediaExtractor()
    try {
        context.resources.openRawResourceFd(resource).use { extractor.setDataSource(it) }
        val index = (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        }
        extractor.selectTrack(index)
        extractor.seekTo(PREROLL * 1000, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        val format = extractor.getTrackFormat(index)
        val decoder = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            val track = createSpeakerTrack()
            try {
                if (gain != 100) check(track.setVolume(gain / 100f) == AudioTrack.SUCCESS)
                track.play()
                SpeakerOutput(track, sync, correction, onSpeakerReady).stream(extractor, decoder)
                // The movie owns teardown. The test clip ends with enough silence
                // to drain the sweep before the track is released.
                if (resource == R.raw.inmu_king) awaitCancellation()
            } finally {
                track.release()
            }
        } finally {
            decoder.release()
        }
    } finally {
        extractor.release()
    }
}

private fun createSpeakerTrack(): AudioTrack {
    val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
    return AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).apply {
                if (Build.VERSION.SDK_INT >= 32) setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
            }.build())
        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
        .setBufferSizeInBytes(maxOf(min, RATE / 25 * FRAME_BYTES))
        .build()
}

private class SpeakerOutput(private val track: AudioTrack, private val sync: LogoSync, correction: Int,
    private var onSpeakerReady: (() -> Unit)?) {
    private val correctionNs = correction * 1_000_000_000L / RATE
    private val clock = SpeakerClock()
    private val stamp = AudioTimestamp()
    private var written = 0L
    private var firstFrame = 0L
    private var firstPtsNs = 0L
    private var nextCheck = 0L
    private var rate = RATE

    // BLE timestamps include deep sleep, AudioTimestamp uses CLOCK_MONOTONIC.
    private fun deadlineNs() = System.nanoTime() +
        (sync.startNanos - SystemClock.elapsedRealtimeNanos()) + firstPtsNs + correctionNs

    private suspend fun align(ptsUs: Long) {
        firstPtsNs = (ptsUs - PREROLL * 1000) * 1000
        val silence = ByteArray(RATE / 100 * FRAME_BYTES)
        while (true) {
            currentCoroutineContext().ensureActive()
            if (track.getTimestamp(stamp)) clock.sample(stamp.framePosition, stamp.nanoTime)
            val deadline = deadlineNs()
            val target = clock.frameAt(deadline)
            if (target == null) {
                // A late BLE join may still acquire a timestamp inside the last
                // 150 ms. Leave one video frame to unmute the fallback player.
                check(deadline - System.nanoTime() > 40_000_000) { "No stable speaker timestamp" }
            } else {
                check(track.routedDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                onSpeakerReady?.invoke()
                onSpeakerReady = null
                if (written >= target) {
                    firstFrame = target
                    linkTrace { "logo speaker aligned queuedMs=${(deadline - System.nanoTime()) / 1_000_000} mode=${track.performanceMode}" }
                    return
                }
            }
            val bytes = if (target == null) silence.size else minOf(silence.size.toLong(), (target - written) * FRAME_BYTES).toInt()
            val sent = track.write(silence, 0, bytes)
            check(sent > 0)
            written += sent / FRAME_BYTES
        }
    }

    private fun correctDrift() {
        if (written < nextCheck) return
        nextCheck = written + RATE
        check(track.routedDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        if (!track.getTimestamp(stamp)) return
        val error = stamp.framePosition - firstFrame - SpeakerClock.frames(stamp.nanoTime - deadlineNs())
        val next = SpeakerClock.rate(error)
        if (next != rate && track.setPlaybackRate(next) == AudioTrack.SUCCESS) rate = next
        linkTrace { "logo speaker errorUs=${error * 1_000_000 / RATE} rate=$rate" }
    }

    suspend fun stream(source: MediaExtractor, decoder: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var inputEnded = false
        var aligned = false
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!inputEnded) {
                val input = decoder.dequeueInputBuffer(2_000)
                if (input >= 0) {
                    val bytes = source.readSampleData(checkNotNull(decoder.getInputBuffer(input)), 0)
                    if (bytes < 0) {
                        decoder.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    } else {
                        decoder.queueInputBuffer(input, 0, bytes, source.sampleTime, 0)
                        source.advance()
                    }
                }
            }
            val output = decoder.dequeueOutputBuffer(info, 2_000)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = decoder.outputFormat
                check(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == RATE &&
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 2 &&
                    format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) == AudioFormat.ENCODING_PCM_16BIT)
            }
            if (output < 0) continue
            try {
                if (info.size > 0) {
                    if (!aligned) {
                        align(info.presentationTimeUs)
                        aligned = true
                    }
                    write(checkNotNull(decoder.getOutputBuffer(output)), info.presentationTimeUs)
                }
            } finally {
                decoder.releaseOutputBuffer(output, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                check(aligned)
                return
            }
        }
    }

    private fun write(pcm: ByteBuffer, ptsUs: Long) {
        // A late join can land inside a decoded buffer. Discard only its elapsed prefix.
        val packetStart = firstFrame + SpeakerClock.frames((ptsUs - PREROLL * 1000) * 1000 - firstPtsNs)
        val skip = (written - packetStart).coerceIn(0L, (pcm.remaining() / FRAME_BYTES).toLong())
        pcm.position(pcm.position() + skip.toInt() * FRAME_BYTES)
        while (pcm.hasRemaining()) {
            val sent = track.write(pcm, minOf(pcm.remaining(), RATE / 200 * FRAME_BYTES), AudioTrack.WRITE_BLOCKING)
            check(sent > 0)
            written += sent / FRAME_BYTES
        }
        correctDrift()
    }
}
