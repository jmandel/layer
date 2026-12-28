package dev.mandel.layer.helm

import org.junit.Assert.assertEquals
import org.junit.Test

class Utf8ByteLengthTest {
    @Test fun matchesEncoderForFilesAndTrimmedPlaybooks() {
        for (text in listOf("", " \t\n", "abc\u0000", "é水🌙  \n", "\u007f\u0080\u07ff\u0800",
            "\ud800", "\udc00", "\ud800\ud800\udc00\u2003", "a\udc00b\ud800 ")) {
            assertEquals(text.toByteArray(Charsets.UTF_8).size, utf8ByteLength(text))
            assertEquals(text.trimEnd().toByteArray(Charsets.UTF_8).size, utf8ByteLength(text, trimEnd = true))
        }
    }
}
