package dev.mandel.layer.helm

import org.junit.Assert.*
import org.junit.Test

class ChartsTest {
    private fun say(vararg files: Attached) = Entry(parent = null, kind = Entry.Kind.SAY, files = files.toList())
    private fun spec(ref: String, field: String = "url") = """{"data":{"$field":"$ref"},"mark":"point"}"""
    private fun fence(json: String, language: String = "vl") = "```$language\n$json\n```"
    private val scratch = ChartDataSource(scratch = { """{"rows":[1,2]}""" })

    @Test fun summariesAndAliases() {
        for (lang in listOf("vl", "Vega-Lite", "VEGALITE")) {
            assertEquals("Chart: Orders", plain(fence("""{"title":{"text":"Orders"}}""", lang)))
        }
        assertEquals("Chart: Forecast", extractVegaSummary("""{"description":"Forecast"}"""))
        assertEquals("Chart", extractVegaSummary("{"))
        assertEquals("{}", plain(fence("{}", "json")))
        assertFalse(isVegaLiteLanguage(null))
    }

    @Test fun frozenDataWinsAndStaysPrivate() {
        val frozen = Attached("a", "chart.json", "application/json", 3, purpose = FilePurpose.CHART_DATA, ref = "scratch:k")
        val entry = say(frozen)
        val source = ChartDataSource(listOf(entry), { "[999]" }, { "[1]".toByteArray() })
        for (key in listOf("url", "name")) {
            val chart = resolveVegaSpec(spec("scratch:k", key), source).getOrThrow()
            assertEquals("[1]", chart.datasets["ds_0"])
            assertEquals("ds_0", chart.spec.getJSONObject("data").getString("name"))
            assertFalse(chart.spec.getJSONObject("data").has("url"))
        }
        assertTrue(resolveVegaSpec(spec("file:a"), source).isFailure)
        assertTrue(Chat("c", "").with(entry).uses.contains(frozen.key))
        assertTrue(entry.ownerFiles.isEmpty())
        assertTrue(deliveryRows(listOf(entry)).isEmpty())
        assertNull(listOf(entry).visibleFile(0, frozen.id))
        val later = source.copy(branch = listOf(entry, say()))
        assertEquals("[999]", resolveVegaSpec(spec("scratch:k"), later).getOrThrow().datasets["ds_0"])
    }

