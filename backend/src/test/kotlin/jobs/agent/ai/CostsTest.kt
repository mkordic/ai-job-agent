package jobs.agent.ai

import java.time.Instant
import java.time.LocalDate
import kotlin.test.*

class CostsTest {
    private val opus = AiCatalog.model(AiCatalog.ANTHROPIC, "claude-opus-5-5")!!.price
    private val haiku = AiCatalog.model(AiCatalog.ANTHROPIC, "claude-haiku-5-5")!!.price

    @Test
    fun actualCostUsesEachTokenClassPriceAndRoundsUp() {
        // 1000 input at $4/MTok, 500 cache writes at $5/MTok, 2000 cache reads at $0.20/MTok, 300 output at $20/MTok.
        assertEquals(4_000 + 2_500 + 400 + 6_000, Costs.actualCost(opus, TokenUsage(1_000, 300, 2_000, 500)))
        assertEquals(1, Costs.actualCost(haiku, TokenUsage(1, 0, 0, 0)), "Fractions of a micro-USD round up")
        assertEquals(0, Costs.actualCost(haiku, TokenUsage(0, 0, 0, 0)))
    }

    @Test
    fun maxCostBoundsEveryInputTokenAtTheCacheWritePrice() {
        val bound = Costs.maxCost(opus, inputTokenBound = 10_000, maxOutputTokens = 4_096)
        assertEquals(50_000 + 81_920, bound)
        val worstCase = Costs.actualCost(opus, TokenUsage(input = 0, output = 4_096, cacheRead = 0, cacheWrite = 10_000))
        assertTrue(worstCase <= bound)
        assertFailsWith<ArithmeticException> { Costs.maxCost(opus, Long.MAX_VALUE / 2, 1) }
    }

    @Test
    fun limitsAcceptPositiveAmountsWithAtMostTwoDecimals() {
        assertEquals(5_000_000, Costs.microsFromUsd(5.0))
        assertEquals(10_000, Costs.microsFromUsd(0.01))
        assertEquals(12_340_000, Costs.microsFromUsd(12.34))
        assertNull(Costs.microsFromUsd(0.001))
        assertNull(Costs.microsFromUsd(0.0))
        assertNull(Costs.microsFromUsd(-1.0))
        assertNull(Costs.microsFromUsd(Double.NaN))
    }

    @Test
    fun periodsAreUtcCalendarMonths() {
        assertEquals(LocalDate.of(2026, 12, 1), Costs.periodStart(Instant.parse("2026-12-31T23:59:59Z")))
        assertEquals(LocalDate.of(2027, 1, 1), Costs.periodStart(Instant.parse("2027-01-01T00:00:00Z")))
    }

    @Test
    fun keysMustLookLikeProviderKeys() {
        assertTrue(AiAccounts.isPlausibleKey(AiCatalog.ANTHROPIC, "sk-ant-api03-abcdefghijklmnop"))
        assertFalse(AiAccounts.isPlausibleKey(AiCatalog.ANTHROPIC, "sk-ant-short"))
        assertFalse(AiAccounts.isPlausibleKey(AiCatalog.ANTHROPIC, "sk-ant-api03 abcdefghijklmnop"))
        assertFalse(AiAccounts.isPlausibleKey(AiCatalog.ANTHROPIC, "pk-abcdefghijklmnopqrstuvwxyz"))
        assertFalse(AiAccounts.isPlausibleKey("other", "sk-ant-api03-abcdefghijklmnop"))
    }
}
