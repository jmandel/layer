package dev.mandel.layer.design

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Cards, tiles and grouped containers. */
val TileShape = RoundedCornerShape(16.dp)

/** Full capsule: buttons, chips, badges. */
val PillShape = RoundedCornerShape(50)

/** The 56 dp search field. */
val SearchShape = RoundedCornerShape(28.dp)

/** Logos and monograms: 25% of the side, so the look holds at any size. */
val ArtShape = RoundedCornerShape(25)

/** List/detail splits from this width (an unfolded Fold is about 673 dp). */
val TwoPaneMin = 664.dp

/** The smallest allowed touch target. */
val TouchMin = 48.dp

/** Outer screen padding: 16 dp compact, 24 dp from 600 dp. */
fun screenGutter(maxWidth: Dp): Dp = if (maxWidth >= 600.dp) 24.dp else 16.dp

/** The 4 dp spacing grid. */
object Space {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 24.dp
    val xxl = 32.dp
}
