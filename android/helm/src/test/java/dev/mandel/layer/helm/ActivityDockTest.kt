package dev.mandel.layer.helm

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import dev.mandel.layer.helm.call.AudioControl
import dev.mandel.layer.helm.call.CallManager
import dev.mandel.layer.helm.call.CallPhase
import dev.mandel.layer.helm.call.CallState
import dev.mandel.layer.helm.call.CallSummary
import dev.mandel.layer.helm.call.DriverConfig
import dev.mandel.layer.helm.call.DriverState
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(application = HelmApp::class, qualifiers = "w411dp-h800dp-mdpi")
class ActivityDockTest {
    private var activeActivity: ComponentActivity? = null

    @After fun cleanup() {
        activeActivity?.let {
            it.setContent {}
            pump(it, 5)
        }
        activeActivity = null
        ShadowChoreographer.reset()
    }

    private fun findRoot(view: View): RootForTest? {
        if (view is RootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) findRoot(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun walk(node: SemanticsNode): Sequence<SemanticsNode> = sequence {
        yield(node)
        for (child in node.children) yieldAll(walk(child))
    }

    private fun pump(activity: ComponentActivity, frames: Int = 20) {
        repeat(frames) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        }
        activity.window.decorView.requestLayout()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
    }

    private fun tap(view: View, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
        val up = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_UP, x, y, 0)
        view.dispatchTouchEvent(down)
        view.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
    }

    private class StubDrawableContext(base: Context) : ContextWrapper(base) {
        @Suppress("DEPRECATION")
        private val stub = object : Resources(base.assets, base.resources.displayMetrics, base.resources.configuration) {
            private val pixel = BitmapDrawable(this, Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
            override fun getValue(id: Int, outValue: TypedValue, resolveRefs: Boolean) {
                outValue.type = TypedValue.TYPE_STRING
                outValue.string = "res/drawable/stub_$id.png"
                outValue.assetCookie = 1
                outValue.density = 160
            }
            override fun getDrawable(id: Int, theme: Theme?): Drawable = pixel
            override fun getDrawableForDensity(id: Int, density: Int, theme: Theme?): Drawable = pixel
        }
        override fun getResources(): Resources = stub
    }

    @Test fun tappingCallPillOpensCallAfterDockWasAlreadyMounted() {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val app = RuntimeEnvironment.getApplication() as HelmApp
        val agent = app.agent
        val chat = Chat("chat-call-dock", "Find coffee")
        val opened = mutableListOf<ChatDetail?>()
        var scrolledUp by mutableStateOf(true)
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).apply {
            get().setTheme(android.R.style.Theme_Material_NoActionBar)
        }.setup().get()
        activeActivity = activity
        val uiContext = StubDrawableContext(activity)
        activity.setContent {
            CompositionLocalProvider(LocalContext provides uiContext) {
                HelmTheme {
                    Box(Modifier.fillMaxWidth()) {
                        ChatDock(
                            agent = agent,
                            chat = chat,
                            idle = false,
                            summary = GroupSummary(),
                            selected = null,
                            screens = emptyList(),
                            gutter = 16.dp,
                            newest = { if (scrolledUp) ({ }) else null },
                            onDetail = { opened += it },
                            onAsk = {},
                        )
                    }
                }
            }
        }
        pump(activity)

        // Now an outgoing call starts after LiveDock has already mounted with dockCall == null.
        val call = CallSummary(
            id = "call-montys",
            chatId = chat.id,
            number = "+16085550100",
            normalizedNumber = "+16085550100",
            displayLabel = "Monty's Blue Plate Diner",
            goal = "Confirm hours",
            sharedFacts = emptyList(),
            driver = DriverConfig.Script(),
            state = CallState.ACTIVE,
            driverState = DriverState.IDLE,
            phase = CallPhase.HUMAN,
            control = AudioControl(),
            startedAt = 1_000L,
            connectedAt = 2_000L,
            endedAt = null,
            maxDurationSec = null,
            endReason = null,
        )
        val callsField = CallManager::class.java.getDeclaredField("calls").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = callsField.get(agent.calls) as MutableStateFlow<List<CallSummary>>
        flow.value = listOf(call)
        scrolledUp = false
        pump(activity)

        val root = checkNotNull(findRoot(activity.window.decorView))
        val pill = walk(root.semanticsOwner.unmergedRootSemanticsNode).firstOrNull {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { d -> d.contains("Monty's Blue Plate Diner") } == true
        }
        assertNotNull("Call pill should be rendered in LiveDock", pill)
        val bounds = pill!!.boundsInRoot
        tap(root as View, bounds.center.x, bounds.center.y)
        pump(activity, 3)

        assertEquals(listOf<ChatDetail?>(ChatDetail.Call(chat.id, call.id)), opened)

        // Also check accessibility action click path.
        opened.clear()
        pill.config.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
        pump(activity, 2)
        assertEquals(listOf<ChatDetail?>(ChatDetail.Call(chat.id, call.id)), opened)
    }
}
