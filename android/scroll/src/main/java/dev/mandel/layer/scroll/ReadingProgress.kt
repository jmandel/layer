package dev.mandel.layer.scroll

import dev.mandel.layer.scroll.model.Network

/** Persisted gap boundary when a refresh hit the page cap before bridging to a known post (R2). */
data class FeedGap(
    val afterPostId: String,
    val cursor: String,
    val source: Network = Network.BLUESKY,
)

/** Persisted per-tab reading position and high-water "Caught up" timestamp (R3). */
data class ReadingAnchor(
    val tabKey: String,
    val topPostId: String,
    val offsetPx: Int,
    val caughtUpMs: Long,
)
