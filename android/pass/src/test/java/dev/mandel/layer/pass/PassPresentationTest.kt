package dev.mandel.layer.pass

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test

class PassPresentationTest {
    @Test fun rootFirstNestedFoldersStableDuplicatesAndCaseInsensitiveNames() {
        val rows = listOf(Entry("z", "Work/beta"), Entry("b", "Work/Alpha"), Entry("a", "Work/alpha"),
            Entry("1", "root"), Entry("2", "a/b/site"), Entry("3", "a/name"))
        val sections = folders(rows)
        assertEquals(listOf("", "a", "a/b", "Work"), sections.map { it.name })
        assertEquals(listOf("a", "b", "z"), sections.last().entries.map { it.id })
        assertEquals(sections, folders(rows.reversed()))
        assertTrue(folders(emptyList()).isEmpty())
    }

    @Test fun highlightsRepeatedMixedCaseAndLiteralPunctuationInOriginalOffsets() {
        assertEquals(listOf(0..3, 5..8, 9..10), matchRanges("MAIL/mail.*", "mail  .*"))
        assertEquals(listOf(2..5), matchRanges("İ/mail", "Mail"))
        assertTrue(matchRanges("Bank", "  ").isEmpty())
        assertTrue(matchRanges("Bank", "absent").isEmpty())
    }

    @Test fun largeSearchIsOneFlatSectionWithNoResultCap() {
        val entries = (1..30000).map { Entry("$it", "folder$it/name", "app.example") }
        val result = searchResults(entries, "name app")
        assertEquals("", result.groups.single().name)
        assertEquals(entries, result.groups.single().entries)
        assertEquals("30000", searchResults(entries, "30000").groups.single().entries.single().id)
    }

    @Test fun flatSearchUsesOnlyPublicFieldsAndRequiresEveryToken() {
        val e = Entry("1", "Work/Mail", "example.com", body = "hidden")
        assertEquals(listOf(e), Search.filter(listOf(e), "EXAMPLE work"))
        assertTrue(Search.filter(listOf(e), "work hidden").isEmpty())
    }

    @Test fun lateRevealAndSaveCannotPublishEvenAfterAnotherUnlock() {
        val memory = PassMemory()
        val ticket = memory.generation
        val body = Body("sample")
        assertTrue(memory.publish(ticket, true, "one", body))
        memory.saving = true
        memory.clear()
        assertFalse(memory.saving)
        assertFalse(memory.publish(ticket, false, "one", body))
        assertFalse(memory.publish(ticket, true, "new", body))
        assertFalse(memory.publish(memory.generation, false, "expired", body))
        assertTrue(memory.revealed.isEmpty())
        assertTrue(memory.publish(memory.generation, true, "fresh", body))
        assertEquals(setOf("fresh"), memory.revealed.keys)
    }

    @Test fun duplicateRevealsAndCallbacksFromPreviousUnlockAreRejected() {
        val memory = PassMemory()
        val old = memory.generation
        assertTrue(memory.beginReveal(old, "one"))
        assertFalse(memory.beginReveal(old, "one"))
        memory.clear()
        assertTrue(memory.beginReveal(memory.generation, "one"))
        assertFalse(memory.finishReveal(old, "one"))
        assertTrue(memory.finishReveal(memory.generation, "one"))
        assertTrue(memory.beginReveal(memory.generation, "two"))
        memory.forget("two")
        assertFalse(memory.finishReveal(memory.generation, "two"))
    }

    @Test fun draftAndGeneratorBelongToOneMemoryOwnerAndDisappearOnLock() {
        val memory = PassMemory()
        val draft = EntryDraft(null, null)
        memory.draft = draft
        draft.generator = PasswordChoice()
        draft.contents = TextFieldValue("sample", TextRange(2))
        assertEquals(2, memory.draft!!.contents.selection.start)
        assertEquals(24, memory.draft!!.generator!!.password.length)
        assertNull(PassMemory().draft)
        memory.clear()
        assertNull(memory.draft)
    }

    @Test fun replacementKeepsAllFollowingLinesAndDoesNotCreateBlankLines() {
        val draft = EntryDraft(Entry("a", "path"), Body("old\nlogin: test\n\nextra\n"))
        assertFalse(draft.valid)
        draft.usePassword("new")
        assertEquals("new\nlogin: test\n\nextra\n", draft.contents.text)
        assertTrue(draft.valid)
        draft.path = TextFieldValue(" /// ")
        assertFalse(draft.valid)
        draft.contents = TextFieldValue("old")
        draft.usePassword("new")
        assertEquals("new", draft.contents.text)
        val choice = PasswordChoice()
        choice.generate(Generator.Options(24, false, false, false, false))
        assertEquals("", choice.password)
    }

    @Test fun firstFrameSnapshotContainsInsertedOrRenamedEntryExactlyOnce() {
        val initial = Vault.Snapshot(listOf(Entry("b", "B")), Access("", emptyList(), emptyList(), "me"))
        val inserted = initial.withEntry(Entry("a", "a"))
        assertEquals(listOf("a", "b"), inserted.entries.map { it.id })
        val renamed = inserted.withEntry(Entry("a", "Z"))
        assertEquals(listOf("B", "Z"), renamed.entries.map { it.path })
        assertSame(initial.access, renamed.access)
    }
}
