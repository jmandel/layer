package dev.mandel.layer.scroll

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import dev.mandel.layer.client.inference.Capabilities
import dev.mandel.layer.client.inference.InferenceEvent
import dev.mandel.layer.client.inference.InputModality
import dev.mandel.layer.client.inference.Profile
import dev.mandel.layer.client.inference.Provider
import dev.mandel.layer.client.inference.Usage
import dev.mandel.layer.design.LayerTheme
import dev.mandel.layer.scroll.ai.AiBackend
import dev.mandel.layer.scroll.ai.AiDescribeState
import dev.mandel.layer.scroll.ai.layerExplanation
import dev.mandel.layer.scroll.db.ScrollRepository
import dev.mandel.layer.scroll.model.Author
import dev.mandel.layer.scroll.model.MediaItem
import dev.mandel.layer.scroll.model.Network
import dev.mandel.layer.scroll.model.Post
import dev.mandel.layer.scroll.ui.ImageCache
import dev.mandel.layer.scroll.ui.MediaViewerOverlay
import dev.mandel.layer.scroll.ui.MediaViewerTarget
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** Run with am instrument -w dev.mandel.layer.scroll/.ReaderCheck on a fresh emulator profile.
 * Only the inference source and image bytes are fixtures. Drive the real reader through accessibility. */
class ReaderCheck : Instrumentation() {
    private val scope = CoroutineScope(Dispatchers.IO)
    private val profile = Profile("gemma", "Gemma 4 E2B · On device", modelId = "e2b",
        provider = Provider.GEMMA, inputs = setOf(InputModality.IMAGE))
    private val caps = Capabilities(1, emptyList(), listOf(profile), emptyMap(), true, false)
    private val url = "https://example.test/reader-check.png"
    private val saved = "A chart shows rising attendance."
    private val events = Channel<InferenceEvent>(Channel.UNLIMITED)
    private val backend = object : AiReaderBackend {
        override suspend fun transcribeUrl(imageUrl: String) = Result.success("")
        override suspend fun probeLayerCapabilities() = caps
        override fun describeViaLayer(imageUrl: String, profile: Profile, ocrText: String?,
            postContext: String?, allowCloud: Boolean): Flow<AiDescribeState> {
            check(profile == this@ReaderCheck.profile && !allowCloud)
            return layerExplanation(profile.label, events.receiveAsFlow())
        }
        override fun describeUrl(imageUrl: String, ocrText: String?, postContext: String?,
            allowDownload: Boolean): Flow<AiDescribeState> = flow {
            if (!allowDownload) {
                emit(AiDescribeState.Downloadable(AiBackend.PROMPT))
            } else {
                emit(AiDescribeState.Downloading(128_000_000, 512_000_000))
                awaitCancellation()
            }
        }
    }

    override fun onCreate(arguments: Bundle?) = start()

