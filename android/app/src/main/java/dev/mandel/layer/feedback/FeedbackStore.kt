package dev.mandel.layer.feedback

import android.content.Context
import androidx.compose.runtime.Immutable
import dev.mandel.layer.FlushUrgency
import dev.mandel.layer.Layer
import dev.mandel.layer.client.feedback.ShakeFeedback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * One user feedback item stored in Layer's encrypted `layer.feedback` collection.
 */
@Immutable
data class FeedbackItem(
    val id: String,
    val appName: String,
    val appPackage: String,
    val appVersion: String,
    val screen: String,
    val folded: Boolean,
    val dark: Boolean,
    val text: String,
    val status: String = STATUS_OPEN,
    val createdAtMs: Long,
    val reply: String? = null,
    val resolvedAtMs: Long? = null,
) {
    val isResolved: Boolean get() = status.equals(STATUS_RESOLVED, ignoreCase = true)

    companion object {
        const val STATUS_OPEN = "open"
        const val STATUS_RESOLVED = "resolved"
    }
}

/**
 * Encrypted `layer.feedback` store backed by [Layer.node] + local `shake_feedback_enabled` setting.
 *
 * All Layer node reads/writes run off-main (`Dispatchers.IO`). Writes flush locally immediately
 * and trigger [Layer.onChange] with [FlushUrgency.URGENT] so sync runs in the background without
 * blocking UI or local IPC (§12).
 */
object FeedbackStore {
    const val COLLECTION = "layer.feedback"
    const val PREFS_NAME = "layer_feedback"
    const val KEY_SHAKE_ENABLED = "shake_feedback_enabled"

    /** Generates a chronologically sortable, globally unique feedback record ID. */
    fun newId(nowMs: Long = System.currentTimeMillis()): String {
        val suffix = UUID.randomUUID().toString().substring(0, 8)
        return String.format(Locale.US, "%013d-%s", nowMs.coerceAtLeast(0L), suffix)
    }

    /** Encodes a [FeedbackItem] to its Layer record JSON object. Null optional fields are omitted. */
    fun encodeJson(item: FeedbackItem): JSONObject = JSONObject().apply {
        put("appName", item.appName)
        put("appPackage", item.appPackage)
        put("appVersion", item.appVersion)
        put("screen", item.screen)
        put("folded", item.folded)
        put("dark", item.dark)
        put("text", item.text)
        put("status", item.status.ifBlank { FeedbackItem.STATUS_OPEN })
        put("createdAtMs", item.createdAtMs)
        item.reply?.takeIf { it.isNotEmpty() }?.let { put("reply", it) }
        item.resolvedAtMs?.let { put("resolvedAtMs", it) }
    }

    /** Decodes a Layer `layer.feedback` record JSON object under record key [id]. */
    fun decodeJson(id: String, json: JSONObject): FeedbackItem {
        val reply = if (json.has("reply") && !json.isNull("reply")) {
            json.optString("reply").takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val resolvedAtMs = if (json.has("resolvedAtMs") && !json.isNull("resolvedAtMs")) {
            runCatching { json.getLong("resolvedAtMs") }.getOrNull()
        } else {
            null
        }
        return FeedbackItem(
            id = id,
            appName = json.optString("appName", ""),
            appPackage = json.optString("appPackage", ""),
            appVersion = json.optString("appVersion", ""),
            screen = json.optString("screen", ""),
            folded = json.optBoolean("folded", false),
            dark = json.optBoolean("dark", false),
            text = json.optString("text", ""),
            status = json.optString("status", FeedbackItem.STATUS_OPEN).ifBlank { FeedbackItem.STATUS_OPEN },
            createdAtMs = json.optLong("createdAtMs", 0L),
            reply = reply,
            resolvedAtMs = resolvedAtMs,
        )
    }

    /** Sorts feedback items newest-first (deterministic tie-break on [FeedbackItem.id]). */
    fun sortNewestFirst(items: List<FeedbackItem>): List<FeedbackItem> =
        items.sortedWith(compareByDescending<FeedbackItem> { it.createdAtMs }.thenByDescending { it.id })

    /** Local preference for Shake-to-Feedback (default ON). Safe to read quickly from SharedPreferences. */
    fun isShakeEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SHAKE_ENABLED, true)

    /** Persists the local `shake_feedback_enabled` preference and updates the in-process cache. */
    fun setShakeEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SHAKE_ENABLED, enabled)
            .apply()
        ShakeFeedback.setCachedEnabled(enabled)
    }

    /**
     * Writes [item] to Layer's encrypted `layer.feedback` collection off-main, flushes locally,
     * notifies observers, and queues an urgent background sync (§12).
     */
    suspend fun submit(context: Context, item: FeedbackItem): Result<FeedbackItem> =
        withContext(Dispatchers.IO) {
            runCatching { submitBlocking(context, item) }
        }

    /** Blocking IO helper for [submit]; callers must be off the main thread. */
    fun submitBlocking(context: Context, item: FeedbackItem): FeedbackItem {
        val app = context.applicationContext
        Layer.init(app)
        check(Layer.hasDevice && Layer.joined) { "Layer isn't set up on this phone yet." }
        val node = Layer.node()
        node.set(COLLECTION, item.id, encodeJson(item).toString())
        node.flush()
        Layer.onChange(FlushUrgency.URGENT)
        runCatching { app.contentResolver.notifyChange(Layer.uriFor(COLLECTION), null) }
        return item
    }

    /**
     * Reads all live items in `layer.feedback` off-main, sorted newest-first.
     * Returns an empty list if Layer is not yet set up/joined.
     */
    suspend fun list(context: Context): Result<List<FeedbackItem>> =
        withContext(Dispatchers.IO) {
            runCatching { listBlocking(context) }
        }

    /** Blocking IO helper for [list]; callers must be off the main thread. */
    fun listBlocking(context: Context): List<FeedbackItem> {
        val app = context.applicationContext
        Layer.init(app)
        if (!Layer.hasDevice || !Layer.joined) return emptyList()
        val node = Layer.node()
        val ids = JSONArray(node.iDs(COLLECTION))
        val out = ArrayList<FeedbackItem>(ids.length())
        for (i in 0 until ids.length()) {
            val id = ids.getString(i)
            val raw = node.get(COLLECTION, id)
            if (raw.isNullOrEmpty()) continue
            runCatching { decodeJson(id, JSONObject(raw)) }.onSuccess { out.add(it) }
        }
        return sortNewestFirst(out)
    }

    /** Deletes a feedback item by [id] (moves to Layer Trash) off-main and queues sync. */
    suspend fun delete(context: Context, id: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val app = context.applicationContext
                Layer.init(app)
                check(Layer.hasDevice && Layer.joined) { "Layer isn't set up on this phone yet." }
                val node = Layer.node()
                node.delete(COLLECTION, id)
                node.flush()
                Layer.onChange(FlushUrgency.URGENT)
                runCatching { app.contentResolver.notifyChange(Layer.uriFor(COLLECTION), null) }
                Unit
            }
        }
}
