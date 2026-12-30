package dev.mandel.layer.design

import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * How things move. Durations are in milliseconds, and Compose scales them by the system's setting.
 * What follows a finger isn't here: it moves at once. Nor are holds and delays, which belong to their gestures.
 */
object LayerMotion {
    /** A tint, or something appearing under the finger. */
    const val Quick = 100

    /** Something that changes size or steps aside. */
    const val Standard = 180

    /** Something that crosses the screen, or fills it. */
    const val Spatial = 240

    val Easing: Easing = FastOutSlowInEasing

    /** A release faster than this many dp per second is a fling. Convert it with the density where the gesture is. */
    val Fling: Dp = 800.dp

    /** Where a drag comes to rest. It takes the release velocity and doesn't bounce. */
    fun <T> settle(): SpringSpec<T> = spring(dampingRatio = 1f, stiffness = 400f)
}
