package jobs.agent.discovery

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import jobs.agent.connectors.himalayas.HimalayasSource
import jobs.agent.http.apiV1
import jobs.agent.identity.GoogleFixture
import jobs.agent.identity.Profile
import jobs.agent.identity.Session
import jobs.agent.identity.SignInPolicy
import jobs.agent.identity.identityRoutes
import jobs.agent.infrastructure.PostgresAccounts
import jobs.agent.infrastructure.PostgresDiscoveryStore
import jobs.agent.infrastructure.PostgresTaskQueue
import jobs.agent.infrastructure.RedisRateLimiter
import jobs.agent.tasks.Worker
import jobs.agent.testing.FakeHimalayas
import jobs.agent.testing.MutableClock
import jobs.agent.testing.himalayasJob
import jobs.agent.testing.withDatabase
import jobs.agent.testing.withRedis
import kotlin.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import redis.clients.jedis.JedisPooled

class DiscoveryIntegrationTest {
    private val now = Instant.now()
    private val a1 = himalayasJob("android-dev", published = now.minusSeconds(3600))
    private val a2 = himalayasJob("payments-android", company = "PayFin", companySlug = "payfin",
        categories = listOf("Android", "Fintech"), published = now.minusSeconds(7200))
    private val a3 = himalayasJob("us-only", company = "Statesia", companySlug = "statesia",
        locations = listOf("United States"), published = now.minusSeconds(3 * 3600))
    private val a4 = himalayasJob("android-dev-repost", published = now.minusSeconds(4 * 3600))
    private val a5 = himalayasJob("europe-only", company = "Euro Apps", companySlug = "euro-apps", locations = listOf("Europe"),
        minSalary = null, maxSalary = null, published = now.minusSeconds(5 * 3600))
    private val d1 = himalayasJob("designer", title = "Product Designer", company = "Studio", companySlug = "studio",
        locations = listOf("Germany"), published = now.minusSeconds(5400))

    private class Harness(val db: DataSource, val fake: FakeHimalayas, val clock: MutableClock, val store: PostgresDiscoveryStore, val worker: Worker)

    private fun harness(test: suspend ApplicationTestBuilder.(Harness) -> Unit) = withDatabase { db ->
        withRedis { redisPort ->
            FakeHimalayas().use { fake ->
                val google = GoogleFixture()
                val accounts = PostgresAccounts(db)
                val store = PostgresDiscoveryStore(db)
                val queue = PostgresTaskQueue(db)
                val clock = MutableClock()
                val registry = ConnectorRegistry(listOf(HimalayasSource(fake.base, requestInterval = Duration.ofMillis(5))))
                val inbox = InboxService(store, store, store, registry)
                val limiter = RedisRateLimiter(JedisPooled("127.0.0.1", redisPort))
                val service = DiscoveryService(registry, store, store, store, store, inbox, limiter, clock)
                val worker = Worker(queue, mapOf(DiscoveryRuns.KIND to DiscoveryTaskHandler(service, clock)), "test-worker")
                testApplication {
                    application {
                        apiV1 {
                            identityRoutes(google.verifier, accounts, SignInPolicy.Open)
                            discoveryRoutes(accounts, store, inbox, DiscoveryRuns(queue, store))
                        }
                    }
                    signIn = { subject -> client.signIn(google.token(subject)) }
                    test(Harness(db, fake, clock, store, worker))
                }
            }
        }
    }

    private lateinit var signIn: suspend (String) -> String

