package dev.mandel.layer.helm

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.LinkAnnotation
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class FileActionsTest {
    private val attachment = Attached("abc-123", "original.txt", "text/plain", 5, pictures = 1)
    private val result = attachment.copy(id = "out", purpose = FilePurpose.DELIVERABLE, title = "Report", ref = "scratch:rows")
    private val data = result.copy(id = "rows", purpose = FilePurpose.CHART_DATA)

    @Test fun typesAndNames() {
        assertEquals("text/html", inferMime("index.HTM"))
        assertEquals("application/pdf", inferMime("a.pdf", "application/octet-stream"))
        assertEquals("application/json", inferMime("rows.txt", "application/json"))
        assertTrue(inferMime("Water-Wow.xlsx").endsWith("spreadsheetml.sheet"))
        assertTrue(inferMime("plan.docx").endsWith("wordprocessingml.document"))
        assertEquals("application/octet-stream", inferMime("mystery"))
        assertEquals("file", safeFileName(".."))
        assertEquals("a_b.txt", safeFileName("../folder\\a\nb.txt"))
        assertEquals("my book.pdf", safeFileName("/tmp/my book.pdf"))
        assertTrue(safeFileName("界".repeat(500) + ".pdf").toByteArray().size <= 255)
        assertEquals("HTML", fileBadge(result.copy(name = "index.HTML")))
    }

    @Test fun fileLinksAreOpaqueAndExact() {
        assertEquals("aB_9-1", parseHelmFileLink("helm:file/aB_9-1"))
        for (bad in listOf("", "../a", "a/b", "a?x", "a#b", "a%2Fb", "a b", "a\n", "/a")) {
            assertNull(parseHelmFileLink("helm:file/$bad"))
        }
        val rejected = listOf("javascript:alert(1)", "content://a", "intent://a", "file:///tmp/a", "sandbox:/a", "helm://file/a", "HELM:file/a")
        rejected.forEach { assertNull(parseHelmFileLink(it)) }
        var opened = ""
        val text = inline("[Report](helm:file/out) [site](https://example.org) " + rejected.joinToString(" ") { "[bad]($it)" },
            Color.Gray, Color.Blue, onFileLink = { opened = it })
        val links = text.getLinkAnnotations(0, text.length)
        assertEquals(2, links.size)
        val file = links.first().item as LinkAnnotation.Clickable
        file.linkInteractionListener!!.onClick(file)
        assertEquals("out", opened)
        assertEquals("https://example.org", (links.last().item as LinkAnnotation.Url).url)
    }

    @Test fun warnsAboutResourcesButAllowsNavigationAndEmbeddedImages() {
        assertEquals(3, scanHtmlWarnings("""<SCRIPT defer src = "https://a"></SCRIPT><link href='http://b'><img SRC=https://c>""").size)
        assertTrue(scanHtmlWarnings("""<a href="https://a">go</a><img src="data:image/png;base64,..."><script data-src="https://a"></script>""").isEmpty())
    }

    @Test fun oldAndNewFilesRoundTrip() {
        val old = attachment.encode()
        assertFalse(old.has("purpose") || old.has("title") || old.has("ref"))
        val all = listOf(attachment, result, data)
        assertEquals(all, Attached.decode(JSONArray(all.map { it.encode() })))
        assertEquals("Report", result.displayTitle)
        assertEquals("original.txt", attachment.displayTitle)
    }

    @Test fun onlyOwnersProvideInputsAndOnlyPastVisibleFilesCanOpen() {
        val owner = Entry(parent = null, kind = Entry.Kind.OWNER, files = listOf(attachment, data))
        val step = Entry(parent = owner.id, kind = Entry.Kind.TOOL, files = listOf(attachment, result, data))
        val say = Entry(parent = step.id, kind = Entry.Kind.SAY)
        val path = listOf(owner, step, say)
        assertEquals(listOf(attachment), owner.ownerFiles)
        assertTrue(step.ownerFiles.isEmpty())
        assertNull(path.visibleFile(0, result.id))
        assertNull(path.visibleFile(2, data.id))
        assertEquals(result, path.visibleFile(2, result.id))
        assertEquals(mapOf(step.id to listOf(result)), deliveryRows(path.dropLast(1)))
        assertEquals(mapOf(say.id to listOf(result)), deliveryRows(listOf(owner, step, step.copy(id = "more"), say)))
    }

    @Test fun streamingFenceIsIncompleteUntilClosed() {
        val open = "```vega-lite\n{}"
        assertFalse((parseMarkdown(open).single() as Block.Code).closed)
        assertTrue((parseMarkdown("$open\n```").single() as Block.Code).closed)
    }

    @Test fun deliveryIsAtomicAndCountsBytesWithoutMakingPictures() {
        val dir = Files.createTempDirectory("delivery").toFile()
        try {
            fun deliver(limit: Long) = Attached.deliverTo({ dir.resolve("att-$it") }, "x.png", null, "",
                FilePurpose.DELIVERABLE, "", limit) { it.write(1); it.write(byteArrayOf(2, 3)) }
            assertThrows(IllegalArgumentException::class.java) { deliver(2) }
            assertTrue(dir.list()!!.isEmpty())
            val file = deliver(3)
            assertEquals(0, file.pictures)
            assertEquals(3L, file.size)
            assertEquals(file.key, dir.list()!!.single())
            assertArrayEquals(byteArrayOf(1, 2, 3), dir.resolve(file.key).readBytes())
        } finally { dir.deleteRecursively() }
    }

    @Test fun deliveryInfersMimeAndExtensionFromSourcePathAndMagicBytes() {
        val dir = Files.createTempDirectory("delivery-infer").toFile()
        try {
            val pngHeader = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 0, 0)
            // Extensionless name with source path -> infers image/png and appends .png
            val fromSource = Attached.deliverTo(
                { dir.resolve("att-$it") }, "Daily spend", "", "Daily spend chart",
                FilePurpose.DELIVERABLE, "", 1024, sourceName = "01_daily_spend.png",
            ) { it.write(pngHeader) }
            assertEquals("image/png", fromSource.mime)
            assertEquals("Daily spend.png", fromSource.name)
            assertEquals("Daily spend chart", fromSource.displayTitle)
            assertEquals("PNG", fileBadge(fromSource))

            // Extensionless name with NO source path -> sniffs PNG magic bytes and preserves clean title
            val fromMagic = Attached.deliverTo(
                { dir.resolve("att-$it") }, "Daily spend", "", "",
                FilePurpose.DELIVERABLE, "", 1024,
            ) { it.write(pngHeader) }
            assertEquals("image/png", fromMagic.mime)
            assertEquals("Daily spend.png", fromMagic.name)
            assertEquals("Daily spend", fromMagic.displayTitle)

            // Legacy stored octet-stream attachment heals on read via magic bytes / CSV content
            val legacyPng = dir.resolve("att-legacy-png").apply { writeBytes(pngHeader) }
            val legacyMeta = Attached("legacy-png", "Amazon month dashboard", "application/octet-stream", pngHeader.size.toLong(), purpose = FilePurpose.DELIVERABLE)
            assertEquals("image/png", resolvedMime(legacyMeta, legacyPng))
            assertEquals("PNG", fileBadge(legacyMeta, resolvedMime(legacyMeta, legacyPng)))
            assertEquals("Amazon month dashboard.png", ensureExtension(legacyMeta.name, "image/png"))

            val legacyCsv = dir.resolve("att-legacy-csv").apply { writeText("date,amount\n2026-12-01,12.50\n") }
            val legacyCsvMeta = Attached("legacy-csv", "Orders", "application/octet-stream", legacyCsv.length(), purpose = FilePurpose.DELIVERABLE)
            assertEquals("text/csv", resolvedMime(legacyCsvMeta, legacyCsv))
            assertEquals("CSV", fileBadge(legacyCsvMeta, resolvedMime(legacyCsvMeta, legacyCsv)))
            assertEquals("Orders.csv", ensureExtension(legacyCsvMeta.name, "text/csv"))
        } finally { dir.deleteRecursively() }
    }
}
