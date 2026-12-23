package dev.mandel.layer.pass

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class PassLifecycleTest {
    @Test fun timerOutlivesActivityAndClearsOnlyItsOwnClip() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val clipboard = activity.applicationContext.getSystemService(ClipboardManager::class.java)
        SensitiveClipboard.copy(activity, "sample")
        assertTrue(clipboard.primaryClipDescription!!.extras!!.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE))
        controller.recreate()
        assertNotSame(activity, controller.get())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(44))
        assertTrue(clipboard.hasPrimaryClip())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        assertFalse(clipboard.hasPrimaryClip())
        SensitiveClipboard.copy(controller.get(), "same")
        clipboard.setPrimaryClip(ClipData.newPlainText("Another app", "same"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(45))
        assertTrue(clipboard.hasPrimaryClip())
        controller.pause().stop().destroy()
    }

    @Test fun repeatedCopyGetsItsOwnFullWindow() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val clipboard = activity.applicationContext.getSystemService(ClipboardManager::class.java)
        SensitiveClipboard.copy(activity, "sample")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        SensitiveClipboard.copy(activity, "sample")
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        assertTrue(clipboard.hasPrimaryClip())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertFalse(clipboard.hasPrimaryClip())
        controller.pause().stop().destroy()
    }

    @Test fun draftRetainedOnRecreationAndReleasedWithViewModel() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        fun memory() = ViewModelProvider(controller.get())[MainActivity.State::class.java].memory
        val original = memory()
        val draft = EntryDraft(null, null).apply { generator = PasswordChoice() }
        original.draft = draft
        val preview = draft.generator!!.password
        controller.recreate()
        assertSame(draft, memory().draft)
        assertEquals(preview, memory().draft!!.generator!!.password)
        controller.pause().stop().destroy()
        assertNull(original.draft)
    }
}
