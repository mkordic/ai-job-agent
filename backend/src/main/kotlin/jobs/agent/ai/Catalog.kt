package jobs.agent.ai

import java.time.LocalDate

/**
 * List prices in nano-USD per token. One USD per million tokens equals 1000 nano-USD per token.
 * cacheWrite is the five-minute cache write price.
 */
data class ModelPrice(val input: Long, val output: Long, val cacheRead: Long, val cacheWrite: Long) {
    init {
        require(input > 0 && output > 0 && cacheRead > 0 && cacheWrite >= input)
    }
}

/** [maxInputTokens] keeps every call inside the price tier that [price] describes. */
data class AiModel(val id: String, val price: ModelPrice, val maxInputTokens: Long = Long.MAX_VALUE)

data class AiProviderInfo(val id: String, val models: List<AiModel>, val defaultModel: String, val pricesAsOf: LocalDate) {
    fun model(id: String): AiModel? = models.firstOrNull { it.id == id }
}

/** Providers and models a user may select. Prices drive budget reservations and settlement. */
object AiCatalog {
    const val ANTHROPIC = "anthropic"

    // First-party Claude API list prices, cached 2026-11-03. Claude Haiku 5.5 doubles above 100K input tokens.
    val providers: List<AiProviderInfo> = listOf(
        AiProviderInfo(
            id = ANTHROPIC,
            models = listOf(
                AiModel("claude-opus-5-5", ModelPrice(input = 4_000, output = 20_000, cacheRead = 200, cacheWrite = 5_000)),
                AiModel("claude-sonnet-5-5", ModelPrice(input = 2_000, output = 10_000, cacheRead = 100, cacheWrite = 2_500)),
                AiModel("claude-haiku-5-5", ModelPrice(input = 100, output = 500, cacheRead = 10, cacheWrite = 125), maxInputTokens = 100_000),
            ),
            defaultModel = "claude-opus-5-5",
            pricesAsOf = LocalDate.of(2026, 11, 3),
        ),
    )

    fun provider(id: String): AiProviderInfo? = providers.firstOrNull { it.id == id }
    fun model(provider: String, model: String): AiModel? = provider(provider)?.model(model)
    val default: AiProviderInfo get() = providers.first()
}
