package dev.mandel.layer.helm

import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentAvatarTest {
    @Test fun agentsLookApartAndAlwaysTheSame() {
        val names = listOf("ember", "rust", "rose")
        assertEquals(3, names.map(::agentHue).toSet().size)
        assertEquals(listOf("Em", "Ru", "Ro"), names.map(::monogram))
        assertEquals(agentHue("ember"), agentHue("Ember"))
        assertEquals("?", monogram("--"))
    }

    @Test fun monogramsReadOnEveryTint() {
        for (dark in listOf(true, false)) for (i in 0 until 200) {
            val tint = agentTint("agent$i", dark)
            val (hi, lo) = listOf(tint.fill.luminance() + .05f, tint.ink.luminance() + .05f).sortedDescending()
            assertTrue("agent$i, dark $dark", hi / lo >= 4.5f)
        }
    }
}
