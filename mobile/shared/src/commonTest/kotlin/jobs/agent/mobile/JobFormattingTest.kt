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
        assertEquals("No location restriction listed", locationLine(emptyList()))
        assertEquals("Location: Serbia, Germany", locationLine(listOf("Serbia", "Germany")))
        assertEquals("Filtered: Mentions fintech", reasonLine(FilterReason("excluded_term", true, "Mentions fintech")))
        assertEquals("Note: Salary not disclosed", reasonLine(FilterReason("salary_undisclosed", false, "Salary not disclosed")))
        assertNull(employmentLine(null, emptyList()))
        assertEquals("Full Time · Senior, Mid-level", employmentLine("Full Time", listOf("Senior", "Mid-level")))
        assertEquals("Contractor", employmentLine("Contractor", emptyList()))
        assertEquals(listOf("android developer", "kotlin"), termsFrom("  android developer \n\n kotlin\n  "))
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
}
