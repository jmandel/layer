package dev.mandel.layer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.json.JSONArray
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
 *   op=acl   pkg method coll [id]
 *                           what the access policy (core/access) answers when
 *                           package pkg calls method (list, get or set) on coll:
 *                           "allowed" (list: and how many records it would see)
 *                           or "denied: ...". Evaluates the policy only and reads
 *                           no values; a shell caller can't reach the policy
 *                           through the provider (the signature permission stops it).
 */
class E2eReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Layer.init(context)
        val pending = goAsync()
        Thread {
            val out = runCatching {
                if (intent.getStringExtra("op") == "acl") return@runCatching acl(intent)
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

    private fun acl(intent: Intent): String {
        val pkg = intent.getStringExtra("pkg") ?: error("pkg required")
        val coll = intent.getStringExtra("coll") ?: error("coll required")
        val id = intent.getStringExtra("id") ?: "x"
        Layer.declareFrom(pkg)
        val a = Layer.access
        return runCatching {
            when (intent.getStringExtra("method")) {
                "list", "ids", "deleted" -> {
                    if (!a.canSeeCollection(pkg, coll)) error("access denied: $pkg may not read $coll")
                    "allowed (${JSONArray(a.filterIDs(pkg, coll, Layer.node().iDs(coll))).length()} records visible)"
                }
                "get" -> { a.checkRead(pkg, coll, id); "allowed" }
                "set" -> { a.checkWrite(pkg, coll, id, intent.getStringExtra("json") ?: "{\"v\":1}"); "allowed" }
                else -> error("method must be list, get or set")
            }
        }.getOrElse { "denied: ${it.message}" }
    }
}
