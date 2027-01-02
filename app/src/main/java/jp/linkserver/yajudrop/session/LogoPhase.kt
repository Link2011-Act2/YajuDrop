package jp.linkserver.yajudrop.session

/** All timestamps except referenceMs are monotonic. Keep the last fix across screen changes. */
internal data class LogoPhase(
    val origin: Long,
    private val fixedAt: Long? = null,
    private val correction: Long = 0,
) {
    val synced get() = fixedAt != null

    fun align(now: Long, referenceMs: Long): LogoPhase {
        if (synced) return this
        val delta = (referenceMs - (now - origin) + PERIOD / 2).mod(PERIOD) - PERIOD / 2
        return copy(fixedAt = now, correction = delta)
    }

    fun degrees(now: Long): Float {
        val t = fixedAt?.let { ((now - it) / 1800.0).coerceIn(0.0, 1.0) } ?: 0.0
        val eased = t * t * (3 - 2 * t)
        return (((now - origin + eased * correction).mod(PERIOD.toDouble())) * 360 / PERIOD).toFloat()
    }

    companion object {
        const val PERIOD = 24_000L
        const val SPEED = 360f / PERIOD
        fun resume(now: Long, angle: Float) = LogoPhase(now - (angle.mod(360f) * PERIOD / 360).toLong(), now)
    }
}
