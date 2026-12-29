package dev.mandel.layer.helm.call

import org.junit.Assert.assertEquals
import org.junit.Test

class DtmfDetectorTest {
    @Test fun allKeysRepeatedDigitsAndPausesAcrossOddByteBoundaries() {
        val pcm = DtmfGenerator.generate("0123456789,*#wABCDW11")
        val detector = DtmfDetector()
        val result = buildString {
            for (i in pcm.indices step 517) append(detector.feed(pcm.copyOfRange(i, minOf(i + 517, pcm.size))))
        }
        assertEquals("0123456789*#ABCD11", result)
    }

    @Test fun longToneLatchesAndShortBlipIsIgnored() {
        val detector = DtmfDetector()
        assertEquals("5", detector.feed(DtmfGenerator.generate("5", toneMs = 900)))
        assertEquals("", detector.feed(DtmfGenerator.generate("4", toneMs = 25)))
        assertEquals("5", detector.feed(DtmfGenerator.generate("5")))
    }
}
