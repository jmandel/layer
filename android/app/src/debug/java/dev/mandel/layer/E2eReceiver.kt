package dev.mandel.layer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONObject

/**
 * Debug-only test hook for tools/e2e-sync, over `adb shell am broadcast -n
 * dev.mandel.layer/.E2eReceiver --es op ...`. Touches only "test.*"
 * collections. The result comes back as the broadcast's result data.
 *
 *   op=set   coll id value   write {"v": value}
 *   op=get   coll id         → the record's JSON, or ""
 *   op=watch lease          act like an app on screen (sync every 15 s)
 *   op=unwatch
 *   op=sync                 one sync now (like opening an app)
 */
class E2eReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Layer.init(context)
        val pending = goAsync()
        Thread {
            val out = runCatching {
                val coll = intent.getStringExtra("coll") ?: "test.e2e"
                require(coll.startsWith("test.")) { "test.* collections only" }
                when (intent.getStringExtra("op")) {
                    "set" -> {
                        val n = Layer.node()
                        n.set(coll, intent.getStringExtra("id"), JSONObject().put("v", intent.getStringExtra("value")).toString())
                        n.flush()
                        Layer.onChange()
                        "ok"
                    }
                    "get" -> Layer.node().get(coll, intent.getStringExtra("id"))
                    "watch" -> { Layer.watch(intent.getStringExtra("lease")?.toLong() ?: 120_000, true); "ok" }
                    "unwatch" -> { Layer.unwatch(); "ok" }
                    "sync" -> Layer.syncNow().getOrThrow()
                    else -> error("unknown op")
                }
            }.getOrElse { "error: ${it.message}" }
            pending.resultData = out
            pending.finish()
        }.start()
    }
}
