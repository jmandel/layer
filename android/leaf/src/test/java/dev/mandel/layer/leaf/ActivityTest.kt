package dev.mandel.layer.leaf

import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ActivityTest {
    @get:Rule val ui = createEmptyComposeRule()

    @Test fun reviewOnlyContentStreamsAndConsumePairedKeys() {
        val uri = Uri.parse("content://books/one")
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "application/epub+zip"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(uri,uri,Uri.parse("file:///bad")))
        }
        val host = Robolectric.buildActivity(MainActivity::class.java,intent).setup()
        val activity = host.get()
        assertEquals(listOf(uri),activity.incoming)
        host.windowFocusChanged(true)
        var turns = 0
        activity.volume = { turns += it }
        val key = KeyEvent.KEYCODE_VOLUME_DOWN
        assertTrue(activity.onKeyDown(key,KeyEvent(KeyEvent.ACTION_DOWN,key)))
        assertTrue(activity.onKeyDown(key,KeyEvent(0,0,KeyEvent.ACTION_DOWN,key,1)))
        activity.volume = null
        assertTrue(activity.onKeyUp(key,KeyEvent(KeyEvent.ACTION_UP,key)))
        assertEquals(1,turns)
        val controller = activity.controller
        host.pause().stop().destroy()
        ui.waitForIdle()
        runBlocking { controller.io.coroutineContext.job.cancelAndJoin() }
        controller.db.close()
    }
}
