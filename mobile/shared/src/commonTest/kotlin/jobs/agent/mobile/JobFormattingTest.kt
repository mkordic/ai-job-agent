package jobs.agent.mobile

import kotlin.test.*

class JobFormattingTest {
    @Test
    fun salaryShowsOnlyDisclosedBoundsWithCurrencyAndPeriod() {
        assertEquals("Salary not disclosed", salaryLine(null))
        assertEquals("Salary not disclosed", salaryLine(Salary(null, null, "USD", "annual", "listing")))
        assertEquals("USD 80,000–100,000 per year", salaryLine(Salary(80000.0, 100000.0, "USD", "annual", "listing")))
        assertEquals("EUR 5,000 per month", salaryLine(Salary(5000.0, 5000.0, "EUR", "monthly", "listing")))
        assertEquals("From GBP 45.50 per hour", salaryLine(Salary(45.5, null, "GBP", "hourly", "listing")))
        assertEquals("Up to USD 1,234,567 per week", salaryLine(Salary(null, 1234567.0, "USD", "weekly", "listing")))
        assertEquals("USD 900 per quarter", salaryLine(Salary(900.0, 900.0, "USD", "quarter", "listing")))
    }

    @Test
    fun amountsAreGroupedAndRounded() {
        assertEquals("0", formatAmount(0.0))
        assertEquals("999", formatAmount(999.0))
        assertEquals("1,000", formatAmount(1000.0))
        assertEquals("12,345.68", formatAmount(12345.678))
        assertEquals("-1,500", formatAmount(-1500.0))
    }

    @Test
    fun onlyHttpsLinksOpen() {
        assertTrue(isOpenableLink("https://himalayas.app/companies/x/jobs/y?utm_source=api"))
        assertFalse(isOpenableLink("http://himalayas.app/jobs/y"))
        assertFalse(isOpenableLink("javascript:alert(1)"))
        assertFalse(isOpenableLink("https://"))
        assertFalse(isOpenableLink("https://example.com/a b"))
        assertFalse(isOpenableLink("HTTPS://example.com"))
    }

    @Test
    fun descriptiveLines() {
        assertEquals("No location restriction listed", locationLine(emptyList(), emptyList()))
        assertEquals("Location: Serbia, Germany", locationLine(listOf("Serbia", "Germany"), emptyList()))
        assertEquals("Filtered: Mentions fintech", reasonLine(FilterReason("excluded_term", true, "Mentions fintech")))
        assertEquals("Note: Salary not disclosed", reasonLine(FilterReason("salary_undisclosed", false, "Salary not disclosed")))
        assertNull(employmentLine(null, emptyList()))
        assertEquals("Full Time · Senior, Mid-level", employmentLine("Full Time", listOf("Senior", "Mid-level")))
        assertEquals("Contractor", employmentLine("Contractor", emptyList()))
        assertEquals(listOf("android developer", "kotlin"), termsFrom("  android developer \n\n kotlin\n  "))
    }

    @Test
    fun longCountryListsAreCounted() {
        val five = List(5) { "Country $it" }
        val six = five + "Country 5"
        assertFalse(isLongCountryList(five))
        assertEquals("Location: Country 0, Country 1, Country 2, Country 3, Country 4", locationLine(five, emptyList()))
        assertTrue(isLongCountryList(six))
        val salary = FilterReason("salary_undisclosed", false, "Not disclosed")
        assertEquals("Location: 6 countries, including yours", locationLine(six, listOf(salary)))
        // Without a confirmed match the line makes no claim. The reason itself is shown on the card.
        assertEquals("Location: 6 countries", locationLine(six, listOf(FilterReason("location_unknown", false, "Unknown"))))
        assertEquals("Location: 6 countries", locationLine(six, listOf(salary, FilterReason("location_not_eligible", true, "Not listed"))))
    }

    @Test
    fun runStatusIncludesTriggerTimesAndSummary() {
        val run = DiscoveryRun("succeeded", "on_demand", "2026-12-04T10:00:00Z", "2026-12-04T10:01:30.123Z",
            DiscoverySummary(40, 3, 2, 1))
        assertEquals(
            "Last run: Finished (on demand) · requested 2026-12-04 10:00 UTC · finished 2026-12-04 10:01 UTC",
            runStatusLine(run),
        )
        assertEquals("Fetched 40 · new 3 · inbox 2 · filtered 1", summaryLine(run.summary!!))
        assertEquals("Last run: Queued (scheduled) · requested 2026-12-04 10:00 UTC",
            runStatusLine(DiscoveryRun("queued", "scheduled", "2026-12-04T10:00:00Z")))
    }

