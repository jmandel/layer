package dev.mandel.layer

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.database.ContentObserver
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import dev.mandel.layer.remote.DoorLabels
import dev.mandel.layer.remote.RemoteDoorActivity
import dev.mandel.layer.remote.RemoteDoorController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/** Setup, status and manual sync for the layer on this phone. */
class MainActivity : Activity() {
    private lateinit var col: LinearLayout
    private lateinit var status: TextView
    private var waitingBox: LinearLayout? = null
    private var doorButton: Button? = null
    private var doorWatch: CoroutineScope? = null
    private var waiting: List<Waiting.Item> = emptyList()
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var loadingWaiting = false
    @Volatile private var waitingAgain = false

    /** Any collection or the sync status changed (a sync landed, an app wrote): recheck what's waiting. */
    private val changes = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) = refreshWaiting()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Layer.init(this)
        RemoteDoorController.init(this)
        intent?.data?.let(::handleJoin)
        val perms = buildList {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (perms.isNotEmpty()) requestPermissions(perms.toTypedArray(), 1)
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.data?.let(::handleJoin)
        render()
    }

    override fun onResume() {
        super.onResume()
        // Opening the app is a sync moment: pull from woodear, then redraw.
        if (Layer.hasDevice && Layer.joined) background { Layer.syncNow() }
        contentResolver.registerContentObserver(android.net.Uri.parse("content://${Layer.AUTHORITY}"), true, changes)
        refreshWaiting()
        RemoteDoorController.refreshHelperStatus(this)
        watchDoor()
    }

    override fun onPause() {
        super.onPause()
        doorWatch?.cancel()
        doorWatch = null
        contentResolver.unregisterContentObserver(changes)
    }

    /** Keep the "Remote agent access" button's state and time left current while on screen. */
    private fun watchDoor() {
        doorWatch?.cancel()
        doorWatch = MainScope().also { scope ->
            scope.launch {
                RemoteDoorController.state.collectLatest { s ->
                    while (true) {
                        showDoor()
                        if (!s.doorOpen) break
                        delay(5_000)
                    }
                }
            }
        }
    }

    private fun showDoor() {
        doorButton?.text = DoorLabels.homeEntry(RemoteDoorController.state.value, System.currentTimeMillis())
    }

    /** Recompute "Waiting for you" off the main thread; coalesces bursts of change notifications. */
    private fun refreshWaiting() {
        if (!Layer.hasDevice || !Layer.joined) return
        if (loadingWaiting) { waitingAgain = true; return }
        loadingWaiting = true
        io.execute {
            do {
                waitingAgain = false
                val items = runCatching { Waiting.load(this) }.getOrNull()
                if (items != null) main.post { waiting = items; showWaiting() }
            } while (waitingAgain)
            loadingWaiting = false
        }
    }

    /** "Waiting for you": one row per thing, hidden when there's nothing. */
    private fun showWaiting() {
        val box = waitingBox ?: return
        box.removeAllViews()
        box.visibility = if (waiting.isEmpty()) View.GONE else View.VISIBLE
        if (waiting.isEmpty()) return
        box.addView(TextView(this).apply {
            text = "Waiting for you"; textSize = 18f; setTypeface(typeface, Typeface.BOLD); setPadding(0, 8, 0, 0)
        })
        for (w in waiting) when (w) {
            is Waiting.Device -> waitingRow(
                "${w.request.member.name} (${w.request.member.kind}) asks to open ${w.app}",
                w.code, mono = true, action = "Review",
            ) {
                val i = Waiting.allowIntent(this, w) ?: return@waitingRow toast("${w.app} isn't installed on this phone; allow it from a device that has it")
                startActivity(i)
            }
            is Waiting.AppAccess -> waitingRow(
                "${w.app} asks to ${if (w.write) "change" else "read"} ${w.prefix}", null, mono = false, action = "Review",
            ) { startActivity(Intent(this, AccessActivity::class.java)) }
            is Waiting.SyncFailing -> waitingRow(
                "Sync with woodear has failed since ${ago(w.lastOkAt)}", w.error, mono = false, action = "Retry",
            ) { background { Layer.syncNow().getOrThrow() } }
        }
    }

    private fun waitingRow(title: String, detail: String?, mono: Boolean, action: String, onClick: () -> Unit) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply { text = title; textSize = 15f })
        if (detail != null) texts.addView(TextView(this).apply {
            text = detail; textSize = 13f; maxLines = 2
            if (mono) { typeface = Typeface.MONOSPACE; textSize = 15f }
        })
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = action
            setOnClickListener { runCatching(onClick).onFailure { toast(it.message ?: "$it") } }
        })
        waitingBox?.addView(row)
    }

    private fun handleJoin(uri: Uri) {
        if (uri.scheme != "layer" || uri.host != "join") return
        val pinned = uri.getQueryParameter("pinned").orEmpty()
        val peers = uri.getQueryParameter("peers").orEmpty()
        if (pinned.isEmpty() || peers.isEmpty()) return toast("join link is missing pinned or peers")
        Layer.applyJoin(pinned, peers)
        Layer.schedulePeriodic()
        Nightly.schedule(this)
        toast("joined; once woodear has added this device, tap Sync with woodear")
    }

    private fun background(work: () -> Unit) = thread {
        runCatching(work).onFailure { e -> runOnUiThread { toast(e.message ?: e.toString()) } }
        runOnUiThread { render() }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun ago(t: Long) = if (t == 0L) "never" else DateUtils.getRelativeTimeSpanString(t).toString()

    private fun render() {
        waitingBox = null
        doorButton = null
        val pad = (16 * resources.displayMetrics.density).toInt()
        col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        setContentView(ScrollView(this).apply { addView(col) })
        heading("Layer")

        if (!Layer.hasDevice) {
            text("This phone has no device key yet. It's generated here and never leaves the phone; the Android Keystore protects it at rest.")
            val name = EditText(this).apply { setText(Build.MODEL); hint = "device name" }
            col.addView(name)
            button("Create device key") {
                Layer.createDevice(name.text.toString().trim().ifEmpty { Build.MODEL })
                render()
            }
            return
        }

        val card = runCatching { Layer.card() }.getOrElse { "error: ${it.message}" }
        if (!Layer.joined || !Layer.isOpen) {
            text("Device ${runCatching { Layer.deviceId() }.getOrDefault("?")}. To add it, run on woodear:")
            mono("layer add $card")
            button("Copy that command") {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("layer add", "layer add $card"))
            }
        }
        if (!Layer.joined) {
            text("Then open the link from `layer invite` on woodear, or paste it here:")
            val link = EditText(this).apply { hint = "layer://join?pinned=…&peers=…" }
            col.addView(link)
            button("Join") { handleJoin(Uri.parse(link.text.toString().trim())); render() }
            return
        }

        waitingBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 0, 16) }
        col.addView(waitingBox)
        showWaiting()
        refreshWaiting()

        status = text("")
        val (syncAt, sync) = Layer.lastSync()
        val (btAt, bt) = Layer.lastBt()
        val st = runCatching { Layer.status() }.getOrNull()
        status.text = buildString {
            if (st != null) {
                appendLine("${st.getString("name")}  ·  ${st.getString("device")}")
                appendLine("devices (roster v${st.getInt("roster")}):")
                val devs = st.getJSONArray("devices")
                for (i in 0 until devs.length()) {
                    val d = devs.getJSONObject(i)
                    appendLine("  ${d.getString("name")}${if (d.optBoolean("me")) " (this phone)" else ""}")
                }
                if (st.getInt("pending") > 0) appendLine("unsaved changes: ${st.getInt("pending")}")
                st.optJSONArray("rejected")?.let { if (it.length() > 0) appendLine("rejected segments: ${it.length()}") }
            } else {
                appendLine("not opened yet (has woodear added this device?)")
            }
            appendLine()
            appendLine("woodear: ${ago(syncAt)}  $sync")
            appendLine("other phone: ${ago(btAt)}  $bt")
        }

        button("Sync with woodear") { background { Layer.syncNow().getOrThrow() } }
        button("Sync with other phone (Bluetooth, 2 min)") {
            BtSyncService.start(this, 120_000)
            toast("tap the same button on the other phone")
        }

        button("Apps with access") { startActivity(Intent(this, AccessActivity::class.java)) }
        doorButton = button("Remote agent access") { startActivity(Intent(this, RemoteDoorActivity::class.java)) }
        showDoor()
        button("Trash") { startActivity(Intent(this, TrashActivity::class.java)) }

        heading("Test records")
        text("Each phone writes test.ping/<its name>; watch them appear on the other device and on woodear (`layer ls test.ping`).")
        button("Write test record") {
            background {
                val n = Layer.node()
                val me = JSONObject(n.status()).getString("name")
                n.set("test.ping", me, JSONObject().put("at", System.currentTimeMillis()).put("model", Build.MODEL).toString())
                n.flush()
                Layer.onChange()
            }
        }
        if (st != null) {
            val n = Layer.node()
            val ids = JSONArray(n.iDs("test.ping"))
            for (i in 0 until ids.length()) {
                val id = ids.getString(i)
                val rec = JSONObject(n.get("test.ping", id))
                mono("$id  ${ago(rec.optLong("at"))}  ${rec.optString("model")}")
            }
        }
    }

    private fun heading(s: String) = col.addView(TextView(this).apply {
        text = s; textSize = 22f; setTypeface(typeface, Typeface.BOLD); setPadding(0, 24, 0, 12)
    })

    private fun text(s: String) = TextView(this).apply { text = s; textSize = 16f; setTextIsSelectable(true) }
        .also { col.addView(it) }

    private fun mono(s: String) = col.addView(TextView(this).apply {
        text = s; typeface = Typeface.MONOSPACE; textSize = 13f; setTextIsSelectable(true); setPadding(0, 8, 0, 8)
    })

    private fun button(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        setOnClickListener(View.OnClickListener { runCatching(onClick).onFailure { toast(it.message ?: "$it") } })
    }.also { col.addView(it) }
}
