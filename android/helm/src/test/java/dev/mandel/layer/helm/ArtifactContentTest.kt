package dev.mandel.layer.helm

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ArtifactContentTest {
    @Test fun textStopsBeforeSplitCodePointAndRejectsBinary() {
        val partial = "a🌍".toByteArray().copyOf(4)
        assertEquals("a", artifactText(partial, true))
        assertNull(artifactText(partial, false))
        assertNull(artifactText(byteArrayOf(97, 0, 98), false))
        assertNull(artifactText(byteArrayOf(-1, -2), true))
        assertEquals("🌍", artifactText("🌍".toByteArray(), false))
    }

    @Test fun boundedReadsAndFormats() {
        val disk = File.createTempFile("artifact", ".tmp")
        try {
            fun read(name: String) = readArtifact(disk, Attached("id", name, "text/plain", 0))
            disk.writeText("a".repeat(TEXT_LIMIT - 1) + "🌍")
            assertEquals(TEXT_LIMIT - 1, read("file.txt").text!!.length)
            disk.writeText("# Heading")
            assertEquals(FileFormat.Markdown, read("notes.md").format)
            assertEquals(FileFormat.Code, read("main.kt").format)
            assertEquals(FileFormat.Html, read("index.html").format)
            disk.writeBytes(byteArrayOf(1, 0, 1))
            assertEquals(FileFormat.Binary, read("file.txt").format)
        } finally {
            disk.delete()
        }
    }

    @Test fun tablesPreserveQuotedFieldsAndEmptyColumns() {
        assertEquals(listOf(listOf("a", "b", "c"), listOf("x,y", "1\n\"2\"", "")),
            parseDelimited("a,b,c\r\n\"x,y\",\"1\n\"\"2\"\"\",\r\n", ','))
        assertEquals(listOf(listOf("a", "", "c")), parseDelimited("a\t\tc", '\t'))
    }

    @Test fun longLinesRetainSupplementaryCharacters() {
        val text = "a".repeat(1023) + "🌍" + "b".repeat(2048)
        val lines = artifactLines(text)
        assertTrue(lines.all { it.length <= 1024 && !it.last().isHighSurrogate() })
        assertEquals(text, lines.joinToString(""))
    }

    @Test fun onlyBranchFilesCountAndChartDataCannotOpen() {
        val a = Attached("a", "in.txt", "text/plain", 8)
        val result = a.copy(id = "b", purpose = FilePurpose.DELIVERABLE)
        val data = a.copy(id = "c", purpose = FilePurpose.CHART_DATA)
        val first = Entry(parent = null, kind = Entry.Kind.OWNER, files = listOf(a))
        val step = Entry(parent = first.id, kind = Entry.Kind.TOOL, files = listOf(result, data, a))
        val other = step.copy(id = "other", files = listOf(a.copy(id = "other-file")))
        val chat = Chat("chat", "title", listOf(first, step, other), step.id)
        assertEquals(listOf(a, result), chat.branchFiles())
        val opened = mutableListOf<ArtifactTarget>()
        for (file in listOf(data, result)) openChatFile(chat.id, file, { fail() }, { opened.add(it) })
        assertEquals(listOf(ArtifactTarget.File(chat.id, ArtifactFileSource.Stored(result.id))), opened)
    }
}
