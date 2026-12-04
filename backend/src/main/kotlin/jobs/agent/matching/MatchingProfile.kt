package jobs.agent.matching

import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.util.Currency
import java.util.Locale
import jobs.agent.discovery.SalaryPeriod
import kotlinx.serialization.Serializable

@Serializable
data class Criterion(val text: String, val importance: String) {
    companion object {
        const val MUST_HAVE = "must_have"
        const val NICE_TO_HAVE = "nice_to_have"
    }
}

@Serializable
data class SalaryExpectation(val minimum: Double, val currency: String, val period: String) {
    val periodValue: SalaryPeriod get() = requireNotNull(SalaryPeriod.fromWire(period))
    val amount: BigDecimal get() = BigDecimal.valueOf(minimum).setScale(2, RoundingMode.HALF_UP)
}

/** Self-reported requirements used for AI matching. Nothing here is inferred. */
@Serializable
data class MatchingProfile(val criteria: List<Criterion>, val salaryExpectation: SalaryExpectation?) {
    val isEmpty: Boolean get() = criteria.isEmpty() && salaryExpectation == null

    fun isValid(): Boolean {
        if (criteria.size > MAX_CRITERIA) return false
        if (criteria.map { it.text.lowercase(Locale.ROOT) }.toSet().size != criteria.size) return false
        if (!criteria.all { validText(it.text) && it.importance in importances }) return false
        val salary = salaryExpectation ?: return true
        return salary.minimum.isFinite() && salary.minimum >= 1.0 && salary.minimum <= 100_000_000.0 &&
            isCurrency(salary.currency) && SalaryPeriod.fromWire(salary.period) != null
    }

    /**
     * Identity of everything an assessment depends on besides the posting. Changing it makes assessments stale.
     * The model is excluded so that switching models does not discard paid assessments.
     */
    fun contextKey(): ByteArray {
        val canonical = buildString {
            append(MatchPrompt.VERSION).append('\u0000')
            criteria.forEach { append(it.importance).append('\u0001').append(it.text).append('\u0000') }
            salaryExpectation?.let { append(it.amount.toPlainString()).append('\u0001').append(it.currency).append('\u0001').append(it.period) }
        }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
    }

    companion object {
        const val MAX_CRITERIA = 12
        val EMPTY = MatchingProfile(emptyList(), null)
        private val importances = setOf(Criterion.MUST_HAVE, Criterion.NICE_TO_HAVE)

        private fun validText(text: String): Boolean = text == text.trim() &&
            text.codePointCount(0, text.length) in 3..160 &&
            text.none(Char::isISOControl) &&
            text.any(Char::isLetterOrDigit)

        fun isCurrency(code: String): Boolean = code.length == 3 && code.all { it in 'A'..'Z' } &&
            runCatching { Currency.getInstance(code) }.isSuccess
    }
}

interface MatchingProfileStore {
    fun matchingProfile(userId: java.util.UUID): MatchingProfile
    fun replace(userId: java.util.UUID, profile: MatchingProfile): MatchingProfile
}
