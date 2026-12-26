package dev.mandel.layer.helm

import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class QuestionDraft(
    val answers: List<Selection>,
    val page: Int = 0,
    val dismissed: Boolean = false,
) {
    fun change(a: Selection) = copy(answers = answers.toMutableList().apply { set(page, a) })
}

/** Local only. Branching can copy an entry id into another chat. */
internal class QuestionDrafts(private val file: File, scope: CoroutineScope) {
    private val all = mutableStateMapOf<Pair<String, String>, QuestionDraft>()
    private val changed = Channel<Unit>(Channel.CONFLATED)

    init {
        runCatching {
            val rows = JSONArray(file.readText())
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val answers = row.getJSONArray("answers")
                val draft = QuestionDraft(List(answers.length()) { index ->
                    val a = answers.getJSONObject(index)
                    val choices = a.getJSONArray("selected")
                    Selection(List(choices.length(), choices::getInt).toSet(), a.getString("other"), a.getBoolean("skipped"))
                }, row.getInt("page"), row.getBoolean("dismissed"))
                all[row.getString("chat") to row.getString("entry")] = draft
            }
        }
        scope.launch { for (event in changed) { delay(200); save() } }
    }

    fun get(chat: String, entry: String, count: Int) = all[chat to entry]
        ?.takeIf { it.answers.size == count && it.page in 0..(if (count == 1) 0 else count) }
        ?: QuestionDraft(List(count) { Selection() })

    fun put(chat: String, entry: String, draft: QuestionDraft) {
        all[chat to entry] = draft
        changed.trySend(Unit)
    }

    fun drop(chat: String, entry: String? = null) {
        all.keys.toList().filter { it.first == chat && (entry == null || it.second == entry) }.forEach { all.remove(it) }
        changed.trySend(Unit)
    }

    @Synchronized fun save() {
        val rows = JSONArray()
        for ((key, draft) in all.toMap()) {
            val answers = draft.answers.map {
                JSONObject().put("selected", JSONArray(it.selected.toList())).put("other", it.other).put("skipped", it.skipped)
            }
            rows.put(JSONObject().put("chat", key.first).put("entry", key.second)
                .put("page", draft.page).put("dismissed", draft.dismissed).put("answers", JSONArray(answers)))
        }
        val tmp = File(file.path + ".tmp")
        runCatching { tmp.writeText(rows.toString()); tmp.renameTo(file) }
    }
}
