package jobs.agent.ai

import java.time.Clock
import java.util.UUID
import kotlinx.serialization.Serializable

/** A user's provider, model and monthly spend limit. A null limit disables AI calls. */
data class AiSettings(val provider: String, val model: String, val monthlyLimitMicros: Long?) {
    companion object {
        val DEFAULT = AiSettings(AiCatalog.default.id, AiCatalog.default.defaultModel, null)
    }
}

interface AiSettingsStore {
    fun settings(userId: UUID): AiSettings
    fun replace(userId: UUID, settings: AiSettings)
}

enum class KeyStatus(val wire: String) { Missing("missing"), Active("active"), Rejected("rejected"), Unreadable("unreadable") }

data class KeyState(val status: KeyStatus, val hint: String?)

/** The secret service is not configured, so keys can be neither stored nor read. */
class SecretsUnavailable : Exception("Secret encryption is not configured")

/** A decrypted key. [version] identifies this stored copy, so later checks refer to exactly this key. */
class RevealedKey(val value: String, val version: String) {
    override fun toString() = "RevealedKey(version=$version)"
}

/** Encrypted BYOK keys. Plaintext leaves the vault only for an AI call of the same user. */
interface ApiKeyVault {
    fun store(userId: UUID, provider: String, apiKey: String)
    fun state(userId: UUID, provider: String): KeyState
    /** The key for an AI call, or null when it is missing, rejected or unreadable. */
    fun reveal(userId: UUID, provider: String): RevealedKey?
    /** True while [version] is still the user's stored, active key. */
    fun isCurrent(userId: UUID, provider: String, version: String): Boolean
    /** Marks [version] rejected. A key stored after it was revealed stays active. */
    fun markRejected(userId: UUID, provider: String, version: String)
    fun delete(userId: UUID, provider: String)
}

@Serializable
data class AiSettingsView(
    val provider: String,
    val model: String,
    val monthlyLimitUsd: Double?,
    val key: KeyView,
    val usage: UsageView,
    val models: List<ModelView>,
)

@Serializable
data class KeyView(val status: String, val hint: String?)

@Serializable
data class UsageView(val periodStart: String, val spentUsd: Double, val reservedUsd: Double, val remainingUsd: Double?, val calls: Int)

@Serializable
data class ModelView(val id: String, val inputUsdPerMillionTokens: Double, val outputUsdPerMillionTokens: Double, val pricesAsOf: String)

@Serializable
data class AiSettingsUpdate(val provider: String, val model: String, val monthlyLimitUsd: Double?)

@Serializable
data class AiKeyUpdate(val provider: String, val apiKey: String) {
    override fun toString() = "AiKeyUpdate(provider=$provider, apiKey=<redacted>)"
}

/** Settings, key and spend as one view of the signed-in user. */
class AiAccounts(
    private val settings: AiSettingsStore,
    private val keys: ApiKeyVault,
    private val ledger: SpendLedger,
    private val clock: Clock = Clock.systemUTC(),
) {
    fun view(userId: UUID): AiSettingsView {
        val current = settings.settings(userId)
        val provider = AiCatalog.provider(current.provider) ?: AiCatalog.default
        val key = keys.state(userId, current.provider)
        val usage = ledger.usage(userId, clock.instant())
        val used = usage.spentMicros + usage.reservedMicros
        return AiSettingsView(
            provider = current.provider,
            model = current.model,
            monthlyLimitUsd = current.monthlyLimitMicros?.let(Costs::usd),
            key = KeyView(key.status.wire, key.hint),
            usage = UsageView(
                periodStart = usage.periodStart.toString(),
                spentUsd = Costs.usd(usage.spentMicros),
                reservedUsd = Costs.usd(usage.reservedMicros),
                remainingUsd = current.monthlyLimitMicros?.let { Costs.usd(maxOf(0, it - used)) },
                calls = usage.calls,
            ),
            models = provider.models.map {
                ModelView(it.id, it.price.input / 1_000.0, it.price.output / 1_000.0, provider.pricesAsOf.toString())
            },
        )
    }

    /** Returns null when the provider, model or limit is invalid. */
    fun update(userId: UUID, update: AiSettingsUpdate): AiSettingsView? {
        AiCatalog.model(update.provider, update.model) ?: return null
        val limit = when (val usd = update.monthlyLimitUsd) {
            null -> null
            else -> Costs.microsFromUsd(usd)?.takeIf { it <= MAX_MONTHLY_LIMIT_MICROS } ?: return null
        }
        settings.replace(userId, AiSettings(update.provider, update.model, limit))
        return view(userId)
    }

    /** Returns null when the key is malformed. Throws [SecretsUnavailable] without a master key. */
    fun storeKey(userId: UUID, update: AiKeyUpdate): AiSettingsView? {
        if (AiCatalog.provider(update.provider) == null || !isPlausibleKey(update.provider, update.apiKey)) return null
        keys.store(userId, update.provider, update.apiKey)
        return view(userId)
    }

    fun deleteKey(userId: UUID): AiSettingsView {
        keys.delete(userId, settings.settings(userId).provider)
        return view(userId)
    }

    companion object {
        const val MAX_MONTHLY_LIMIT_MICROS = 1_000L * Costs.MICROS_PER_USD
        private val anthropicKey = Regex("sk-ant-[\\x21-\\x7E]{13,505}")

        fun isPlausibleKey(provider: String, key: String): Boolean = when (provider) {
            AiCatalog.ANTHROPIC -> anthropicKey.matches(key)
            else -> false
        }
    }
}
