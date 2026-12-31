package dev.mandel.layer.pods.sync

import java.security.MessageDigest

/**
 * Record IDs matching AntennaPod L (`forks/antennapod/layer/sync/.../Store.kt`) byte-for-byte
 * so Pods seamlessly shares `antennapod.feed`, `antennapod.ep.<feedId>`, and `antennapod.queue`.
 */
object Keys {
    const val COLL_FEED = "antennapod.feed"
    const val COLL_QUEUE = "antennapod.queue"
    const val COLL_STARS = "pods.stars"
    const val COLL_USAGE = "pods.usage"
    const val COLL_FEEDPREF = "pods.feedpref"
    const val COLL_DEFAULTS = "pods.defaults"
    const val ID_GLOBAL_DEFAULTS = "global"
    const val COLL_TASTE = "pods.taste"
    const val ID_TASTE_PROFILE = "profile"

    fun epColl(feedId: String): String = "antennapod.ep.$feedId"

    fun feed(url: String): String = hash(url)

    fun episode(guid: String?, mediaUrl: String?): String? {
        guid?.takeIf { it.isNotBlank() }?.let { return hash("g:$it") }
        return mediaUrl?.takeIf { it.isNotBlank() }?.let { hash("u:$it") }
    }

    fun queueId(feedId: String, episodeId: String): String = "$feedId.$episodeId"

    fun parseQueueId(id: String): Pair<String, String>? {
        val dot = id.indexOf('.')
        if (dot <= 0 || dot >= id.lastIndex) return null
        return id.substring(0, dot) to id.substring(dot + 1)
    }

    private fun hash(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
}
