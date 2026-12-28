package dev.mandel.layer.helm

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BoardDraftsTest {
    @Test fun editsDuringSendSurviveEvenIfTheTextIsIdenticalAgain() = runBlocking {
        val editor = BoardDraft(TextFieldValue("  wait  "))
        val finish = CompletableDeferred<Unit>()
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            editor.submit {
                assertEquals("wait", it)
                finish.await()
            }
        }
        assertTrue(editor.sending)
        editor.submit { fail("Double submit") }
        editor.edit(TextFieldValue("other"))
        val replacement = TextFieldValue("  wait  ", TextRange(3))
        editor.edit(replacement)
        finish.complete(Unit)
        pending.join()
        assertFalse(editor.sending)
        assertEquals(replacement, editor.value)
    }

    @Test fun boardAndTwoWorkersCanSendIndependently() = runBlocking {
        val board = BoardDraft(TextFieldValue("board"))
        val reader = BoardDraft(TextFieldValue("read"))
        val writer = BoardDraft(TextFieldValue("write"))
        val sent = mutableListOf<String>()
        reader.submit { direct ->
            board.submit { sent.add(it) }
            assertEquals("", board.value.text)
            assertEquals("read", reader.value.text)
            sent.add(direct)
        }
        assertEquals(listOf("board", "read"), sent)
        assertEquals("", reader.value.text)
        assertEquals("write", writer.value.text)
    }

    @Test fun failedOrCancelledSendRetainsDraftAndAllowsRetry() = runBlocking {
        val editor = BoardDraft(TextFieldValue("retry"))
        assertTrue(runCatching { editor.submit { error("offline") } }.isFailure)
        assertFalse(editor.sending)
        assertEquals("retry", editor.value.text)
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            editor.submit { kotlinx.coroutines.awaitCancellation() }
        }
        pending.cancel()
        pending.join()
        assertFalse(editor.sending)
        editor.submit { assertEquals("retry", it) }
        assertEquals("", editor.value.text)
        editor.edit(TextFieldValue("  "))
        editor.submit { fail("Blank submission") }
    }
}
