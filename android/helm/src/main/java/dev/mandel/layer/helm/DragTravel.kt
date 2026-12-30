package dev.mandel.layer.helm

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.animateTo
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import dev.mandel.layer.design.LayerMotion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * How far something has been dragged, in pixels. A finger moves it at once. Only settling is animated, and the
 * next drag carries on from wherever that had got to.
 */
@Stable
internal class DragTravel(initial: Float = 0f) {
    var at by mutableFloatStateOf(initial)
        private set

    /** Where it's going, or where it is when nothing moves it. */
    var target = initial
        private set
    private var settling: Job? = null

    fun stop() {
        settling?.cancel()
        settling = null
        target = at
    }

    fun move(to: Float) {
        settling?.cancel()
        settling = null
        at = to
        target = to
    }

    /** Goes to [to] from where it is, starting at [velocity] in pixels per second and never leaving [within]. */
    fun settle(
        scope: CoroutineScope, to: Float, velocity: Float = 0f,
        within: ClosedFloatingPointRange<Float> = Float.NEGATIVE_INFINITY..Float.POSITIVE_INFINITY,
        spec: AnimationSpec<Float> = LayerMotion.settle(), then: () -> Unit = {},
    ) {
        settling?.cancel()
        target = to
        settling = scope.launch {
            AnimationState(at, velocity).animateTo(to, spec) {
                at = value.coerceIn(within)
                // The last fraction of a pixel takes a spring as long as all the rest.
                if (at == to || abs(value - to) < 0.5f && abs(this.velocity) < 50f) cancelAnimation()
            }
            at = to
            then()
        }
    }
}