    override fun onStart() {
        val result = Bundle()
        try {
            exercise()
            result.putString("result", "PASS")
            finish(Activity.RESULT_OK, result)
        } catch (t: Throwable) {
            result.putString("failure", t.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        } finally {
            scope.cancel()
        }
    }

    private fun exercise() {
        val repo = ScrollRepository(targetContext)
        repo.saveImageInsight(url, "Attendance by month", saved)
        val reader = ReaderStore(scope, CompletableDeferred(Unit), repo, backend)
        reader.selectAiProfile(ModelPolicy.GEMINI_NANO_PROFILE_ID)
        val post = Post("x:1", Network.X, "1", "", Author(Network.X, "1", "lin", "Lin Park"),
            "Attendance", createdAtMs = 1, sortAtMs = 1, media = listOf(MediaItem(url, aspect = 2.5f)))
        val images = fixtureImages()
        val activity = startActivitySync(Intent(targetContext, RouteTestActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as RouteTestActivity
        runOnMainSync {
            activity.enableEdgeToEdge()
            activity.setContent {
                LayerTheme {
                    MediaViewerOverlay(
                        MediaViewerTarget(post, startInReader = true), images,
                        repo.imageInsights.collectAsState().value, emptySet(), emptyMap(),
                        reader.aiDescribeStates.collectAsState().value, reader.layerAiCaps.collectAsState().value,
                        reader.selectedAiProfileId.collectAsState().value, 1, reader::refreshLayerAiCapabilities,
                        reader::requestOcr, reader::requestAiDescription, reader::selectAiProfile,
                        reader::cancelAiDescription, {}, {}, {},
                    )
                }
            }
        }

        val regenerate = "Regenerate explanation"
        val stop = "Stop explaining this image"
        val connecting = "Connecting to Gemma 4 E2B…"
        waitFor(regenerate)
        waitFor("Switch")
        waitFor(saved)
        capture("ready")
        click("Switch")
        waitFor(profile.label)
        capture("picker")
        click(profile.label)
        waitFor(connecting)
        waitFor(stop)
        waitFor("Switch")
        capture("connecting")
        check(find(saved) == null && find(regenerate) == null)
        events.trySend(InferenceEvent.Delta("Attendance rose")).getOrThrow()
        waitFor("Streaming…")
        waitFor("Attendance rose")
        capture("first")
        events.trySend(InferenceEvent.Delta(" each month.")).getOrThrow()
        waitFor("Attendance rose each month.")
        capture("streaming")
        click(stop)
        waitFor(saved)
        waitFor(regenerate)
        capture("stopped")
        click(regenerate)
        waitFor(connecting)
        click(stop)
        waitFor(saved)
        click(regenerate)
        waitFor(connecting)
        events.trySend(InferenceEvent.Delta("May had the highest attendance.")).getOrThrow()
        waitFor("May had the highest attendance.")
        events.trySend(InferenceEvent.Completed(Usage())).getOrThrow()
        waitFor(regenerate)
        waitFor("Switch")
        check(find(stop) == null)
        capture("complete")
        click("Switch")
        tapNano()
        waitFor("Download Gemini Nano")
        click("Switch")
        tapNano()
        waitFor(stop)
        capture("download")
        check(find("May had the highest attendance.") == null)
        check(reader.aiDescribeStates.value[url] is AiDescribeState.Downloading)
        click(stop)
        waitFor("May had the highest attendance.")
        runOnMainSync { activity.finish() }
    }

    private fun find(label: String, node: AccessibilityNodeInfo? = uiAutomation.rootInActiveWindow): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
        for (i in 0 until node.childCount) find(label, node.getChild(i))?.let { return it }
        return null
    }

    private fun waitFor(label: String): AccessibilityNodeInfo {
        val until = SystemClock.elapsedRealtime() + 20000
        while (true) {
            find(label)?.let { return it }
            check(SystemClock.elapsedRealtime() < until) { "Timed out waiting for $label" }
            SystemClock.sleep(70)
        }
    }

    private fun click(label: String) {
        var node = waitFor(label)
        while (!node.isClickable) node = checkNotNull(node.parent)
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun tapNano() {
        waitFor("Done")
        SystemClock.sleep(400)
        click(AiBackend.PROMPT.label)
    }

    private fun capture(name: String) {
        SystemClock.sleep(400)
        val image = checkNotNull(uiAutomation.takeScreenshot())
        File(targetContext.filesDir, "reader-$name.png").outputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        image.recycle()
    }

    private fun fixtureImages(): ImageCache {
        val bmp = Bitmap.createBitmap(1000, 400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(239, 244, 243))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 32f }
        listOf("Jan", "Feb", "Mar", "Apr", "May").forEachIndexed { i, month ->
            val x = i * 184f + 78f
            paint.color = Color.rgb(57, 107, 99)
            canvas.drawRoundRect(x, 230f - i * 48f, x + 108f, 316f, 8f, 8f, paint)
            canvas.drawText(month, x + 24f, 362f, paint)
        }
        val bytes = ByteArrayOutputStream().apply { bmp.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
        bmp.recycle()
        return ImageCache(targetContext, OkHttpClient.Builder().addInterceptor {
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bytes.toResponseBody()).build()
        }.build())
    }
}
