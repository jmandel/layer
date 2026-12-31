package dev.mandel.layer.pods.playback

/** Serialized on the player thread. Clock and eventTime use Android uptime. */
class MediaTapRecognizer(
    private val clock: () -> Long,
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val generation: () -> Any?,
    private val toggle: () -> Unit,
    private val forward: () -> Unit,
    private val backward: () -> Unit,
    private val windowMs: Long = 300L,
) {
    private class Pending(val source: Pair<Int, String>, val generation: Any?, val time: Long, val count: Int)
    private var pending: Pending? = null
    private var cancel: (() -> Unit)? = null

    fun reset() {
        pending = null
        cancel?.invoke()
        cancel = null
    }

    private fun fire(tap: Pending) {
        if (pending !== tap) return
        reset()
        if (generation() == tap.generation) {
            if (tap.count == 1) toggle() else forward()
        }
    }

    fun handle(keyCode: Int, action: Int, repeatCount: Int, eventTime: Long, deviceId: Int, controllerPackage: String): Boolean {
        // KeyEvent constants inlined so the recognizer runs in plain JVM tests.
        val direct = when (keyCode) {
            87, 90 -> forward
            88, 89 -> backward
            79, 85 -> null
            else -> { reset(); return false }
        }
        if (action != 0 || repeatCount != 0) return true
        if (direct != null) {
            reset()
            direct()
            return true
        }
        val source = deviceId to controllerPackage
        val prior = pending
        if (prior != null && (source != prior.source || eventTime - prior.time !in 0 until windowMs)) fire(prior)
        val count = (pending?.takeIf { it.generation == generation() }?.count ?: 0) + 1
        reset()
        if (count == 3) backward() else {
            val tap = Pending(source, generation(), eventTime, count)
            pending = tap
            cancel = schedule((eventTime + windowMs - clock()).coerceAtLeast(0)) { fire(tap) }
        }
        return true
    }
}