    @Test
    fun matchingRunAndSummary() {
        val run = MatchingRun("succeeded", "after_discovery", "2026-12-04T10:00:00Z", "2026-12-04T10:01:00Z",
            MatchingSummary(3, 1, 16, true, 0.032))
        assertEquals(
            "Last AI ranking: Finished (after discovery) · requested 2026-12-04 10:00 UTC · finished 2026-12-04 10:01 UTC",
            runStatusLine(run),
        )
        assertEquals("Assessed 3 · could not assess 1 · waiting 16 · cost $0.03 · monthly AI limit reached", matchingSummaryLine(run.summary!!))
        assertEquals("Assessed 0 · could not assess 0 · waiting 0 · cost $0.00", matchingSummaryLine(MatchingSummary(0, 0, 0, false, 0.0)))
        assertNull(runFailureMessage(run))
    }

    @Test
    fun signInFailuresNameTheCause() {
        assertEquals("Google credential was rejected.", signInFailureMessage(io.ktor.http.HttpStatusCode.Unauthorized))
        assertEquals("This Google account is not invited to this server. Ask its owner to add your address.",
            signInFailureMessage(io.ktor.http.HttpStatusCode.Forbidden))
        assertEquals("Sign-in is unavailable. Check the backend configuration and try again.",
            signInFailureMessage(io.ktor.http.HttpStatusCode.ServiceUnavailable))
    }

    @Test
    fun failedRunsExplainWhy() {
        fun failed(code: String?) = runFailureMessage(MatchingRun("failed", "on_demand", "2026-12-04T10:00:00Z", "2026-12-04T10:01:00Z", failure = code))
        assertEquals("Anthropic rejected your API key. Store a new key in the Matching tab.", failed("key_rejected"))
        assertEquals("Anthropic refused the request. Check the spend limit and billing in your Anthropic console.", failed("provider_rejected"))
        assertEquals("Anthropic could not be reached after several attempts. Try again later.", failed("provider_unavailable"))
        assertEquals("Store your Anthropic API key in the Matching tab first.", failed("key_missing"))
        assertEquals("AI ranking stopped because of an error on the server. Try again later.", failed("internal_error"))
        assertEquals("AI ranking stopped because of an error on the server. Try again later.", failed(null), "Older servers send no code")
        assertNull(runFailureMessage(MatchingRun("queued", "on_demand", "2026-12-04T10:00:00Z", failure = "key_rejected")))
    }

    @Test
    fun dollarsShowCentsAndNeverHideTinyCosts() {
        assertEquals("$0.00", formatUsd(0.0))
        assertEquals("$0.03", formatUsd(0.032))
        assertEquals("<$0.01", formatUsd(0.001))
        assertEquals("$0.01", formatUsd(0.005))
        assertEquals("$5.00", formatUsd(5.0))
        assertEquals("$1,234.50", formatUsd(1234.5))
    }

    @Test
    fun matchDetailsShowVerdictsWithTheirQuotes() {
        val match = MatchResult("assessed", 83, emptyList(), null, inputTruncated = true, model = "claude-opus-5-5",
            assessedAt = "2026-12-04T10:02:00.123Z")
        assertEquals("AI match 83/100", matchHeadline(match))
        assertEquals("AI could not assess this job", matchHeadline(match.copy(status = "not_assessable", score = null)))
        assertEquals("Assessed by claude-opus-5-5 · 2026-12-04 10:02 UTC · long description was shortened", assessmentFootnote(match))
        assertEquals("Assessed by claude-opus-5-5 · 2026-12-04 10:02 UTC", assessmentFootnote(match.copy(inputTruncated = false)))
        assertEquals(
            "Met: Kotlin (must-have) — \u201CWe use Kotlin daily\u201D",
            criterionLine(CriterionResult("Kotlin", "must_have", "met", "We use Kotlin daily")),
        )
        assertEquals(
            "Not met: Fully remote (nice to have) — \u201COffice in Berlin\u201D",
            criterionLine(CriterionResult("Fully remote", "nice_to_have", "not_met", "Office in Berlin")),
        )
        assertEquals(
            "Unknown: Fully remote (nice to have) — not confirmed by the posting",
            criterionLine(CriterionResult("Fully remote", "nice_to_have", "unknown", null)),
        )
        assertEquals(
            "USD 120,000–140,000 per year (read from the posting text)",
            extractedSalaryLine(Salary(120000.0, 140000.0, "USD", "annual", "ai_extracted", "USD 120,000 - 140,000 per year")),
        )
    }

