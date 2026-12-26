package dev.mandel.layer.helm

import dev.mandel.layer.helm.server.Box
import dev.mandel.layer.helm.server.Light
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenHandoffTest {
    @Test
    fun lightDetectsPureBlackSecureFrame() {
        val black = Light.of(Box(0, 0, 1080, 2340)) { _, _ -> 0x000000 }
        assertTrue(black.isBlack)

        val faint = Light.of(Box(0, 0, 1080, 2340)) { x, y -> if (x > 500 && y > 1000) 0x101010 else 0x000000 }
        assertFalse(faint.isBlack)
    }

    @Test
    fun handoffHintTriggersOnSecureContextWithRepeatedErrors() {
        var errors = 0
        // First failure on a secure screen: count=1, don't nag yet.
        errors = HandoffHint.nextErrors(errors, failed = true, acted = true, unchanged = true)
        assertEquals(1, errors)
        assertFalse(HandoffHint.shouldSuggest(secure = true, errors = errors))

        // Read-only inspection leaves error count intact.
        errors = HandoffHint.nextErrors(errors, failed = false, acted = false, unchanged = true)
        assertEquals(1, errors)

        // Second silent no-op tap on secure screen: triggers inline suggestion.
        errors = HandoffHint.nextErrors(errors, failed = false, acted = true, unchanged = true)
        assertEquals(2, errors)
        assertTrue(HandoffHint.shouldSuggest(secure = true, errors = errors))
        // Non-secure screens don't trigger the secure+errors hint.
        assertFalse(HandoffHint.shouldSuggest(secure = false, errors = errors))

        // Screen finally changes -> resets error streak.
        errors = HandoffHint.nextErrors(errors, failed = false, acted = true, unchanged = false)
        assertEquals(0, errors)
        assertFalse(HandoffHint.shouldSuggest(secure = true, errors = errors))
    }

    @Test
    fun parseWireframeExtractsControlsAndFiltersNoise() {
        val json = """
            [
              {"ref":1,"in":0,"at":[0,0,1080,2340],"name":"Choose your location dialog","can":false},
              {"ref":2,"in":1,"at":[20,1180,100,1260],"name":"Close","can":true},
              {"ref":3,"in":1,"at":[45,1280,1035,1360],"text":"Choose your location"},
              {"ref":4,"in":1,"at":[45,2055,1035,2144],"name":"Enter a US zip code","can":true},
              {"ref":5,"in":4,"at":[60,2065,500,2130],"text":"Enter a US zip code"},
              {"ref":6,"in":1,"at":[45,2500,1035,2600],"name":"Offscreen button","can":true,"place":1},
              {"ref":7,"in":1,"at":[45,1500,600,1580],"hint":"ZIP code","edit":true,"focused":true}
            ]
        """.trimIndent()

        val nodes = parseWireframe(json, 1080, 2340)
        // Full-screen wrapper (ref 1), duplicate text inside control (ref 5), and offscreen (ref 6) are filtered out.
        assertEquals(listOf(2, 4, 7, 3), nodes.map { it.ref })
        assertTrue(nodes.first { it.ref == 4 }.control)
        assertTrue(nodes.first { it.ref == 7 }.edit)
        assertTrue(nodes.first { it.ref == 7 }.focused)
        assertFalse(nodes.first { it.ref == 3 }.control)
        assertEquals("Choose your location", nodes.first { it.ref == 3 }.label)
    }

    @Test
    fun parseWireframeHandlesMalformedInputAndLimit() {
        assertEquals(emptyList<WireNode>(), parseWireframe("not json", 1080, 2340))
        val many = (1..200).joinToString(",", "[", "]") { i ->
            """{"ref":$i,"in":0,"at":[10,${i * 10},200,${i * 10 + 20}],"name":"Item $i","can":true}"""
        }
        assertEquals(50, parseWireframe(many, 1080, 2340, maxNodes = 50).size)
    }
}
