package dev.mandel.layer.inference.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SearchActionTest {
    @Test
    fun onlyTheActionUnderWaySaysSo() {
        fun labels(busy: SearchAction?) = SearchAction.entries.map { it.label(busy) }
        assertEquals(listOf("Connect", "Test", "Disconnect"), labels(null))
        assertEquals(listOf("Connecting…", "Test", "Disconnect"), labels(SearchAction.CONNECT))
        assertEquals(listOf("Connect", "Testing…", "Disconnect"), labels(SearchAction.TEST))
        assertEquals(listOf("Connect", "Test", "Disconnecting…"), labels(SearchAction.DISCONNECT))
    }
}
