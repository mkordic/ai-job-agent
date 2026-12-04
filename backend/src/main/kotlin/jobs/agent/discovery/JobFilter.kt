package jobs.agent.discovery

import java.text.Normalizer
import java.util.Locale
import java.util.regex.Pattern
import kotlinx.serialization.Serializable

@Serializable
data class FilterReason(val code: String, val blocking: Boolean, val detail: String) {
    companion object {
        const val LOCATION_NOT_ELIGIBLE = "location_not_eligible"
        const val LOCATION_UNKNOWN = "location_unknown"
        const val EXCLUDED_TERM = "excluded_term"
        const val DUPLICATE = "duplicate"
        const val SALARY_UNDISCLOSED = "salary_undisclosed"
        /** Set by AI matching. The detail quotes the posting. */
        const val MUST_HAVE_NOT_MET = "must_have_not_met"
        const val SALARY_BELOW_EXPECTATION = "salary_below_expectation"
    }
}

data class DuplicateRef(val title: String, val companyName: String)

/** The job attributes that deterministic filters may inspect. */
data class JobFacts(
    val title: String,
    val companyName: String,
    val categories: List<String>,
    val description: String,
    val locationRestrictions: List<String>,
    val salaryDisclosed: Boolean,
    val duplicateOf: DuplicateRef?,
)

data class EvaluationContext(val excludedTerms: List<String>, val countryCode: String?)

/** Deterministic pre-AI filtering. Each reason names its evidence. Unknown eligibility stays unknown. */
object JobFilter {
    fun evaluate(job: JobFacts, context: EvaluationContext): List<FilterReason> = buildList {
        job.duplicateOf?.let {
            add(FilterReason(FilterReason.DUPLICATE, true, "Same company and title as the earlier listing \"${it.title}\" at ${it.companyName}."))
        }
        val fields = listOf(
            "title" to job.title,
            "company name" to job.companyName,
            "categories" to job.categories.joinToString("\n"),
            "description" to job.description,
        )
        for (term in context.excludedTerms) {
            val pattern = wholeWords(term)
            fields.firstOrNull { (_, text) -> pattern.matcher(text).find() }?.let { (field, _) ->
                add(FilterReason(FilterReason.EXCLUDED_TERM, true, "Excluded term \"$term\" appears in the $field."))
            }
        }
        location(job.locationRestrictions, context.countryCode)?.let(::add)
        if (!job.salaryDisclosed) add(FilterReason(FilterReason.SALARY_UNDISCLOSED, false, "The source does not disclose compensation."))
    }

    private fun location(restrictions: List<String>, countryCode: String?): FilterReason? {
        if (restrictions.isEmpty()) return null
        val listed = restrictions.joinToString(", ")
        if (countryCode == null) {
            return FilterReason(FilterReason.LOCATION_UNKNOWN, false,
                "Restricted to $listed. Add your country of residence to check eligibility.")
        }
        val codes = restrictions.map(CountryNames::code)
        if (countryCode in codes) return null
        val unrecognized = restrictions.filterIndexed { i, _ -> codes[i] == null }
        if (unrecognized.isNotEmpty()) {
            return FilterReason(FilterReason.LOCATION_UNKNOWN, false,
                "Could not interpret the location restriction ${unrecognized.joinToString(", ")}. Check eligibility on the source.")
        }
        return FilterReason(FilterReason.LOCATION_NOT_ELIGIBLE, true,
            "Restricted to $listed. Your country of residence is ${CountryNames.displayName(countryCode)}.")
    }

    private fun wholeWords(term: String): Pattern = Pattern.compile(
        "(?<![\\p{L}\\p{N}])" + term.trim().split(Regex("\\s+")).joinToString("\\s+") { Pattern.quote(it) } + "(?![\\p{L}\\p{N}])",
        Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE,
    )
}

/** Maps English country names used by sources to ISO 3166-1 alpha-2 codes. */
object CountryNames {
    private val byName: Map<String, String> = buildMap {
        for (code in Locale.getISOCountries()) put(normalize(displayName(code)), code)
        val aliases = mapOf(
            "US" to listOf("USA", "United States of America", "U.S.", "U.S.A."),
            "GB" to listOf("UK", "U.K.", "Great Britain"),
            "CZ" to listOf("Czech Republic"),
            "TR" to listOf("Turkey", "Turkiye"),
            "KR" to listOf("Republic of Korea", "Korea, Republic of"),
            "RU" to listOf("Russian Federation"),
            "VN" to listOf("Viet Nam"),
            "CI" to listOf("Ivory Coast"),
            "MK" to listOf("Macedonia"),
            "HK" to listOf("Hong Kong"),
            "MO" to listOf("Macau", "Macao"),
            "PS" to listOf("Palestine"),
            "AE" to listOf("UAE"),
            "SZ" to listOf("Swaziland"),
            "MM" to listOf("Myanmar", "Burma"),
            "CD" to listOf("Democratic Republic of the Congo", "DR Congo"),
            "CG" to listOf("Republic of the Congo"),
            "CV" to listOf("Cabo Verde"),
            "TL" to listOf("East Timor"),
            "VA" to listOf("Holy See", "Vatican"),
            "XK" to listOf("Kosovo"),
            "KP" to listOf("Korea, Democratic People's Republic of", "North Korea"),
            "BN" to listOf("Brunei Darussalam"),
            "LA" to listOf("Lao People's Democratic Republic"),
            "SY" to listOf("Syrian Arab Republic"),
            "VG" to listOf("Virgin Islands, British"),
            "VI" to listOf("Virgin Islands, U.S."),
            "FM" to listOf("Micronesia, Federated States of"),
        )
        aliases.forEach { (code, names) -> names.forEach { put(normalize(it), code) } }
    }

    /** Also accepts ISO long forms such as "Iran, Islamic Republic of" and "Holy See (Vatican City State)". */
    fun code(name: String): String? {
        byName[normalize(name)]?.let { return it }
        val withoutQualifier = name.replace(Regex("\\(.*?\\)"), " ")
        byName[normalize(withoutQualifier)]?.let { return it }
        return byName[normalize(withoutQualifier.substringBefore(','))]
    }

    fun displayName(code: String): String = Locale.of("", code).getDisplayCountry(Locale.ENGLISH)

    private fun normalize(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .lowercase(Locale.ROOT)
        .replace("&", " and ")
        .replace(Regex("[^a-z0-9]+"), " ")
        .replace(Regex("\\bsaint\\b"), "st")
        .replace(Regex("^the "), "")
        .trim()
}
