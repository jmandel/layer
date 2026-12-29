package dev.mandel.layer.helm.call

import org.junit.Assert.*
import org.junit.Test

class CallToolBrokerTest {
    @Test fun claimAndDeliverOncePerCall() {
        val broker = CallToolBroker()
        val request = broker.submit("a", "1", "ask_helm")
        assertSame(request, broker.submit("a", "1", "ask_helm"))
        assertTrue(broker.start("a", "1"))
        assertFalse(broker.start("a", "1"))
        broker.submit("b", "1", "ask_helm")
        broker.expire("b", "1")
        assertFalse(broker.start("b", "1"))
        broker.complete("a", "1", "answer")
        assertEquals("answer", broker.deliver("a", "1")?.result)
        assertNull(broker.deliver("a", "1"))
    }

    @Test fun bargeIn() {
        val broker = CallToolBroker()
        val ids = listOf("ask_helm", "dtmf", "end_call")
        ids.forEach { broker.submit("a", it, it) }
        broker.start("a", "ask_helm")
        broker.cancel("a", ids)
        assertEquals(ToolState.DETACHED, broker.get("a", "ask_helm")?.state)
        ids.drop(1).forEach {
            assertEquals(ToolState.CANCELLED, broker.get("a", it)?.state)
            assertFalse(broker.start("a", it))
        }
        broker.complete("a", "ask_helm", "answer")
        assertEquals(Urgency.WHEN_IDLE, broker.deliver("a", "ask_helm")?.urgency)
    }
}
