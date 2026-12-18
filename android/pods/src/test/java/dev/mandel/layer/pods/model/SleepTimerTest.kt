package dev.mandel.layer.pods.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepTimerTest {

    @Test
    fun presetParseEncodeAndDefaults() {
        assertEquals(listOf(15, 30, 45, 60), SleepTimerPresets.parse(null))
        assertEquals(emptyList<Int>(), SleepTimerPresets.parse(""))
        // Filters out-of-range values, deduplicates, sorts ascending, and caps at 8
        assertEquals(
            listOf(1, 10, 15, 20, 30, 45, 60, 120),
            SleepTimerPresets.parse("0, -5, 60, 15, 481, 120, 10, 1, 20, 30, 45, 30, 200, 480"),
        )
        assertEquals("15,25,30,45,60", SleepTimerPresets.encode(listOf(60, 25, 15, 25, 0, 500, 30, 45)))
    }

    @Test
    fun rememberPresetDeduplicatesBoundsCapsAndPreservesDefaults() {
        var presets = SleepTimerPresets.DEFAULT_PRESETS
        // Out-of-bounds ignored
        assertEquals(presets, SleepTimerPresets.rememberPreset(presets, 0))
        assertEquals(presets, SleepTimerPresets.rememberPreset(presets, -1))
        assertEquals(presets, SleepTimerPresets.rememberPreset(presets, 481))

        // Adds custom preset sorted ascending
        presets = SleepTimerPresets.rememberPreset(presets, 20)
        assertEquals(listOf(15, 20, 30, 45, 60), presets)

        // Duplicate custom preset is a no-op
        assertEquals(listOf(15, 20, 30, 45, 60), SleepTimerPresets.rememberPreset(presets, 20))

        // Fill up to cap of 8
        presets = SleepTimerPresets.rememberPreset(presets, 10)
        presets = SleepTimerPresets.rememberPreset(presets, 90)
        presets = SleepTimerPresets.rememberPreset(presets, 120)
        assertEquals(8, presets.size)
        assertEquals(listOf(10, 15, 20, 30, 45, 60, 90, 120), presets)

        // 9th preset evicts a custom preset (keeping cap at 8 and keeping defaults intact)
        presets = SleepTimerPresets.rememberPreset(presets, 480)
        assertEquals(8, presets.size)
        assertTrue(480 in presets)
        assertTrue(presets.containsAll(SleepTimerPresets.DEFAULT_PRESETS))

        // Remove works cleanly
        val afterRemove = SleepTimerPresets.removePreset(presets, 480)
        assertEquals(7, afterRemove.size)
        assertFalse(480 in afterRemove)
    }

    @Test
    fun keypadReducerHandlesLeadingZeroBoundsAndBackspace() {
        var digits = ""
        // Leading zero ignored
        digits = SleepTimerKeypad.appendDigit(digits, '0')
        assertEquals("", digits)
        assertNull(SleepTimerKeypad.parseMinutes(digits))
        assertEquals("Enter minutes", SleepTimerKeypad.readout(digits))

        // Type 480 (exact upper bound)
        digits = SleepTimerKeypad.appendDigit(digits, '4')
        assertEquals("4", digits)
        assertEquals(4, SleepTimerKeypad.parseMinutes(digits))
        assertEquals("4 min", SleepTimerKeypad.readout(digits))

        digits = SleepTimerKeypad.appendDigit(digits, '8')
        assertEquals("48", digits)
        assertEquals(48, SleepTimerKeypad.parseMinutes(digits))

        digits = SleepTimerKeypad.appendDigit(digits, '0')
        assertEquals("480", digits)
        assertEquals(480, SleepTimerKeypad.parseMinutes(digits))
        assertEquals("480 min · 8 h", SleepTimerKeypad.readout(digits))

        // 4th digit rejected
        assertEquals("480", SleepTimerKeypad.appendDigit(digits, '5'))

        // Backspace + attempt >480 (e.g., 481) rejected
        digits = SleepTimerKeypad.backspace(digits)
        assertEquals("48", digits)
        assertEquals("48", SleepTimerKeypad.appendDigit(digits, '1'))

        // Non-digit ignored
        assertEquals("48", SleepTimerKeypad.appendDigit(digits, 'x'))

        // 90 min readout formats hours + minutes
        assertEquals("90 min · 1 h 30 m", SleepTimerKeypad.readout("90"))

        // Backspace to empty
        digits = SleepTimerKeypad.backspace(SleepTimerKeypad.backspace(digits))
        assertEquals("", digits)
        assertEquals("", SleepTimerKeypad.backspace(digits))
    }
}