    @Test
    fun discoveryIsIncrementalDeduplicatedFilteredAndScopedToEachUser() = harness { h ->
        h.fake.results["android|RS"] = listOf(listOf(a1, a2, a3, a4), listOf(a5))
        h.fake.results["designer|DE"] = listOf(listOf(d1, a1))
        val alice = signIn("alice")
        val bob = signIn("bob")
        client.saveProfile(alice, Profile("Alice", "Android developer", "RS"))
        client.saveProfile(bob, Profile("Bob", "Designer", "DE"))

        assertEquals(HttpStatusCode.Conflict, client.post("/v1/me/discovery-runs") { bearerAuth(alice) }.status)
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/me/discovery-runs/latest") { bearerAuth(alice) }.status)
        client.savePreferences(alice, SearchPreferences(listOf("android"), listOf("fintech")))
        client.savePreferences(bob, SearchPreferences(listOf("designer"), emptyList()))

        val queued = client.requestRun(alice)
        assertEquals("queued" to "on_demand", queued.status to queued.trigger)
        assertEquals(queued.requestedAt, client.requestRun(alice).requestedAt, "An active run is reused")
        assertTrue(h.worker.runOnce())
        assertFalse(h.worker.runOnce())
        val done = client.latestRun(alice)
        assertEquals("succeeded", done.status)
        assertEquals(DiscoverySummary(fetched = 5, newJobs = 5, inbox = 2, filtered = 3), done.summary)
        assertEquals(listOf(1, 2, 3), h.fake.requests.map { it.page })
        assertTrue(h.fake.requests.all { it.q == "android" && it.country == "RS" && it.sort == "recent" })

        client.requestRun(bob)
        h.worker.runOnce()
        assertEquals(DiscoverySummary(fetched = 2, newJobs = 2, inbox = 2, filtered = 0), client.latestRun(bob).summary)
        assertEquals(6, h.db.count("SELECT count(*) FROM job_posting"), "A posting found by both users is stored once")

        val aliceInbox = client.jobs(alice, "inbox")
        assertEquals(listOf("android-dev", "europe-only"), aliceInbox.slugs())
        val card = aliceInbox.items.first()
        assertEquals("https://himalayas.app/companies/acme-apps/jobs/android-dev?utm_source=api", card.applicationUrl)
        assertEquals(SourceAttribution("Himalayas", "https://himalayas.app/companies/acme-apps/jobs/android-dev"), card.source)
        assertEquals(SalaryDto(70000.0, 90000.0, "USD", "annual", "listing"), card.salary)
        assertEquals(emptyList(), card.reasons)
        assertEquals(listOf(FilterReason.LOCATION_UNKNOWN to false, FilterReason.SALARY_UNDISCLOSED to false),
            aliceInbox.items.last().reasons.map { it.code to it.blocking })
        val aliceFiltered = client.jobs(alice, "filtered")
        assertEquals(listOf("payments-android", "us-only", "android-dev-repost"), aliceFiltered.slugs())
        assertEquals(listOf(FilterReason.EXCLUDED_TERM, FilterReason.LOCATION_NOT_ELIGIBLE, FilterReason.DUPLICATE),
            aliceFiltered.items.map { it.reasons.single { r -> r.blocking }.code })

        assertEquals(listOf("android-dev", "designer"), client.jobs(bob, "inbox").slugs())
        assertEquals(emptyList(), client.jobs(bob, "filtered").slugs())
        val aliceId = h.db.userId("alice")
        val selector = client.get("/v1/me/jobs?view=filtered&userId=$aliceId") { bearerAuth(bob) }
        assertEquals(emptyList(), Json.decodeFromString<JobPage>(selector.bodyAsText()).slugs(), "No user selector is honored")

        // A rerun inside the source cache window makes no request.
        client.requestRun(alice)
        h.worker.runOnce()
        assertEquals(5, h.fake.requests.size)
        assertEquals(DiscoverySummary(0, 0, 2, 3), client.latestRun(alice).summary)

        // After the window, discovery stops at the newest known posting.
        h.clock.advance(Duration.ofHours(2))
        val a6 = himalayasJob("new-android", company = "Fresh", companySlug = "fresh", published = now.minusSeconds(600))
        h.fake.results["android|RS"] = listOf(listOf(a6, a1, a2, a3, a4), listOf(a5))
        h.fake.requests.clear()
        client.requestRun(alice)
        h.worker.runOnce()
        assertEquals(listOf(1, 2), h.fake.requests.map { it.page })
        assertEquals(DiscoverySummary(fetched = 6, newJobs = 1, inbox = 3, filtered = 3), client.latestRun(alice).summary)
        h.clock.advance(Duration.ofHours(2))
        h.fake.requests.clear()
        client.requestRun(alice)
        h.worker.runOnce()
        assertEquals(listOf(1), h.fake.requests.map { it.page })
    }

