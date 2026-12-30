package jp.linkserver.yajudrop.session

import kotlin.math.exp

/** One continuous motion across irregular BLE samples. Used only while following a drag. */
internal class LogoFollower(initial: Float, now: Long) {
    private var position = initial
    private var velocity = 0f
    private var target = initial
    private var updated = now
    private var sampled = now
    private var released = false

    fun update(degrees: Float, release: Boolean, now: Long, ageMs: Int) {
        advance(now)
        // Unwrap relative to the previous target, not the lagging image on screen.
        val next = degrees + if (release) ageMs * AUTO_SPEED else 0f
        target += (next - target + 180f).mod(360f) - 180f
        sampled = now
        released = release
    }

    fun finished(now: Long) = now - sampled >= if (released) 500L else 1300L

    fun advance(now: Long): Float {
        val dt = (now - updated).coerceAtLeast(0).toFloat()
        val speed = if (released) AUTO_SPEED else 0f
        val offset = position - target
        // Exact critically damped response, independent of frame rate. Once released,
        // follow a moving target so the handoff to the 24-second clock keeps its speed.
        val impulse = (velocity - speed + RATE * offset) * dt
        val decay = exp(-RATE * dt)
        target += speed * dt
        position = target + (offset + impulse) * decay
        velocity = speed + (velocity - speed - RATE * impulse) * decay
        updated = now
        return if (finished(now)) target else position
    }

    private companion object {
        const val AUTO_SPEED = 360f / LogoPhase.PERIOD
        const val RATE = 0.015f // about 260 ms to reach 90% of a step
    }
}
