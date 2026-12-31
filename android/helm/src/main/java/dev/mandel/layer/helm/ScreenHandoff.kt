package dev.mandel.layer.helm

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class PreviewAvailability { Unknown, Visible, Unavailable }

sealed interface ScreenOwnership {
    data object Helm : ScreenOwnership
    data object OwnerPreview : ScreenOwnership
    data object Stopped : ScreenOwnership
    data object Finished : ScreenOwnership

    sealed interface Transfer : ScreenOwnership {
        val token: String
        val pkg: String
        val taskId: Int
    }
    data class OpeningOnPhone(override val token: String, override val pkg: String, override val taskId: Int = -1) : Transfer
    data class OnPhone(override val token: String, override val taskId: Int, override val pkg: String) : Transfer
    data class ReturningToHelm(override val token: String, override val taskId: Int, override val pkg: String, val reopen: Boolean = false) : Transfer
    enum class Reason { Opening, Returning, Closed }
    data class RecoveryRequired(override val token: String, override val taskId: Int, override val pkg: String, val reason: Reason) : Transfer

    fun preview(active: Boolean): ScreenOwnership = when {
        active && this == Helm -> OwnerPreview
        !active && this == OwnerPreview -> Helm
        else -> this
    }

    fun open(chat: String, screen: Int, app: String): OpeningOnPhone? =
        if (this == Helm || this == OwnerPreview) OpeningOnPhone("$chat/$screen/${UUID.randomUUID()}", app) else null

    fun requestReturn(expected: String): ReturningToHelm? =
        if (this is OnPhone && token == expected) ReturningToHelm(token, taskId, pkg) else null
}

/** It stays this way until the owner does something. The other transfers finish by themselves. */
internal val ScreenOwnership.awaitsOwner get() = this is ScreenOwnership.OnPhone || this is ScreenOwnership.RecoveryRequired

internal fun ScreenOwnership.RecoveryRequired.retry(): ScreenOwnership.Transfer = when (reason) {
    ScreenOwnership.Reason.Opening -> ScreenOwnership.OpeningOnPhone(token, pkg, taskId)
    else -> ScreenOwnership.ReturningToHelm(token, taskId, pkg, reason == ScreenOwnership.Reason.Closed)
}

/** Missing, malformed and mismatched receipts all keep the gate closed. */
internal fun ScreenOwnership.Transfer.complete(receipt: JSONObject?): ScreenOwnership {
    val task = receipt?.optInt("taskId", -1) ?: -1
    val app = receipt?.optString("pkg").orEmpty()
    val matches = task >= 0 && app.isNotBlank() && (taskId < 0 || task == taskId && app == pkg)
    val visible = matches && receipt?.optBoolean("visible") == true
    val status = receipt?.optString("status")
    return when (this) {
        is ScreenOwnership.OpeningOnPhone -> when {
            matches && status == "closed" -> ScreenOwnership.RecoveryRequired(token, task, app, ScreenOwnership.Reason.Closed)
            visible && status == "onPhone" -> ScreenOwnership.OnPhone("$token/$task", task, app)
            else -> ScreenOwnership.RecoveryRequired(token, if (matches) task else taskId, if (matches) app else pkg, ScreenOwnership.Reason.Opening)
        }
        is ScreenOwnership.ReturningToHelm -> when {
            visible && status == (if (reopen) "reopened" else "returned") -> ScreenOwnership.Helm
            else -> ScreenOwnership.RecoveryRequired(token, taskId, pkg,
                if (reopen || matches && status == "closed") ScreenOwnership.Reason.Closed else ScreenOwnership.Reason.Returning)
        }
        else -> this
    }
}

internal object HandoffHint {
    fun nextErrors(prior: Int, acted: Boolean, unchanged: Boolean, sameApp: Boolean): Int = when {
        !sameApp || !unchanged -> 0
        acted -> prior + 1
        else -> prior
    }
    fun shouldSuggest(preview: PreviewAvailability, errors: Int) =
        preview == PreviewAvailability.Unavailable && errors >= 2
}

internal data class SemanticControl(
    val ref: Int, val label: String, val field: Boolean, val checked: Boolean?,
    val enabled: Boolean, val focused: Boolean, val selected: Boolean,
)

internal fun semanticControls(json: String): List<SemanticControl> = buildList {
    val nodes = JSONArray(json)
    for (i in 0 until nodes.length()) {
        val node = nodes.optJSONObject(i) ?: continue
        if (node.optInt("place") != 0 || node.optInt("ref") <= 0) continue
        val field = node.optBoolean("edit")
        val checked = if (node.has("checked")) node.optBoolean("checked") else null
        if (!field && checked == null && !node.optBoolean("can")) continue
        val label = when {
            node.optBoolean("password") -> "Password"
            field -> node.optString("hint").ifBlank { node.optString("name") }.ifBlank { "Text field" }
            else -> node.optString("name").trim().takeIf { it.isNotBlank() } ?: continue
        }
        add(SemanticControl(node.getInt("ref"), label, field, checked, !node.optBoolean("off"),
            node.optBoolean("focused"), node.optBoolean("selected")))
    }
}
