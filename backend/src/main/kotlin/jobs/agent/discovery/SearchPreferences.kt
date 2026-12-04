package jobs.agent.discovery

import kotlinx.serialization.Serializable

@Serializable
data class SearchPreferences(val searchTerms: List<String>, val excludedTerms: List<String>) {
    fun isValid(): Boolean = searchTerms.size <= MAX_SEARCH_TERMS && excludedTerms.size <= MAX_EXCLUDED_TERMS &&
        (searchTerms + excludedTerms).all(::validTerm) &&
        searchTerms.distinctBy { it.lowercase() }.size == searchTerms.size &&
        excludedTerms.distinctBy { it.lowercase() }.size == excludedTerms.size

    companion object {
        const val MAX_SEARCH_TERMS = 5
        const val MAX_EXCLUDED_TERMS = 30
        val EMPTY = SearchPreferences(emptyList(), emptyList())

        private fun validTerm(term: String): Boolean {
            val length = term.codePointCount(0, term.length)
            return length in 2..60 && term == term.trim() && term.none(Char::isISOControl) && term.any(Char::isLetterOrDigit)
        }
    }
}