    @Test
    fun preferenceProfileExpiryAndDuplicateChangesReclassifyExistingEntries() = harness { h ->
        h.fake.results["android|RS"] = listOf(listOf(a1, a2, a3, a4, a5))
        val alice = signIn("alice")
        client.saveProfile(alice, Profile(null, null, "RS"))
        client.savePreferences(alice, SearchPreferences(listOf("android"), listOf("fintech")))
        client.requestRun(alice)
        h.worker.runOnce()
        assertEquals(listOf("payments-android", "us-only", "android-dev-repost"), client.jobs(alice, "filtered").slugs())

        client.savePreferences(alice, SearchPreferences(listOf("android"), emptyList()))
        assertEquals(listOf("us-only", "android-dev-repost"), client.jobs(alice, "filtered").slugs())
        client.saveProfile(alice, Profile(null, null, "US"))
        assertEquals(listOf("android-dev-repost"), client.jobs(alice, "filtered").slugs())
        assertEquals(listOf("android-dev", "payments-android", "us-only", "europe-only"), client.jobs(alice, "inbox").slugs())

        h.db.execute("UPDATE job_posting SET expires_at = now() - interval '1 second' WHERE source_job_id LIKE '%/europe-only'")
        assertFalse("europe-only" in client.jobs(alice, "inbox").slugs(), "Expired postings disappear immediately")
        h.db.execute("UPDATE job_posting SET expires_at = now() - interval '1 second' WHERE source_job_id LIKE '%/android-dev'")
        val maintenance = DiscoveryMaintenance(h.store, h.store, Duration.ofHours(1))
        maintenance.tick()
        assertEquals(3, h.db.count("SELECT count(*) FROM job_posting"))
        assertEquals(3, h.db.count("SELECT count(*) FROM inbox_entry"))
        assertEquals(listOf("payments-android", "us-only", "android-dev-repost"), client.jobs(alice, "inbox").slugs(),
            "The repost becomes canonical once the original is removed")
        assertEquals(emptyList(), client.jobs(alice, "filtered").slugs())
    }

