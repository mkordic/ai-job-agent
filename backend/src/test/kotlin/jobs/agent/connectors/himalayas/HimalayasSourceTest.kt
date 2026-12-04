package jobs.agent.connectors.himalayas

import io.ktor.http.HttpStatusCode
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import jobs.agent.discovery.SalaryPeriod
import jobs.agent.discovery.SourceQuery
import jobs.agent.discovery.SourceRateLimited
import jobs.agent.discovery.SourceRejectedQuery
import jobs.agent.discovery.SourceUnavailable
import jobs.agent.testing.FakeHimalayas
import jobs.agent.testing.himalayasJob
import kotlin.test.*
import kotlinx.coroutines.runBlocking

class HimalayasSourceTest {
    @Test
    fun mapsValidRecordsAndRejectsUntrustedOnes(): Unit = runBlocking {
        FakeHimalayas().use { fake ->
            val published = Instant.now().minusSeconds(600)
            fake.results["kotlin developer|RS"] = listOf(listOf(
                himalayasJob("valid", published = published, locations = listOf("Serbia"),
                    description = "<p>Ship <script>alert(1)</script><b>apps</b></p>", minSalary = 5000, maxSalary = null, period = "monthly", currency = "EUR"),
                himalayasJob("valid", title = "Same guid repeated"),
                himalayasJob("inconsistent-salary", minSalary = 100000, maxSalary = 50000),
                himalayasJob("no-currency", currency = null),
                himalayasJob("http-apply", applicationLink = "http://example.invalid/apply"),
                himalayasJob("script-apply", applicationLink = "javascript:alert(1)"),
                himalayasJob("expired", expires = Instant.now().minusSeconds(60)),
                himalayasJob("blank-title", title = "  "),
                kotlinx.serialization.json.buildJsonObject { put("title", kotlinx.serialization.json.JsonPrimitive(42)) },
            ))
            val source = HimalayasSource(fake.base)
            val page = source.search(SourceQuery("kotlin developer", "RS"), 1)

            val request = fake.requests.single()
            assertEquals(FakeHimalayas.Request("kotlin developer", "RS", "recent", 1, request.userAgent), request)
            assertTrue(request.userAgent!!.startsWith("ai-job-agent/"))
            assertEquals(listOf("valid", "inconsistent-salary", "no-currency"), page.jobs.map { it.sourceJobId.substringAfterLast('/') })
            assertEquals(5, page.rejected)
            assertTrue(page.hasMore)

            val job = page.jobs.first()
            assertEquals("himalayas", job.source)
            assertEquals("https://himalayas.app/companies/acme-apps/jobs/valid?utm_source=api", job.applicationUrl)
            assertEquals("https://himalayas.app/companies/acme-apps/jobs/valid", job.sourceUrl)
            assertEquals("Ship apps", job.description)
            assertEquals(listOf("Serbia"), job.locationRestrictions)
            assertEquals(published.epochSecond, job.publishedAt.epochSecond)
            assertEquals(BigDecimal.valueOf(5000.0), job.salary!!.min)
            assertNull(job.salary!!.max)
            assertEquals(SalaryPeriod.Monthly, job.salary!!.period)
            assertEquals("listing", job.salary!!.provenance)
            assertNull(page.jobs[1].salary, "Inconsistent salary stays unknown")
            assertNull(page.jobs[2].salary, "Salary without currency stays unknown")
        }
    }

    @Test
    fun emptyPageEndsSearchAndCountryIsOptional(): Unit = runBlocking {
        FakeHimalayas().use { fake ->
            val page = HimalayasSource(fake.base).search(SourceQuery("ios", null), 3)
            assertTrue(page.jobs.isEmpty())
            assertFalse(page.hasMore)
            assertEquals(FakeHimalayas.Request("ios", null, "recent", 3, fake.requests.single().userAgent), fake.requests.single())
        }
    }

    @Test
    fun mapsSourceFailures(): Unit = runBlocking {
        FakeHimalayas().use { fake ->
            val source = HimalayasSource(fake.base)
            val query = SourceQuery("android", null)
            fake.failure = HttpStatusCode.TooManyRequests to "120"
            assertEquals(Duration.ofSeconds(120), assertFailsWith<SourceRateLimited> { source.search(query, 1) }.retryAfter)
            fake.failure = HttpStatusCode.TooManyRequests to null
            assertNull(assertFailsWith<SourceRateLimited> { source.search(query, 1) }.retryAfter)
            fake.failure = HttpStatusCode.BadRequest to null
            assertFailsWith<SourceRejectedQuery> { source.search(query, 1) }
            fake.failure = HttpStatusCode.ServiceUnavailable to null
            assertFailsWith<SourceUnavailable> { source.search(query, 1) }
            fake.failure = null
            fake.rawBody = "not json"
            assertFailsWith<SourceUnavailable> { source.search(query, 1) }
            fake.rawBody = "{\"jobs\":[\"" + "x".repeat(5 * 1024 * 1024) + "\"]}"
            assertFailsWith<SourceUnavailable> { source.search(query, 1) }
        }
        val closed = HimalayasSource(java.net.URI("http://127.0.0.1:1"))
        assertFailsWith<SourceUnavailable> { closed.search(SourceQuery("android", null), 1) }
    }
}
