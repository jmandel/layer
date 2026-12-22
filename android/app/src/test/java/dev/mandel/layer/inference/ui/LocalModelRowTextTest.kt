package dev.mandel.layer.inference.ui

import dev.mandel.layer.inference.ModelCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class LocalModelRowTextTest {
    private val catalog = ModelCatalog.ASR_MODELS

    private val fast = ModelCatalog.PARAKEET_CTC_110M_ID
    private val v2 = ModelCatalog.PARAKEET_TDT_V2_ID
    private val sense = ModelCatalog.SENSE_VOICE_SMALL_ID

    @Test
    fun transcriptionRowsAreShortAndDistinct() {
        assertEquals(
            listOf(
                "Parakeet 110M" to "Fast · English",
                "Parakeet TDT 0.6B v2" to "Highest accuracy · English",
                "SenseVoice Small" to "Fast · 5\u00A0languages",
            ),
            catalog.map { modelRowTitle(it) to modelDescription(it) },
        )
    }

    @Test
    fun descriptionsNeverRepeatTheSizeShownOnTheStatusLine() {
        ModelCatalog.ALL_MODELS.forEach { spec ->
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
        assertNull(activeAsrModelId(selectedId = fast, preferredId = null, readyIds = emptySet(), catalog = catalog))
    }

    @Test
    fun selectedModelStaysActiveWhenAnotherIsInstalled() {
        assertEquals(sense, activeAsrModelId(sense, sense, setOf(fast, sense), catalog))
    }

    @Test
    fun removingTheActiveModelPromotesItsSuccessorImmediately() {
        // Selection still names the removed model until disk is re-read.
        assertEquals(v2, activeAsrModelId(fast, fast, setOf(sense, v2), catalog))
        // An explicit preference that is still installed beats catalog order.
        assertEquals(sense, activeAsrModelId(fast, sense, setOf(sense, v2), catalog))
    }
}