    @Test
    fun schedulingPaginationValidationAndRateLimits() = harness { h ->
        h.fake.results["android|RS"] = listOf(listOf(a1, a2, a3, a4, a5))
        val alice = signIn("alice")
        val bob = signIn("bob")
        val carol = signIn("carol")
        client.saveProfile(alice, Profile(null, null, "RS"))
        client.savePreferences(alice, SearchPreferences(listOf("android"), emptyList()))
        client.savePreferences(bob, SearchPreferences(listOf("designer"), emptyList()))

        val invalid = listOf(
            """{"searchTerms":["a","b","c","d","e","f"],"excludedTerms":[]}""",
            """{"searchTerms":["Android","android"],"excludedTerms":[]}""",
            """{"searchTerms":[" android"],"excludedTerms":[]}""",
            """{"searchTerms":["x"],"excludedTerms":[]}""",
            """{"searchTerms":["--"],"excludedTerms":[]}""",
            """{"searchTerms":[],"excludedTerms":[],"userId":"x"}""",
            """{"searchTerms":[]}""",
        )
        for (body in invalid) {
            val response = client.put("/v1/me/search-preferences") { bearerAuth(carol); contentType(ContentType.Application.Json); setBody(body) }
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
        }
        assertEquals(SearchPreferences.EMPTY, Json.decodeFromString(client.get("/v1/me/search-preferences") { bearerAuth(carol) }.bodyAsText()))
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/me/jobs").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/me/discovery-runs").status)

        val maintenance = DiscoveryMaintenance(h.store, h.store, Duration.ofHours(1))
        assertEquals(2, maintenance.tick(), "Users with search terms are scheduled")
        assertEquals(0, maintenance.tick())
        assertEquals("queued" to "scheduled", client.latestRun(alice).let { it.status to it.trigger })
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/me/discovery-runs/latest") { bearerAuth(carol) }.status)
        while (h.worker.runOnce()) Unit
        assertEquals(0, DiscoveryMaintenance(h.store, h.store, Duration.ofHours(1)).tick(), "Recent runs are not repeated")

        val seen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val page = client.jobs(alice, "inbox", limit = 1, cursor = cursor)
            assertTrue(page.items.size <= 1)
            seen += page.slugs()
            cursor = page.nextCursor
        } while (cursor != null)
        assertEquals(client.jobs(alice, "inbox").slugs(), seen)
        for (query in listOf("view=all", "limit=0", "limit=51", "cursor=bm90LWEta2V5", "cursor=%21%21")) {
            assertEquals(HttpStatusCode.BadRequest, client.get("/v1/me/jobs?$query") { bearerAuth(alice) }.status, query)
        }

        h.clock.advance(Duration.ofHours(2))
        h.fake.requests.clear()
        h.fake.failure = HttpStatusCode.TooManyRequests to "120"
        client.requestRun(alice)
        h.worker.runOnce()
        assertEquals(1, h.fake.requests.size)
        assertEquals("queued", client.latestRun(alice).status, "Rate-limited runs are retried later")
        val retryAt = h.db.instant("SELECT run_at FROM task WHERE status = 'pending'")
        assertTrue(retryAt >= h.clock.instant().plusSeconds(119))
        h.db.execute("UPDATE task SET run_at = now() WHERE status = 'pending'")
        h.worker.runOnce()
        assertEquals(1, h.fake.requests.size, "Every worker honors the shared pause")
    }

    private suspend fun HttpClient.signIn(idToken: String): String {
        val response = post("/v1/sessions/google") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("idToken", idToken) }.toString())
        }
        assertEquals(HttpStatusCode.Created, response.status)
        return Json.decodeFromString<Session>(response.bodyAsText()).accessToken
    }

    private suspend fun HttpClient.saveProfile(token: String, profile: Profile) {
        val response = put("/v1/me/profile") { bearerAuth(token); contentType(ContentType.Application.Json); setBody(Json.encodeToString(profile)) }
        assertEquals(HttpStatusCode.OK, response.status)
    }

    private suspend fun HttpClient.savePreferences(token: String, preferences: SearchPreferences) {
        val response = put("/v1/me/search-preferences") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(Json.encodeToString(preferences))
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(preferences, Json.decodeFromString(response.bodyAsText()))
    }

    private suspend fun HttpClient.requestRun(token: String): DiscoveryRun {
        val response = post("/v1/me/discovery-runs") { bearerAuth(token) }
        assertEquals(HttpStatusCode.Accepted, response.status)
        return Json.decodeFromString(response.bodyAsText())
    }

    private suspend fun HttpClient.latestRun(token: String): DiscoveryRun {
        val response = get("/v1/me/discovery-runs/latest") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.decodeFromString(response.bodyAsText())
    }

    private suspend fun HttpClient.jobs(token: String, view: String, limit: Int = 50, cursor: String? = null): JobPage {
        val response = get("/v1/me/jobs") {
            bearerAuth(token)
            parameter("view", view)
            parameter("limit", limit)
            cursor?.let { parameter("cursor", it) }
        }
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.decodeFromString(response.bodyAsText())
    }

    private fun JobPage.slugs() = items.map { it.source.url.substringAfterLast('/') }

    private fun DataSource.count(sql: String): Int = connection.use { c -> c.createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getInt(1) } } }

    private fun DataSource.instant(sql: String): Instant =
        connection.use { c -> c.createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getTimestamp(1).toInstant() } } }

    private fun DataSource.execute(sql: String) {
        connection.use { c -> c.createStatement().use { it.executeUpdate(sql) } }
    }

    private fun DataSource.userId(subject: String): UUID = connection.use { c ->
        c.prepareStatement("SELECT id FROM app_user WHERE identity_subject = ?").use { s ->
            s.setString(1, subject)
            s.executeQuery().use { it.next(); it.getObject(1, UUID::class.java) }
        }
    }
}
