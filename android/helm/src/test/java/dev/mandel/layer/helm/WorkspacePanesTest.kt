package dev.mandel.layer.helm

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import dev.mandel.layer.helm.server.IHelmServer
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer

/** Unit tests are packaged without the strings a text field has for TalkBack. */
private class WithoutStrings(base: Context) : ContextWrapper(base) {
    @Suppress("DEPRECATION")
    private val blank = object : Resources(base.assets, base.resources.displayMetrics, base.resources.configuration) {
        override fun getText(id: Int): CharSequence = ""
    }
    override fun getResources(): Resources = blank
}

/** The workspace as [HelmUi] puts it together, with counters for panes. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w673dp-h800dp-mdpi")
class WorkspacePanesTest {
    private val rest = Nav().open(ActiveDest.Chat("a"))
    private val detail = rest.showDetail(ChatDetail.Board)
    private val composed = mutableListOf<String>()
    private val disposed = mutableListOf<String>()
    private val left = mutableMapOf<Pane, Int>()
    private val taps = mutableMapOf<Pane, Int>()
    private val sizes = mutableMapOf<Pane, Int>()
    private val kept = mutableListOf<Float?>()
    private var transient by mutableStateOf<Pane?>(null)
    private var transientBacks = 0
    private var crease by mutableStateOf<Posture?>(null)
    private var rail = HOME_RAIL
    private var fraction by mutableStateOf<Float?>(null)
    private var inDetail: (@Composable () -> Unit)? = null
    private var dispatched = 0
    private var serial = 0
    private val serials = mutableMapOf<Pane, Int>()
    private val navigation = OwnerNavigation(rest) { dispatched++ }
    private lateinit var activity: ComponentActivity

    private fun show() {
        // Otherwise a whole animation runs before the first frame is seen.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        activity = Robolectric.buildActivity(ComponentActivity::class.java).apply {
            get().setTheme(android.R.style.Theme_Material_NoActionBar)
        }.setup().get()
        activity.setContent {
            val nav = navigation.nav
            val motion = remember { PaneMotion(nav) }
            val states = rememberSaveableStateHolder()
            BackHandler(nav.open != null) { navigation.nav.back()?.let(navigation::dispatch) }
            Box(Modifier.fillMaxSize()) {
                val before = resolvePaneLayout(673f, 800f, 664f, true, rail, crease)
                val after = resolvePaneLayout(673f, 800f, 664f, false, fraction, crease)
                val open = nav.open?.active?.detail != null
                val layout = if (open) after else before
                val strip = stripBetween(before, after)
                val other = motion.other(navigation, strip) { navigation.dispatch(nav.closeDetail()) }
                val sliding = strip.takeIf { other != null }
                val drag = rememberDividerDrag(layout, !open, navigation,
                    { navigation.dispatch(navigation.nav.closeDetail()) { motion.skipTo(navigation.nav) } }) {
                    kept += it
                    if (open) fraction = it
                }
                val pushed = if (strip == null || !open) null
                    else stripBetween(before, resolvePaneLayout(673f, 800f, 664f, false, 0f, crease))
                val coming = if (pushed != null && drag.under) nav.closeDetail() else null
                val arrange = {
                    sliding?.at(motion.progress.value, 1f)
                        ?: if (drag.active) drag.arrange(layout, nav.project(layout.split), 1f, pushed)
                        else layout.arrange(nav.project(layout.split), 1f)
                }
                CompositionLocalProvider(LocalNavigation provides navigation) {
                    WorkspacePanes(paneSlots(nav, layout, other = other ?: coming, otherLayout = if (open) before else after), layout, states,
                        arrange, drag.takeIf { sliding == null && layout.split && !layout.fixed }, { kept += it }, {},
                        { navigation.dispatch(nav.closeDetail()) }) { slot ->
                        val key = "${slot.pane}"
                        val mine = rememberSaveable { ++serial }
                        serials[slot.pane] = mine
                        DisposableEffect(Unit) { composed += key; onDispose { disposed += key } }
                        BackHandler(transient == slot.pane) { transientBacks++ }
                        var tapped by remember { mutableIntStateOf(0) }
                        Box(Modifier.fillMaxSize().clickable { tapped++; taps[slot.pane] = tapped }.onGloballyPositioned {
                            left[slot.pane] = it.positionInRoot().x.toInt()
                            sizes[slot.pane] = it.size.width
                        }) { if (slot.pane == Pane.Detail) inDetail?.invoke() }
                    }
                }
            }
        }
        pass(100)
    }

    /** A frame still asked for when a test ends, as by a blinking cursor, is one Compose waits for in all the next. */
    @After fun close() {
        activity.setContent {}
        pass(100)
    }

    private val canvas = Canvas(Bitmap.createBitmap(673, 800, Bitmap.Config.ARGB_8888))

    /** Compose measures and places when its view is drawn, which nothing here does by itself. */
    private fun pass(ms: Long) = repeat((ms / 16).toInt().coerceAtLeast(1)) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        activity.window.decorView.draw(canvas)
    }
    private fun go(next: Nav) { navigation.dispatch(next) }
    private fun back() = activity.onBackPressedDispatcher.onBackPressed()

    private var downAt = 0L
    private fun send(action: Int, at: Pair<Float, Float>) {
        if (action == MotionEvent.ACTION_DOWN) downAt = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, at.first, at.second, 0)
        activity.window.decorView.dispatchTouchEvent(event)
        event.recycle()
        pass(16)
    }

    private fun touch(vararg points: Pair<Float, Float>) {
        send(MotionEvent.ACTION_DOWN, points.first())
        points.drop(1).forEach { send(MotionEvent.ACTION_MOVE, it) }
        send(MotionEvent.ACTION_UP, points.last())
    }

    @Test fun activeIsComposedOnceWhileHomeLeavesAndTheDetailComes() {
        show()
        assertEquals(setOf("Home", "Active"), composed.toSet())
        go(detail)
        pass(100)
        assertTrue(left.getValue(Pane.Active) in 1..255)
        assertTrue(left.getValue(Pane.Home) < 0 && left.getValue(Pane.Detail) in 338..672)
        assertEquals("Home is moved, not squeezed", 255, sizes[Pane.Home])
        assertTrue(disposed.isEmpty())
        pass(400)
        assertEquals(listOf("Home"), disposed)
        assertEquals(1, composed.count { it == "Active" })
        assertEquals(listOf(0, 337), listOf(left[Pane.Active], left[Pane.Detail]))
    }

    @Test fun closingAndReopeningHalfwayKeepsTheSameDetail() {
        show()
        go(detail)
        pass(500)
        val was = serials[Pane.Detail]
        go(rest)
        pass(80)
        go(detail)
        pass(500)
        assertEquals(was, serials[Pane.Detail])
        assertEquals(1, composed.count { it == "Active" })
        assertEquals(1, composed.count { it == "Detail" })
        go(rest)
        pass(500)
        assertEquals(1, disposed.count { it == "Detail" })
    }

    @Test fun backGoesToWhatIsTransientThenToTheRoot() {
        show()
        go(detail)
        pass(500)
        transient = Pane.Active
        pass(50)
        back()
        pass(50)
        assertEquals(1, transientBacks)
        assertEquals(detail, navigation.nav)
        transient = null
        pass(50)
        back()
        pass(50)
        assertEquals(rest, navigation.nav)
        // The detail is still in view, but its handlers no longer count.
        transient = Pane.Detail
        pass(32)
        assertTrue("Detail" !in disposed)
        back()
        assertEquals(1, transientBacks)
        assertNull(navigation.nav.open)
    }

    @Test fun aBackSwipeClosesNothingUntilItIsLetGo() {
        show()
        go(detail)
        pass(500)
        val before = dispatched
        val dispatcher = activity.onBackPressedDispatcher
        fun event(progress: Float) = BackEventCompat(0f, 400f, progress, BackEventCompat.EDGE_LEFT)
        fun swipe() {
            dispatcher.dispatchOnBackStarted(event(0f))
            pass(32)
            dispatcher.dispatchOnBackProgressed(event(.5f))
            pass(32)
        }
        swipe()
        assertTrue("Home shows", left.getValue(Pane.Home) in -254..-1)
        assertEquals(128, left.getValue(Pane.Active))
        assertEquals(detail, navigation.nav)
        dispatcher.dispatchOnBackCancelled()
        pass(500)
        assertEquals(0, left[Pane.Active])
        assertEquals(before, dispatched)
        swipe()
        back()
        pass(500)
        assertEquals(rest, navigation.nav)
        assertEquals(before + 1, dispatched)
        assertEquals(256, left[Pane.Active])
        assertEquals(1, composed.count { it == "Active" })
    }

    @Test fun anUnsavedEditIsAskedAboutWithoutAPreview() {
        show()
        go(detail)
        pass(500)
        navigation.dirty = true
        pass(50)
        activity.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 400f, 0f, BackEventCompat.EDGE_LEFT))
        activity.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 400f, .5f, BackEventCompat.EDGE_LEFT))
        pass(50)
        assertEquals(0, left[Pane.Active])
        back()
        pass(50)
        assertEquals(detail, navigation.nav)
        assertTrue(navigation.pending != null)
    }

    @Test fun whatIsLeavingTakesNoTouch() {
        show()
        touch(100f to 200f)
        assertEquals(1, taps[Pane.Home])
        go(detail)
        pass(48)
        assertFalse("Home" in disposed)
        touch(20f to 200f)
        pass(500)
        assertEquals(1, taps[Pane.Home])
    }

    @Test fun aFingerAlreadyDownOnWhatIsLeavingDoesNothing() {
        show()
        go(detail)
        pass(500)
        touch(500f to 200f)
        assertEquals(1, taps[Pane.Detail])
        send(MotionEvent.ACTION_DOWN, 500f to 200f)
        go(rest)
        pass(48)
        assertTrue("Still under the finger", left.getValue(Pane.Detail) in 338..499)
        send(MotionEvent.ACTION_UP, 500f to 200f)
        assertFalse("Detail" in disposed)
        pass(500)
        assertEquals(1, taps[Pane.Detail])
        assertEquals(rest, navigation.nav)
        touch(500f to 200f)
        assertEquals("What stays takes the next one", 1, taps[Pane.Active])
    }

    /** While it slides there's no divider, whose going away would have ended the touch by itself. */
    @Test fun aFingerDownOnWhatIsComingDoesNothingOnceItLeavesAgain() {
        show()
        go(detail)
        pass(192)
        assertTrue("Still sliding in", left.getValue(Pane.Detail) in 338..500)
        send(MotionEvent.ACTION_DOWN, 640f to 200f)
        go(rest)
        pass(32)
        assertTrue("Still under the finger", left.getValue(Pane.Detail) in 338..639)
        send(MotionEvent.ACTION_UP, 640f to 200f)
        assertFalse("Detail" in disposed)
        pass(500)
        assertNull(taps[Pane.Detail])
    }

    @Config(application = HelmApp::class)
    @Test fun aFieldFoundWhileItsPaneLeavesDoesNotTakeTheFocus() {
        val use = mutableLongStateOf(0L)
        var asked = CountDownLatch(1)
        var answer = CountDownLatch(1)
        var focused = 0
        val inside = FocusRequester()
        val phone = object : IHelmServer.Default() {
            override fun field(screen: Int): String {
                asked.countDown()
                answer.await(10, TimeUnit.SECONDS)
                return "typed"
            }
        }
        @Suppress("UNCHECKED_CAST")
        val server = Phone::class.java.getDeclaredField("_server").apply { isAccessible = true }.get(Phone) as MutableStateFlow<IHelmServer?>
        inDetail = {
            val context = LocalContext.current
            CompositionLocalProvider(LocalContext provides remember(context) { WithoutStrings(context) }) {
                // Focus can't come into a pane that's leaving, but could still move inside it.
                Box(Modifier.focusRequester(inside).focusable())
                FieldBox(7, use, Modifier.onFocusChanged { if (it.isFocused) focused++ })
            }
        }
        fun find() {
            use.longValue++
            pass(32)
            // Its delay runs on the real clock, and comes back to this thread.
            repeat(500) { if (asked.count > 0) { Thread.sleep(20); pass(16) } }
            assertEquals("The field is asked for", 0L, asked.count)
        }
        fun answered() {
            answer.countDown()
            // It comes back from a real thread, in no time the clock here knows of.
            repeat(5) { Thread.sleep(20); pass(16) }
        }
        server.value = phone
        try {
            show()
            go(detail)
            pass(500)
            find()
            inside.requestFocus()
            go(rest)
            pass(32)
            answered()
            assertFalse("Detail" in disposed)
            assertEquals(0, focused)
            pass(500)
            assertTrue("Detail" in disposed)
            // The same answer in a pane that stays.
            asked = CountDownLatch(1)
            answer = CountDownLatch(1)
            go(detail)
            pass(500)
            find()
            answered()
            assertEquals(1, focused)
        } finally {
            answer.countDown()
            server.value = null
        }
    }

    @Test fun aDividerLetGoBeforeACancelledBackSwipeStillSettles() {
        crease = Posture(336, 0, 336, 800, horizontal = false, halfOpen = false, separating = false, occluding = false)
        show()
        go(detail)
        pass(500)
        val settled = left.getValue(Pane.Detail)
        // Near enough to the crease to be on its way back there.
        touch(336f to 400f, 300f to 400f, 318f to 400f, 318f to 400f)
        assertTrue(kept.isEmpty())
        assertTrue("Still moving", left.getValue(Pane.Detail) < settled)
        val dispatcher = activity.onBackPressedDispatcher
        dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 400f, 0f, BackEventCompat.EDGE_LEFT))
        dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 400f, .5f, BackEventCompat.EDGE_LEFT))
        pass(32)
        assertTrue("Home shows", left.getValue(Pane.Active) > 0)
        dispatcher.dispatchOnBackCancelled()
        pass(500)
        assertEquals(1, kept.size)
        assertEquals(336.5f / 672f, kept.single()!!, .001f)
        assertEquals(0, left[Pane.Active])
        assertEquals("Half a pixel may round either way", settled.toFloat(), left.getValue(Pane.Detail).toFloat(), 1f)
        assertEquals(detail, navigation.nav)
    }

    @Test fun theDividerLeavesTapsBesideItToTheContent() {
        show() // The line is at 255.
        touch(275f to 400f)
        assertEquals("Beside the grip", 1, taps[Pane.Active])
        touch(258f to 400f)
        assertEquals("On the grip", 1, taps[Pane.Active])
        assertTrue(kept.isEmpty())
        touch(275f to 400f, 300f to 400f, 340f to 400f, 380f to 400f)
        pass(600)
        assertEquals("A sideways drag beside it still moves it", 1, kept.size)
        assertTrue(kept.single()!! in .45f.. .65f)
        assertEquals(1, taps[Pane.Active])
    }

    @Test fun homeIsHiddenOnlyOnceTheDividerHasSettled() {
        show()
        touch(256f to 400f, 230f to 400f, 180f to 400f, 120f to 400f, 60f to 400f, 60f to 400f)
        assertTrue(kept.isEmpty())
        assertEquals("Its words keep their width", 240, sizes[Pane.Home])
        pass(800)
        assertEquals(listOf<Float?>(0f), kept)
    }

    // ---- pushing the detail out: its line is at 336, it reads down to 240 dp, and goes under 132 ----

    /** Drags the detail's divider to [x] and stays there until it's no throw. The slop is lost on the way. */
    private fun pushTo(x: Float) {
        send(MotionEvent.ACTION_DOWN, 336f to 400f)
        for (step in 1..5) send(MotionEvent.ACTION_MOVE, 336f + (x - 336f) * step / 5 to 400f)
        repeat(12) { send(MotionEvent.ACTION_MOVE, x to 400f) }
    }
    private fun letGo(x: Float) = send(MotionEvent.ACTION_UP, x to 400f)

    private fun showDetail() {
        show()
        go(detail)
        pass(500)
    }

    @Test fun theDetailIsPushedOutAsHomeComesInAndNothingSlidesTwice() {
        showDetail()
        val before = dispatched
        pushTo(560f)
        assertEquals("Its words keep their width", 240, sizes[Pane.Detail])
        assertTrue("Under the finger", left.getValue(Pane.Detail) in 545..565)
        assertTrue("Home shows", left.getValue(Pane.Home) in -254..-1)
        assertEquals("Nothing is closed until it's let go", detail, navigation.nav)
        letGo(560f)
        var frames = 0
        while (navigation.nav == detail && frames++ < 100) pass(16)
        assertEquals(rest, navigation.nav)
        repeat(20) {
            pass(16)
            assertEquals("At rest from then on", listOf(0, 256), listOf(left[Pane.Home], left[Pane.Active]))
        }
        assertEquals(before + 1, dispatched)
        assertEquals("No width of nothing is kept", emptyList<Float?>(), kept)
        assertEquals("One Home, from when it came into view", 2, composed.count { it == "Home" })
        assertEquals(1, composed.count { it == "Active" })
        assertEquals(1, disposed.count { it == "Detail" })
    }

    @Test fun reopenedItIsAsWideAsItWas() {
        fraction = .4f
        showDetail()
        val was = left.getValue(Pane.Detail)
        // Its line is further right than the default one.
        send(MotionEvent.ACTION_DOWN, was - 1f to 400f)
        for (x in listOf(450f, 500f, 560f, 620f)) send(MotionEvent.ACTION_MOVE, x to 400f)
        repeat(12) { send(MotionEvent.ACTION_MOVE, 620f to 400f) }
        letGo(620f)
        pass(1000)
        assertEquals(rest, navigation.nav)
        go(detail)
        pass(500)
        assertEquals(.4f, fraction!!, 0f)
        assertEquals(was, left[Pane.Detail])
    }

    @Test fun letGoBeforeTheThresholdTheDetailComesBack() {
        showDetail()
        pushTo(500f)
        assertTrue(left.getValue(Pane.Home) in -254..-1)
        letGo(500f)
        pass(1000)
        assertEquals(detail, navigation.nav)
        assertEquals(240f / 672f, kept.single()!!, .001f)
        assertEquals(listOf(0, 433), listOf(left[Pane.Active], left[Pane.Detail]))
        assertEquals("Home is gone again", 2, disposed.count { it == "Home" })
    }

    @Test fun withHomeHiddenTheActivePaneTakesTheRoom() {
        rail = 0f
        showDetail()
        pushTo(560f)
        assertEquals(240, sizes[Pane.Detail])
        assertFalse("Home" in composed)
        assertEquals(left.getValue(Pane.Detail) - 1, sizes.getValue(Pane.Active))
        assertTrue("Active fills up to the divider, actual=${sizes.getValue(Pane.Active)}", sizes.getValue(Pane.Active) in 540..565)
        letGo(560f)
        pass(1000)
        assertEquals(rest, navigation.nav)
        assertEquals(673, sizes[Pane.Active])
    }

    @Test fun pushingOutAnUnsavedEditAsksWithItBackInPlace() {
        showDetail()
        navigation.dirty = true
        pushTo(600f)
        letGo(600f)
        assertTrue("Asked at once", navigation.pending != null)
        pass(1000)
        assertEquals(detail, navigation.nav)
        assertEquals(433, left[Pane.Detail])
        navigation.confirm(false)
        pass(100)
        assertEquals("Staying moves nothing", 433, left[Pane.Detail])
        assertEquals(0, disposed.count { it == "Detail" })

        navigation.dispatch(navigation.nav.closeDetail())
        navigation.confirm(true)
        pass(500)
        assertEquals(rest, navigation.nav)
        assertTrue("Detail" in disposed)
    }

    @Test fun anotherDetailOpenedMeanwhileIsNotClosed() {
        showDetail()
        pushTo(600f)
        letGo(600f)
        val other = rest.showDetail(ChatDetail.Info)
        go(other)
        pass(1000)
        assertEquals(other, navigation.nav)
        assertEquals(listOf(0, 337), listOf(left[Pane.Active], left[Pane.Detail]))
        assertTrue(kept.isEmpty())
    }

    @Test fun aHingeArrivingUnderAHeldDividerClosesNothing() {
        showDetail()
        pushTo(600f)
        crease = Posture(336, 0, 336, 800, horizontal = false, halfOpen = true, separating = true, occluding = false)
        pass(100)
        letGo(600f)
        pass(1000)
        assertEquals(detail, navigation.nav)
        assertTrue(kept.isEmpty())
        // Nor can it be pushed out from there.
        pushTo(600f)
        letGo(600f)
        pass(1000)
        assertEquals(detail, navigation.nav)
        assertFalse("Close detail" in dividerActions().map { it.label })
    }

    private fun dividerActions(): List<CustomAccessibilityAction> {
        fun root(view: View): RootForTest? = view as? RootForTest
            ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { root(group.getChildAt(it)) } }
        fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)
        return all(requireNotNull(root(activity.window.decorView)).semanticsOwner.unmergedRootSemanticsNode)
            .flatMap { it.config.getOrNull(SemanticsActions.CustomActions).orEmpty() }
    }

    @Test fun talkBackClosesTheDetailFromItsDivider() {
        show()
        assertFalse("Close detail" in dividerActions().map { it.label })
        assertTrue("Hide Home" in dividerActions().map { it.label })
        go(detail)
        pass(500)
        val close = dividerActions().single { it.label == "Close detail" }
        assertTrue(close.action())
        pass(500)
        assertEquals(rest, navigation.nav)
    }
}