    @Test
    fun aiSettingsLines() {
        assertEquals("No API key stored.", keyStatusLine(AiKeyState("missing")))
        assertEquals("Key ending in \u2026abcd is stored encrypted on the server.", keyStatusLine(AiKeyState("active", "abcd")))
        assertEquals("Anthropic rejected the key ending in \u2026abcd. Store a new key.", keyStatusLine(AiKeyState("rejected", "abcd")))
        assertEquals("The stored key can no longer be read on the server. Store it again.", keyStatusLine(AiKeyState("unreadable", "abcd")))

        val model = AiModel("claude-haiku-5-5", 0.1, 0.5, "2026-11-03")
        assertEquals("claude-haiku-5-5 · $0.10 input / $0.50 output per million tokens", modelLine(model))
        val settings = AiSettings("anthropic", "claude-haiku-5-5", 5.0, AiKeyState("active", "abcd"),
            AiUsage("2026-12-01", 0.032, 0.15, 4.818, 1), listOf(model))
        assertEquals(
            "Since 2026-12-01: $0.03 spent in 1 call, $0.15 reserved for calls in progress. $4.82 of $5.00 left.",
            usageLine(settings),
        )
        assertEquals(
            "Since 2026-12-01: $0.00 spent in 0 calls. AI is off until you set a monthly limit.",
            usageLine(settings.copy(monthlyLimitUsd = null, usage = AiUsage("2026-12-01", 0.0, 0.0, null, 0))),
        )
        assertEquals("Store your Anthropic API key in the Matching tab first.", notReadyMessage("key_missing"))
        assertEquals("AI ranking cannot start yet (future_code).", notReadyMessage("future_code"))
    }

    @Test
    fun monthlyLimitInput() {
        assertEquals(LimitInput.Off, parseMonthlyLimit("  "))
        assertEquals(LimitInput.Usd(5.0), parseMonthlyLimit("5"))
        assertEquals(LimitInput.Usd(12.5), parseMonthlyLimit("12.5"))
        assertEquals(LimitInput.Usd(0.99), parseMonthlyLimit("0,99"))
        assertEquals(LimitInput.Usd(20.0), parseMonthlyLimit("$20"))
        assertEquals(LimitInput.Usd(1000.0), parseMonthlyLimit("1000"))
        listOf("0", "0.001", "1000.01", "1001", "1.234", "abc", "-5", "1e3").forEach {
            assertNull(parseMonthlyLimit(it), "Rejects \"$it\"")
        }
        assertEquals("", limitText(null))
        assertEquals("5", limitText(5.0))
        assertEquals("12.50", limitText(12.5))
        assertEquals("1000", limitText(1000.0))
        assertEquals(LimitInput.Usd(1000.0), parseMonthlyLimit(limitText(1000.0)), "Shown limits parse back")
    }

    @Test
    fun salaryExpectationInput() {
        assertEquals(80000.0, parseAmount("80000"))
        assertEquals(80000.0, parseAmount("80,000"))
        assertEquals(80000.0, parseAmount("80.000"))
        assertEquals(80000.0, parseAmount("80 000"))
        assertEquals(45.5, parseAmount("45.50"))
        assertEquals(45.5, parseAmount("45,5"))
        assertEquals(1234567.89, parseAmount("1,234,567.89"))
        assertEquals(1234567.89, parseAmount("1.234.567,89"))
        assertEquals(80000.0, parseAmount(formatAmount(80000.0)), "Shown amounts parse back")
        listOf("0.5", "abc", "100000001", "", "12.345.6", "-100").forEach { assertNull(parseAmount(it), "Rejects \"$it\"") }
        assertEquals(
            listOf(Criterion("Kotlin", "must_have"), Criterion("Remote", "nice_to_have")),
            cleanCriteria(listOf(
                Criterion("  Kotlin ", "must_have"), Criterion("", "must_have"), Criterion("KOTLIN", "nice_to_have"),
                Criterion("Remote", "nice_to_have"),
            )),
        )
    }
}
