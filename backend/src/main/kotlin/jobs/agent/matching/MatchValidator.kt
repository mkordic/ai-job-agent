package jobs.agent.matching

import java.math.BigDecimal
import java.text.Normalizer
import jobs.agent.discovery.Salary
import jobs.agent.discovery.SalaryPeriod
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

enum class Verdict(val wire: String) {
    Met("met"), NotMet("not_met"), Unknown("unknown");

    companion object {
        fun fromWire(value: String?): Verdict? = entries.firstOrNull { it.wire == value }
    }
}

data class CriterionVerdict(val criterion: Criterion, val verdict: Verdict, val evidence: String?)

/** Salary stated in the posting text, with the quote that states it. */
data class ExtractedSalary(val salary: Salary, val evidence: String)

data class Assessment(val verdicts: List<CriterionVerdict>, val salary: ExtractedSalary?, val rejectedClaims: Int)

/**
 * Deterministic validation of untrusted model output. Malformed output is rejected as a whole.
 * A claim whose quote does not appear in the posting becomes unknown instead of being trusted.
 */
object MatchValidator {
    const val PROVENANCE_AI_EXTRACTED = "ai_extracted"

    /** Returns null when the output does not follow the schema or does not cover every criterion exactly once. */
    fun validate(output: String, criteria: List<Criterion>, posting: String): Assessment? {
        val root = try {
            Json.parseToJsonElement(output) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: return null
        val entries = root["criteria"] as? JsonArray ?: return null
        val salaryObject = root["salary"] as? JsonObject ?: return null
        if (entries.size != criteria.size) return null

        val haystack = normalize(posting)
        var rejected = 0
        val byId = HashMap<String, CriterionVerdict>()
        for (entry in entries) {
            val obj = entry as? JsonObject ?: return null
            val id = obj.string("id") ?: return null
            val index = criteria.indices.firstOrNull { MatchPrompt.criterionId(it) == id } ?: return null
            val verdict = Verdict.fromWire(obj.string("verdict")) ?: return null
            val evidence = obj.string("evidence") ?: return null
            if (id in byId) return null
            val criterion = criteria[index]
            byId[id] = if (verdict == Verdict.Unknown) {
                CriterionVerdict(criterion, Verdict.Unknown, null)
            } else {
                val quote = verifiedQuote(evidence, haystack)
                if (quote == null) rejected++
                if (quote == null) CriterionVerdict(criterion, Verdict.Unknown, null) else CriterionVerdict(criterion, verdict, quote)
            }
        }
        val verdicts = criteria.indices.map { byId[MatchPrompt.criterionId(it)] ?: return null }

        val salary = when (salaryObject.boolean("found")) {
            null -> return null
            false -> null
            true -> extractSalary(salaryObject, haystack).also { if (it == null) rejected++ }
        }
        return Assessment(verdicts, salary, rejected)
    }

    private fun extractSalary(obj: JsonObject, haystack: String): ExtractedSalary? {
        val quote = verifiedQuote(obj.string("evidence") ?: return null, haystack) ?: return null
        val min = obj.number("min")?.takeIf { it > 0 }
        val max = obj.number("max")?.takeIf { it > 0 }
        if (min == null && max == null) return null
        if (listOfNotNull(min, max).any { !it.isFinite() || it > 100_000_000.0 }) return null
        if (min != null && max != null && min > max) return null
        val currency = obj.string("currency")?.takeIf(MatchingProfile::isCurrency) ?: return null
        val period = SalaryPeriod.fromWire(obj.string("period")) ?: return null
        // Every amount must be written in the quote, so the model cannot invent or convert figures.
        val stated = amountsIn(quote)
        if (listOfNotNull(min, max).any { amount -> stated.none { kotlin.math.abs(it - amount) <= amount * 0.005 } }) return null
        return ExtractedSalary(
            Salary(min?.let(BigDecimal::valueOf), max?.let(BigDecimal::valueOf), currency, period, PROVENANCE_AI_EXTRACTED),
            quote,
        )
    }

    /** The normalized quote when it appears verbatim in the posting and carries content. */
    internal fun verifiedQuote(evidence: String, normalizedPosting: String): String? {
        val quote = normalize(evidence).trim('"', '\'', '“', '”', '‘', '’', ' ')
        if (quote.codePointCount(0, quote.length) > MatchPrompt.MAX_EVIDENCE_CHARS) return null
        if (quote.count(Char::isLetterOrDigit) < 2) return null
        return quote.takeIf { normalizedPosting.contains(it) }
    }

    internal fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFC).replace(Regex("\\s+"), " ").trim()

    private val number = Regex("(\\d[\\d.,'\\u00A0\\u202F ]*\\d|\\d)\\s*([kKmM](?![a-zA-Z]))?")

    /** Numbers written in [text], with thousands separators, decimal marks and k or m suffixes resolved. */
    internal fun amountsIn(text: String): List<Double> = number.findAll(text).mapNotNull { match ->
        val raw = match.groupValues[1].filterNot { it == ' ' || it == ' ' || it == ' ' || it == '\'' }
        val value = parseNumber(raw) ?: return@mapNotNull null
        when (match.groupValues[2].lowercase()) {
            "k" -> value * 1_000
            "m" -> value * 1_000_000
            else -> value
        }
    }.toList()

    private fun parseNumber(raw: String): Double? {
        val lastDot = raw.lastIndexOf('.')
        val lastComma = raw.lastIndexOf(',')
        val decimalMark = when {
            lastDot >= 0 && lastComma >= 0 -> if (lastDot > lastComma) '.' else ','
            lastDot >= 0 -> '.'.takeIf { raw.count { it == '.' } == 1 && raw.length - lastDot - 1 in 1..2 }
            lastComma >= 0 -> ','.takeIf { raw.count { it == ',' } == 1 && raw.length - lastComma - 1 in 1..2 }
            else -> null
        }
        val canonical = buildString {
            raw.forEachIndexed { i, c ->
                when {
                    c.isDigit() -> append(c)
                    decimalMark != null && c == decimalMark && i == raw.lastIndexOf(decimalMark) -> append('.')
                }
            }
        }
        return canonical.toDoubleOrNull()
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
    private fun JsonObject.number(key: String): Double? = (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
}
