package jobs.agent.discovery

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JobFilterTest {
    private fun facts(
        title: String = "Android Developer",
        company: String = "Acme",
        categories: List<String> = listOf("Kotlin"),
        description: String = "Mobile apps",
        locations: List<String> = emptyList(),
        salary: Boolean = true,
        duplicate: DuplicateRef? = null,
    ) = JobFacts(title, company, categories, description, locations, salary, duplicate)

    private fun codes(job: JobFacts, excluded: List<String> = emptyList(), country: String? = "RS") =
        JobFilter.evaluate(job, EvaluationContext(excluded, country)).map { it.code to it.blocking }

    @Test
    fun unrestrictedDisclosedJobHasNoReasons() {
        assertEquals(emptyList(), codes(facts()))
    }

    @Test
    fun excludedTermsMatchWholeWordsCaseInsensitivelyAndNameTheField() {
        val reasons = JobFilter.evaluate(facts(company = "PayCo", categories = listOf("FinTech")), EvaluationContext(listOf("fintech"), "RS"))
        assertEquals(listOf(FilterReason.EXCLUDED_TERM to true), reasons.map { it.code to it.blocking })
        assertTrue("categories" in reasons.single().detail)
        assertEquals(emptyList(), codes(facts(description = "Fintechs are not our clients"), listOf("fintech")))
        assertEquals(emptyList(), codes(facts(description = "Ebanking"), listOf("banking")))
        assertEquals(listOf(FilterReason.EXCLUDED_TERM to true), codes(facts(description = "Retail  Banking platform"), listOf("retail banking")))
        assertEquals(listOf(FilterReason.EXCLUDED_TERM to true), codes(facts(title = "Ingeniero Bancário"), listOf("BANCÁRIO")))
    }

    @Test
    fun locationEligibilityUsesCountryCodesAndLeavesUnknownValuesUnknown() {
        assertEquals(emptyList(), codes(facts(locations = listOf("Germany", "Serbia"))))
        assertEquals(emptyList(), codes(facts(locations = listOf("United States of America")), country = "US"))
        assertEquals(emptyList(), codes(facts(locations = listOf("Türkiye")), country = "TR"))
        assertEquals(emptyList(), codes(facts(locations = listOf("Bosnia & Herzegovina")), country = "BA"))
        assertEquals(listOf(FilterReason.LOCATION_NOT_ELIGIBLE to true), codes(facts(locations = listOf("United States", "Canada"))))
        assertEquals(listOf(FilterReason.LOCATION_UNKNOWN to false), codes(facts(locations = listOf("Europe", "Canada"))))
        assertEquals(listOf(FilterReason.LOCATION_UNKNOWN to false), codes(facts(locations = listOf("Canada")), country = null))
        val detail = JobFilter.evaluate(facts(locations = listOf("Canada")), EvaluationContext(emptyList(), "RS")).single().detail
        assertTrue("Canada" in detail && "Serbia" in detail)
    }

    @Test
    fun duplicatesAndUndisclosedSalaryAreReported() {
        val reasons = codes(facts(salary = false, duplicate = DuplicateRef("Android Developer", "Acme")))
        assertEquals(listOf(FilterReason.DUPLICATE to true, FilterReason.SALARY_UNDISCLOSED to false), reasons)
    }

    @Test
    fun countryNamesAcceptIsoLongFormsSeenInSourceData() {
        val expected = mapOf(
            "Brunei Darussalam" to "BN", "Lao People's Democratic Republic" to "LA", "Holy See (Vatican City State)" to "VA",
            "Côte d'Ivoire" to "CI", "Svalbard and Jan Mayen" to "SJ", "Åland Islands" to "AX", "Turkey" to "TR",
            "Iran, Islamic Republic of" to "IR", "Korea, Republic of" to "KR", "Tanzania, United Republic of" to "TZ",
            "Falkland Islands (Malvinas)" to "FK", "Saint Martin (French part)" to "MF", "Saint Lucia" to "LC",
            "Taiwan, Province of China" to "TW", "Virgin Islands, British" to "VG",
        )
        expected.forEach { (name, code) -> assertEquals(code, CountryNames.code(name), name) }
        assertEquals(null, CountryNames.code("Korea"))
        assertEquals(null, CountryNames.code("Europe"))
    }

    @Test
    fun countryNamesCoverEveryIsoCode() {
        java.util.Locale.getISOCountries().forEach { assertEquals(it, CountryNames.code(CountryNames.displayName(it))) }
    }
}
