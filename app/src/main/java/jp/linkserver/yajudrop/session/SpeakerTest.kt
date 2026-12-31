package jp.linkserver.yajudrop.session

import jp.linkserver.yajudrop.session.SpeakerClock.Companion.RATE
import kotlin.math.*

/** All measurements use one microphone's sample clock. Its own input latency cancels. */
internal object SpeakerTest {
    const val LIMIT = RATE * 80 / 1000
    private const val GAP = 200
    const val STEP = RATE * GAP / 1000
    private const val LENGTH = RATE * 40 / 1000

    fun at(slot: Int) = 500L + slot * GAP

    // calibration_tone.m4a contains this 40 ms sweep 500 ms after the silent preroll.
    val sweep = DoubleArray(LENGTH) { i ->
        val t = i.toDouble() / RATE
        sin(PI * i / LENGTH).pow(2) * sin(2 * PI * (1500 * t + 75000 * t * t))
    }
    private val power = sweep.sumOf { it * it }

    // Levels are measured at the same microphone for every speaker. Keep the
    // test well below clipping and never amplify beyond the original clip.
    data class Level(val rms: Int, val peak: Int) {
        val clipped get() = peak >= 32_000

        fun adjustedGain(percent: Int): Int {
            val scale = min(2_000.0 / max(1, rms), 12_000.0 / max(1, peak))
            val factor = when {
                clipped -> min(scale, .25)
                scale in .8..1.25 -> 1.0
                else -> scale
            }
            // Reserve 100 for requesting more speaker volume. At the desired
            // level, avoid another hardware step even if the clip is at 100%.
            if (percent * factor > 100) return 100
            return (percent * factor).roundToInt().coerceIn(2, 99)
        }
    }

    data class Capture(val offsets: List<Int>, val levels: List<Level>)

    fun offsets(samples: ShortArray, count: Int) = capture(samples, count)?.offsets

    fun capture(samples: ShortArray, count: Int): Capture? {
        if (count < 2 || samples.size < (count - 1) * STEP + LENGTH) return null
        val energy = DoubleArray(samples.size + 1)
        for (i in samples.indices) energy[i + 1] = energy[i] + samples[i].toDouble() * samples[i]
        fun correlation(start: Int, stride: Int): Double {
            var sum = 0.0
            for (i in sweep.indices step stride) sum += sweep[i] * samples[start + i]
            return abs(sum) * stride / sqrt(power * (energy[start + LENGTH] - energy[start] + 1))
        }

        // Find the strongest distinct sounds first, then refine at single-frame resolution.
        val last = samples.size - LENGTH
        val candidates = mutableListOf<Pair<Int, Double>>()
        for (i in 0..last step 2) {
            if (correlation(i, 3) < .12) continue
            val peak = (max(0, i - 1)..min(last, i + 1)).maxBy { correlation(it, 1) }
            val score = correlation(peak, 1)
            if (score < .1) continue
            val prior = candidates.lastOrNull()
            if (prior == null || peak - prior.first > LENGTH) candidates += peak to score
            else if (score > prior.second) candidates[candidates.lastIndex] = peak to score
        }
        // Reflections and microphone processing can produce weaker copies of a
        // sweep. Discard them only when the real peaks stand out as a group.
        if (candidates.size < count) return null
        val ranked = candidates.sortedByDescending { it.second }
        if (ranked.size > count && ranked[count].second >= ranked[count - 1].second * .7) return null
        val direct = ranked.take(count).sortedBy { it.first }
        val first = direct.first().first
        val offsets = direct.mapIndexed { i, peak -> peak.first - first - i * STEP }
        if (offsets.any { abs(it) > LIMIT }) return null
        val levels = direct.map { (start, _) ->
            val rms = sqrt((energy[start + LENGTH] - energy[start]) / LENGTH)
            val peak = (start until start + LENGTH).maxOf { abs(samples[it].toInt()) }
            Level(rms.roundToInt(), peak)
        }
        return Capture(offsets, levels)
    }

    private fun median(values: List<Int>): Int {
        val sorted = values.sorted()
        return (sorted[sorted.size / 2] + sorted[(sorted.size - 1) / 2]) / 2
    }

    // Use each pair's median delay. Jitter on the measuring phone need not
    // affect the estimate between two other speakers.
    fun corrections(runs: List<List<Int>>): List<Int> {
        val speakers = runs.first().indices
        val typical = speakers.map { i ->
            speakers.map { j -> median(runs.map { it[i] - it[j] }) }.average().roundToInt()
        }
        val center = (typical.min() + typical.max()) / 2
        return typical.map { (center - it).coerceIn(-LIMIT, LIMIT) }
    }

    fun spread(runs: List<List<Int>>) = median(runs.map { it.max() - it.min() })
}
