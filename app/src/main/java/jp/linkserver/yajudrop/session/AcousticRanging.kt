package jp.linkserver.yajudrop.session

import kotlin.math.*

/** Times in 48 kHz frames, distances in millimetres. The speaker and microphone
 * on one device are treated as co-located; their physical separation biases short ranges.
 * Two-way self-recording: Peng et al., BeepBeep (SenSys 2007).
 */
internal object AcousticRanging {
    const val MAX_DEVICES = 8
    private const val MM_PER_FRAME = 343000.0 / SpeakerClock.RATE

    // rows[mic][speaker] is the arrival frame relative to the first chirp at
    // that microphone, minus the scheduled slot offset. Clock origins cancel.
    // An empty row means this microphone could not resolve every chirp.
    class Take internal constructor(val rows: List<List<Int>>, val ranges: List<Int?>)

    fun take(rows: List<List<Int>>): Take? {
        val n = rows.size
        if (n !in 2..MAX_DEVICES || rows.any { row -> row.isNotEmpty() &&
                (row.size != n || row[0] != 0 || row.any { it !in -SpeakerTest.LIMIT..SpeakerTest.LIMIT })
            } || rows.count { it.isNotEmpty() } < 2) return null
        val ranges = mutableListOf<Int?>()
        for (i in 0 until n) for (j in i + 1 until n) {
            if (rows[i].isEmpty() || rows[j].isEmpty()) {
                ranges += null
                continue
            }
            val a = rows[i][j] - rows[i][i]
            val b = rows[j][j] - rows[j][i]
            // a = emission difference + flight, b = emission difference - flight.
            val mm = ((a - b) * .5 * MM_PER_FRAME).roundToInt()
            ranges += if (mm < -100) null else mm.coerceAtLeast(0)
        }
        if (ranges.all { it == null }) return null
        return Take(rows, ranges)
    }

    private fun median(values: List<Int>): Int {
        val sorted = values.sorted()
        return (sorted[sorted.size / 2] + sorted[(sorted.size - 1) / 2]) / 2
    }

    // Subtract propagation on each microphone's own timeline before combining
    // the independent estimates. A majority must hear every speaker in this take.
    fun emissions(layout: SpeakerLayout, take: Take): List<Int>? {
        val n = layout.names.size
        if (take.rows.size != n) return null
        val heard = take.rows.indices.filter { take.rows[it].isNotEmpty() }.toMutableList()
        if (heard.size <= n / 2) return null
        fun time(mic: Int, speaker: Int): Int {
            val path = layout.distance(mic, speaker) - layout.distance(mic, 0)
            return take.rows[mic][speaker] - (path / MM_PER_FRAME).roundToInt()
        }
        // One late reflection used to discard the entire take. For a single
        // inconsistent edge, the other mics can identify the bad endpoint by
        // comparing the two speakers on each mic's own time base. Multiple
        // inconsistent edges may indicate movement, so never repair those.
        var badMic: Int? = null
        var k = 0
        for (i in 0 until n) for (j in i + 1 until n) {
            val observed = take.ranges[k++]
            if (i !in heard || j !in heard) continue
            val expected = layout.distance(i, j)
            val tolerance = max(100, expected / 5)
            if (observed != null && abs(observed - expected) <= tolerance) continue
            if (badMic != null || heard.size < 4 || heard.size - 1 <= n / 2) return null
            val differences = heard.associateWith { time(it, j) - time(it, i) }
            val center = median(differences.values.toList())
            val outlier = heard.singleOrNull { abs(differences.getValue(it) - center) * MM_PER_FRAME > tolerance }
                ?: return null
            if (outlier != i && outlier != j) return null
            badMic = outlier
        }
        if (badMic != null) heard.remove(badMic)
        val times = List(n) { speaker -> median(heard.map { time(it, speaker) }) }
        if (times.any { it !in -SpeakerTest.LIMIT..SpeakerTest.LIMIT }) return null
        return times
    }

    /** Require independent two-way readings for every pair, never invent a missing edge. */
    fun layout(names: List<String>, takes: List<Take>): SpeakerLayout? {
        val size = names.size * (names.size - 1) / 2
        if (takes.size < 3 || takes.any { it.ranges.size != size }) return null
        val ranges = List(size) { k ->
            val values = takes.mapNotNull { it.ranges[k] }
            if (values.size < 3) return null
            val mid = median(values)
            if (values.count { abs(it - mid) <= max(50, mid / 8) } < max(3, values.size / 2 + 1)) return null
            mid
        }
        if (ranges.none { it > 0 }) return null
        val layout = SpeakerLayout(names, ranges)
        for (i in names.indices) for (j in i + 1 until names.size) for (k in names.indices) {
            val direct = layout.distance(i, j)
            if (direct > layout.distance(i, k) + layout.distance(k, j) + max(150, direct / 8)) return null
        }
        return layout
    }
}

internal data class SpeakerLayout(val names: List<String>, val ranges: List<Int>) {
    init {
        require(names.size in 2..AcousticRanging.MAX_DEVICES)
        require(ranges.size == names.size * (names.size - 1) / 2 && ranges.all { it in 0..65535 })
    }

    fun distance(i: Int, j: Int): Int {
        if (i == j) return 0
        val a = min(i, j)
        val b = max(i, j)
        return ranges[a * (2 * names.size - a - 1) / 2 + b - a - 1]
    }

    data class Point(val x: Double, val y: Double)

    // The farthest pair defines the horizontal axis; reflection and rotation
    // cannot be determined by distances. Refine the triangulation against all pairs.
    fun positions(): List<Point> {
        val ids = names.indices
        val span = ranges.max().toDouble()
        if (span == 0.0) return names.map { Point(0.0, 0.0) }
        val a = ids.first { i -> ids.any { distance(i, it).toDouble() == span } }
        val b = ids.first { distance(a, it).toDouble() == span }
        val x = DoubleArray(names.size) { i ->
            val left = distance(a, i).toDouble()
            val right = distance(b, i).toDouble()
            (left * left - right * right + span * span) / (2 * span)
        }
        val y = DoubleArray(names.size) { i ->
            sqrt(max(0.0, distance(a, i).toDouble().pow(2) - x[i] * x[i]))
        }
        val c = ids.maxBy { y[it] }
        for (i in ids) if (i != c) {
            val target = distance(c, i)
            val dx = x[i] - x[c]
            if (abs(hypot(dx, y[c] + y[i]) - target) < abs(hypot(dx, y[c] - y[i]) - target))
                y[i] = -y[i]
        }
        repeat(80) {
            for (i in ids) for (j in i + 1 until names.size) {
                val dx = x[j] - x[i]
                val dy = y[j] - y[i]
                val length = hypot(dx, dy)
                if (length < .001) continue
                val move = (1 - distance(i, j) / length) * .3 / names.size
                if (i != a && i != b) { x[i] += dx * move; y[i] += dy * move }
                if (j != a && j != b) { x[j] -= dx * move; y[j] -= dy * move }
            }
        }
        return ids.map { Point(x[it], y[it]) }
    }
}
