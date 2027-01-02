package dev.mandel.layer.helm

import org.junit.Assert.*
import org.junit.Test

class TurnPresentationTest {
    private fun entry(
        id: String,
        kind: Entry.Kind,
        turn: String = "",
        text: String = "",
        tool: ToolRun? = null,
    ) = Entry(id = id, parent = null, kind = kind, text = text, tool = tool, turn = turn)

    private fun jsTool(id: String, turn: String, about: String) =
        entry(id, Entry.Kind.TOOL, turn = turn, tool = ToolRun("c_$id", "js", """{"about":"$about","code":"x"}""", "", ToolRun.State.DONE))

    private fun trace(
        kind: String,
        turnId: String,
        entryId: String = "",
        durationMs: Long?,
        outcome: String = "ok",
        costMicrosUsd: Long? = null,
        inputTokens: Long? = null,
        outputTokens: Long? = null,
        cachedTokens: Long? = null,
        provider: String? = null,
        modelId: String? = null,
    ) = TurnTrace(
        chatId = "c", turnId = turnId, attempt = 1, kind = kind, entryId = entryId,
        startedAt = 0L, durationMs = durationMs, outcome = outcome,
        provider = provider, modelId = modelId,
        inputTokens = inputTokens, outputTokens = outputTokens, cachedTokens = cachedTokens,
        costMicrosUsd = costMicrosUsd,
    )

    @Test fun foldsThinkingAndComputesTurnLedgerWithCostTokensAndRetries() {
        val path = listOf(
            entry("o1", Entry.Kind.OWNER, text = "Does Metcalf have origin bread"),
            entry("th1", Entry.Kind.THINKING, turn = "t1", text = "Let me search first"),
            jsTool("tl1", "t1", "Searching for Metcalf origin bread"),
            entry("th2", Entry.Kind.THINKING, turn = "t2", text = "Now open the bakery site"),
            jsTool("tl2", "t2", "Opening originbreads.com"),
            entry("th3", Entry.Kind.THINKING, turn = "t3", text = "Confirmed both stores"),
            entry("s1", Entry.Kind.SAY, turn = "t3", text = "Yes — Metcalfe's carries Origin Breads."),
        )
        val timings = TurnTimings.from(listOf(
            trace("model", "t1", durationMs = 2_800L, costMicrosUsd = 3_000L, inputTokens = 6_000L, outputTokens = 400L, cachedTokens = 0L, provider = "openrouter", modelId = "deepseek/r1"),
            trace("tool", "t1", entryId = "tl1", durationMs = 1_340L),
            trace("model", "t2", durationMs = 1_800L, outcome = "rate_limited"),
            trace("model", "t2", durationMs = 2_600L, costMicrosUsd = 4_000L, inputTokens = 12_000L, outputTokens = 500L, cachedTokens = 10_000L, provider = "openrouter", modelId = "deepseek/r1"),
            trace("tool", "t2", entryId = "tl2", durationMs = 991L),
            trace("model", "t3", durationMs = 8_100L, costMicrosUsd = 7_000L, inputTokens = 15_000L, outputTokens = 300L, cachedTokens = 13_000L, provider = "openrouter", modelId = "deepseek/r1"),
        ))

        val fold = foldThinking(path, live = false, timings = timings)
        assertEquals(setOf("th1", "th2", "th3"), fold.hiddenThinkingIds)
        assertEquals("Let me search first", fold.forTool["tl1"]?.single()?.text)
        assertEquals("Confirmed both stores", fold.forTurnEnd["s1"]?.single()?.text)

        assertEquals("Ran 1.3s", timings.toolDrawerHeader("tl1"))
        assertEquals("Ran 1.0s", timings.toolDrawerHeader("tl2"))

        val acct = timings.turnAccounting(path, ownerIndex = 0, endInclusive = path.lastIndex, modelDisplayName = "DeepSeek R1")!!
        assertEquals("think", acct.modelLabel)
        assertEquals("14s think · 2s tools", acct.footerTimeLabel)
        assertEquals("1¢", acct.costLabel) // 14,000 micros -> 1¢
        assertEquals(13_500L, acct.modelMs)
        assertEquals(2_331L, acct.toolMs)
        assertEquals(2, acct.toolCalls)
        assertEquals(1, acct.retries)
        assertTrue(acct.showWait)
        assertEquals(1_800L, acct.retryMs)
        assertEquals(33_000L, acct.inputTokens)
        assertEquals(1_200L, acct.outputTokens)
        assertEquals(23_000L, acct.cachedTokens)
        assertEquals(70, acct.cacheHitPercent)
        assertEquals("DeepSeek R1 · OpenRouter", acct.identity)
    }

    @Test fun usesModelLabelWhenNoReasoningTextAndOmitsSubscriptionCost() {
        val path = listOf(
            entry("o1", Entry.Kind.OWNER, text = "Compare Uber and Lyft"),
            jsTool("tl1", "t1", "Reading location"),
            entry("s1", Entry.Kind.SAY, turn = "t2", text = "Which airport?"),
        )
        val timings = TurnTimings.from(listOf(
            trace("model", "t1", durationMs = 6_200L, provider = "chatgpt", modelId = "gpt-6.3-astra"),
            trace("tool", "t1", entryId = "tl1", durationMs = 3_100L),
            trace("model", "t2", durationMs = 7_800L, provider = "chatgpt", modelId = "gpt-6.3-astra"),
        ))
        val acct = timings.turnAccounting(path, ownerIndex = 0, endInclusive = path.lastIndex, modelDisplayName = "GPT-6.3-Astra")!!
        assertEquals("model", acct.modelLabel)
        assertEquals("14s model · 3s tools", acct.footerTimeLabel)
        assertNull(acct.costLabel)
        assertEquals("GPT-6.3-Astra · ChatGPT", acct.identity)
    }

    @Test fun keepsLiveAndInterruptedThinkingVisible() {
        val livePath = listOf(
            entry("o1", Entry.Kind.OWNER, text = "Hi"),
            entry("th1", Entry.Kind.THINKING, turn = "t1", text = "Still reasoning..."),
        )
        assertTrue(foldThinking(livePath, live = true).hiddenThinkingIds.isEmpty())

        val abortedPath = listOf(
            entry("o1", Entry.Kind.OWNER, text = "Hi"),
            entry("th1", Entry.Kind.THINKING, turn = "t1", text = "Started thinking"),
            entry("p1", Entry.Kind.PROBLEM, text = "No connection"),
        )
        assertTrue(foldThinking(abortedPath, live = false).hiddenThinkingIds.isEmpty())
    }

    @Test fun formatsCostsAndDurationsPerSpec() {
        assertNull(formatCost(null))
        assertNull(formatCost(0L))
        assertEquals("<1¢", formatCost(2_000L))
        assertEquals("<1¢", formatCost(4_999L))
        assertEquals("1¢", formatCost(5_000L))
        assertEquals("1¢", formatCost(10_000L))
        assertEquals("14¢", formatCost(140_000L))
        assertEquals("99¢", formatCost(994_999L))
        assertEquals("$1.00", formatCost(995_000L))
        assertEquals("$1.23", formatCost(1_230_000L))

        assertEquals("<1s", formatStepDuration(0L))
        assertEquals("<1s", formatStepDuration(999L))
        assertEquals("4s", formatStepDuration(4_200L))
        assertEquals("1m 04s", formatStepDuration(64_000L))
        assertEquals("0.4s", formatLedgerSeconds(400L))
        assertEquals("14.2s", formatLedgerSeconds(14_200L))
        assertEquals("134.2s", formatLedgerSeconds(134_200L))
    }
}
