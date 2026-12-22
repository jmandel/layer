package dev.mandel.layer.inference.ui

import dev.mandel.layer.inference.ModelCatalog
import dev.mandel.layer.inference.TensorSoc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class LocalModelRowTextTest {
    private val g6 = ModelCatalog.asrModelsFor(TensorSoc.TENSOR_G6)
    private val other = ModelCatalog.asrModelsFor(TensorSoc.OTHER)

    private val v3 = ModelCatalog.PARAKEET_V3_TPU_ID
    private val fast = ModelCatalog.PARAKEET_CTC_110M_ID
    private val sense = ModelCatalog.SENSE_VOICE_SMALL_ID
    private val v2 = ModelCatalog.PARAKEET_TDT_V2_ID

    @Test
    fun transcriptionRowsAreShortAndDistinct() {
        assertEquals(
            listOf(
                "Parakeet v3" to "Tensor G6 TPU · 25\u00A0languages",
                "Parakeet 110M" to "Fast · English",
                "SenseVoice Small" to "Fast · 5\u00A0languages",
                "Parakeet TDT 0.6B v2" to "Highest accuracy · English",
            ),
            g6.map { modelRowTitle(it) to modelDescription(it) },
        )
        val g5V3 = ModelCatalog.parakeetV3SpecFor(TensorSoc.TENSOR_G5)
        assertEquals("Tensor G5 TPU · 25\u00A0languages", modelDescription(g5V3))
        assertEquals("LiteRT CPU · 25\u00A0languages", modelDescription(other.first { it.id == v3 }))
    }

    @Test
    fun descriptionsNeverRepeatTheSizeShownOnTheStatusLine() {
        (ModelCatalog.LOCAL_MODELS + g6 + other).forEach { spec ->
            assertFalse(spec.id, Regex("""\d (MB|GB)""").containsMatchIn(modelDescription(spec)))
        }
    }

    @Test
    fun generationTitlesAreUnchanged() {
        ModelCatalog.LOCAL_MODELS.forEach { assertEquals(it.label, modelRowTitle(it)) }
    }

    @Test
    fun noRowIsActiveUntilSomethingIsInstalled() {
        // The store resolves a fallback id even with nothing installed; the UI must not show it as active.
        assertNull(activeAsrModelId(selectedId = v3, preferredId = null, readyIds = emptySet(), catalog = g6))
    }

    @Test
    fun selectedModelStaysActiveWhenAnotherIsInstalled() {
        assertEquals(sense, activeAsrModelId(sense, sense, setOf(v3, sense), g6))
    }

    @Test
    fun removingTheActiveModelPromotesItsSuccessorImmediately() {
        // Selection still names the removed model until disk is re-read.
        assertEquals(fast, activeAsrModelId(v3, v3, setOf(v2, fast), g6))
        // An explicit preference that is still installed beats catalog order.
        assertEquals(v2, activeAsrModelId(v3, v2, setOf(v2, fast), g6))
    }
}
