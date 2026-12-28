package dev.mandel.layer.helm

import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.*
import org.junit.Test

class SideChatSelectionTest {
    private var system = AnnotatedString("previous clipboard")
    private var writes = 0
    private val clipboard = SelectionClipboard(object : ClipboardManager {
        override fun getText() = system
        override fun setText(annotatedString: AnnotatedString) {
            system = annotatedString
            writes++
        }
    })

    @Test fun renderedSelectionIsCapturedWithoutAnySystemWrite() {
        val selected = "repeat 🙂\n  val a = 1\n\nrepeat"
        val result = clipboard.capture { clipboard.setText(AnnotatedString(selected)) }
        assertEquals(selected, result)
        assertEquals("> repeat 🙂\n>   val a = 1\n> \n> repeat\n\n", SideAnchor("entry", "turn", result!!).quote)
        assertEquals(0, writes)
        assertEquals("previous clipboard", system.text)
    }

    @Test fun emptyOrFailedCaptureNeverLeaksIntoTheNextCopy() {
        assertNull(clipboard.capture {})
        assertTrue(runCatching {
            clipboard.capture { clipboard.setText(AnnotatedString("private")); error("cancelled") }
        }.isFailure)
        assertEquals(0, writes)
        clipboard.setText(AnnotatedString("ordinary copy"))
        assertEquals("ordinary copy", system.text)
        assertEquals(1, writes)
    }
}
