package dev.mandel.layer.helm

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.mandel.layer.client.LayerClient
import dev.mandel.layer.helm.call.*
import kotlinx.coroutines.*
import org.json.JSONObject

/** Debug APK only. The shell can request a test line, but approval stays in the UI. */
class VoiceSoakReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!BuildConfig.DEBUG) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                pending.resultData = runCatching { execute(context.applicationContext, intent) }
                    .getOrElse { JSONObject().put("error", it.message ?: it.javaClass.simpleName) }.toString()
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun execute(context: Context, intent: Intent): JSONObject {
        val agent = context.agent
        fun arg(name: String) = requireNotNull(intent.getStringExtra(name)?.takeIf { it.isNotBlank() }) {
            "Missing $name"
        }
        fun chatId() = arg("chatId").also { require(it.startsWith("soak-")) }
        fun callId() = arg("callId").also {
            val row = checkNotNull(agent.calls.detail(it).value).summary
            require(row.chatId.startsWith("soak-") && row.normalizedNumber.startsWith(TEST_PREFIX))
        }
        val result = JSONObject()
        fun create(entries: List<Entry>, wake: Boolean = true): String {
            val id = "soak-" + newId()
            // Call completion also wakes the coordinator, independently of wakeOnRemoteFinal.
            val off = if (wake) emptySet() else setOf(Tools.Group.CALLS)
            agent.addChat(Chat(id, arg("title"), entries, entries.last().id,
                updatedAt = System.currentTimeMillis(), off = off))
            result.put("chatId", id)
            return id
        }
        when (arg("op")) {
            "dial" -> {
                val number = arg("number")
                require(number.startsWith(TEST_PREFIX)) { "Only +999 test lines are allowed" }
                DialPolicy.normalize(number)
                val driver = when (arg("driver")) {
                    "direct" -> DriverConfig.Script()
                    "fast-voice" -> DriverConfig.Cascade("fast-local")
                    "gemini-live" -> DriverConfig.GeminiLive("", "")
                    else -> error("Unknown driver")
                }
                val wake = intent.getBooleanExtra("wake", false)
                val spec = CallSpec(number, arg("goal"), driver = driver, maxDurationSec = 90,
                    wakeOnRemoteFinal = wake)
                val id = create(listOf(Entry(parent = null, kind = Entry.Kind.OWNER, text = spec.goal)), wake)
                result.put("callId", agent.calls.requestCall(id, spec).id)
            }
            "dtmf" -> agent.calls.scriptDtmf(callId(), arg("digits"))
            "say" -> agent.calls.scriptSay(callId(), arg("text"))
            "hangup" -> agent.calls.hangup(callId())
            "seed_ooo" -> {
                val tool = Entry(parent = null, kind = Entry.Kind.TOOL, at = 30,
                    tool = ToolRun("call", "js", "{}", "private", ToolRun.State.DONE))
                val say = Entry(parent = tool.id, kind = Entry.Kind.SAY, text = "Finished", at = 40)
                create(listOf(tool, say, Entry(parent = say.id, kind = Entry.Kind.MESSAGE, text = "Queued", at = 20)))
                agent.syncNow()
            }
            "sync_status" -> {
                val id = chatId()
                val local = checkNotNull(agent.chats.db.skeleton(id))
                val record = LayerClient(context).listAllPaged(Sync.CHAT).optJSONObject(id)
                var settled = record != null
                if (record != null) {
                    val remote = Sync.remote(id, record)
                    check(remote.entries.map { it.at } == listOf(30L, 40L, 20L))
                    Sync.syncChat(local, record, push = { settled = false }, edit = { settled = false })
                }
                result.put("settled", settled)
            }
            "purge" -> agent.purgeNow(chatId())
            else -> error("Unknown operation")
        }
        return result
    }
}