    @Test fun snapshotSurvivesSerializationAndLaterWrites() {
        val dir = java.nio.file.Files.createTempDirectory("chart-data").toFile()
        try {
            val raw = spec("scratch:orders")
            val entry = say().copy(text = fence(raw) + "\n" + fence(raw))
            val later = say().copy(parent = entry.id)
            val chat = Chat("c", "Orders").with(entry).with(later)
            var live = "[2]"
            val files = freezeChartData(chat, entry, { branch, key ->
                assertEquals(listOf(entry.id), branch.path.map { it.id })
                assertEquals("orders", key)
                live
            }) { ref, bytes ->
                Attached.deliverTo({ dir.resolve(it) }, "chart.json", null, "", FilePurpose.CHART_DATA,
                    ref, CHART_DATA_LIMIT.toLong()) { it.write(bytes) }
            }
            assertEquals("scratch:orders", files.single().ref)
            val saved = chat.update(entry.id) { it.copy(files = files) }
            live = "[500]"
            val reopened = Chats.decode(Chats.encode(saved))
            val source = ChartDataSource(reopened.pathTo(entry.id), { live }, { dir.resolve(it.id).readBytes() })
            assertEquals("[2]", resolveVegaSpec(raw, source).getOrThrow().datasets.values.single())
            assertTrue(files.single().key in reopened.uses)
            dir.resolve(files.single().id).delete()
            assertTrue(resolveVegaSpec(raw, source).isFailure)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun filesAndFormats() {
        for (ext in listOf("csv", "tsv", "json")) {
            val file = Attached("id", "orders.$ext", "text/plain", 4)
            val source = ChartDataSource(listOf(say(file), say()), read = { "[]".toByteArray() })
            for (ref in listOf("file:id", "file:orders.$ext", "helm:file/id")) {
                val data = resolveVegaSpec(spec(ref), source).getOrThrow().spec.getJSONObject("data")
                assertEquals(ext, data.getJSONObject("format").getString("type"))
            }
            assertTrue(resolveVegaSpec(spec("file:orders.$ext"), source.copy(branch = listOf(say()))).isFailure)
        }
    }

    @Test fun nestedAndInline() {
        val raw = """{"hconcat":[{"facet":{"field":"x"},"spec":{"layer":[${spec("scratch:k")}]}}],
            "transform":[{"lookup":"id","from":{"data":{"name":"scratch:q"}}}],
            "data":{"values":[{"data":{"url":"https://literal"}}]}}"""
        val chart = resolveVegaSpec(raw, scratch).getOrThrow()
        assertEquals(2, chart.datasets.size)
        assertTrue(chart.dataPreview().contains("literal"))
        assertTrue(chart.dataPreview().contains("rows"))
        assertTrue(chart.spec.getJSONObject("data").has("values"))
        assertTrue(chart.spec.toString().contains("\"property\":\"rows\""))
        assertEquals(listOf("scratch:k", "scratch:q"), chartScratchRefs(fence(raw) + "\n" + fence(raw)))
        assertTrue(chartScratchRefs(fence(raw).dropLast(3)).isEmpty())
        assertTrue(chartScratchRefs(fence(raw, "json")).isEmpty())
        assertEquals(6, chartScratchRefs((1..9).joinToString("\n") { fence(spec("scratch:$it")) }).size)
        assertEquals(8, chartScratchRefs(fence((1..9).joinToString(",", "{\"concat\":[", "]}") { spec("scratch:$it") })).size)
    }

    @Test fun limitsAndOfflineOnly() {
        for (url in listOf("http://a", "https://b", "sandbox:/x", "linux:test", "javascript:alert(1)", "content://f", "//x"))
            for (field in listOf("url", "name")) assertTrue(resolveVegaSpec(spec(url, field), scratch).isFailure)
        assertTrue(resolveVegaSpec(" ".repeat(65536) + "{}", scratch).isFailure)
        for (rows in listOf(" ".repeat(CHART_DATA_LIMIT) + "[]", "[${"1,".repeat(10000)}1]"))
            assertTrue(resolveVegaSpec(spec("scratch:r"), ChartDataSource(scratch = { rows })).isFailure)
        val wrapped = """{"data":{"url":"scratch:k","format":{"property":"nested.data"}}}"""
        assertTrue(resolveVegaSpec(wrapped, ChartDataSource(scratch = { """{"nested":{"data":[]}}""" })).isSuccess)
    }

    @Test fun stableCacheAndInvalidation() {
        val hash = resolveVegaSpec(spec("scratch:k"), scratch).getOrThrow().contentHash
        assertEquals(hash, resolveVegaSpec("""{ "mark":"point", "data":{"name":"scratch:k"}}""", scratch).getOrThrow().contentHash)
        assertNotEquals(hash, resolveVegaSpec(spec("scratch:k"), scratch.copy(scratch = { """{"rows":[2,1]}""" })).getOrThrow().contentHash)
        val key = chartCacheKey(hash, "light", 320, 1f)
        assertEquals(key, chartCacheKey(hash, "light", 320, 1f))
        assertNotEquals(key, chartCacheKey(hash, "dark", 320, 1f))
        assertNotEquals(key, chartCacheKey(hash, "light", 336, 1f))
        assertNotEquals(key, chartCacheKey(hash, "light", 320, 1.2f))
        assertNotEquals(key, chartCacheKey(hash, "light", 320, 1f, 2))
    }
}
