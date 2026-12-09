package jobs.agent.matching

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.sql.DataSource
import jobs.agent.ai.AiAccounts
import jobs.agent.ai.AiFailure
import jobs.agent.ai.AiSettingsView
import jobs.agent.ai.Charge
import jobs.agent.ai.Costs
import jobs.agent.ai.StopKind
import jobs.agent.ai.StructuredReply
import jobs.agent.ai.TokenUsage
import jobs.agent.discovery.ConnectorRegistry
import jobs.agent.discovery.DiscoveryRuns
import jobs.agent.discovery.DiscoveryService
import jobs.agent.discovery.DiscoveryTaskHandler
import jobs.agent.discovery.FilterReason
import jobs.agent.discovery.InboxService
import jobs.agent.discovery.JobPage
import jobs.agent.discovery.RateLimiter
import jobs.agent.discovery.Salary
import jobs.agent.discovery.SalaryPeriod
import jobs.agent.discovery.discoveryRoutes
import jobs.agent.http.apiV1
import jobs.agent.identity.GoogleFixture
import jobs.agent.identity.Session
import jobs.agent.identity.SignInPolicy
import jobs.agent.identity.identityRoutes
import jobs.agent.infrastructure.PostgresAccounts
import jobs.agent.infrastructure.PostgresApiKeyVault
import jobs.agent.infrastructure.PostgresDiscoveryStore
import jobs.agent.infrastructure.PostgresMatchingStore
import jobs.agent.infrastructure.PostgresTaskQueue
import jobs.agent.tasks.ClaimedTask
import jobs.agent.tasks.TaskOutcome
import jobs.agent.tasks.TaskStatus
import jobs.agent.tasks.Worker
import jobs.agent.testing.MutableClock
import jobs.agent.testing.ScriptedProvider
import jobs.agent.testing.sourceJob
import jobs.agent.testing.testSecretBox
import jobs.agent.testing.withDatabase
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** AI matching over HTTP with PostgreSQL and a scripted provider. No call leaves the machine and nothing is billed. */
class MatchingIntegrationTest {
    private val now = Instant.now()
    private val aliceKey = "sk-ant-test-alice-key-0000-abcd"
    private val profile = MatchingProfile(
        listOf(Criterion("Kotlin", Criterion.MUST_HAVE), Criterion("Fully remote", Criterion.NICE_TO_HAVE)),
        SalaryExpectation(80000.0, "USD", "annual"),
    )

    private val kotlinRemote = sourceJob("kotlin-remote", "Kotlin Engineer",
        "We use Kotlin daily. The team is fully remote. Pay: USD 120,000 - 140,000 per year.", published = now.minusSeconds(600))
    private val javaOnly = sourceJob("java-only", "Java Developer", "Java only, no Kotlin here.", published = now.minusSeconds(1200))
    private val berlin = sourceJob("android-berlin", "Android Developer", "Kotlin and Compose. Office in Berlin, no remote work.",
        salary = Salary(BigDecimal(70000), BigDecimal(90000), "USD", SalaryPeriod.Annual), published = now.minusSeconds(300))
    private val declined = sourceJob("declined", "Flutter Developer", "Dart and Flutter.", published = now.minusSeconds(2400))

    private class Harness(
        val db: DataSource,
        val provider: ScriptedProvider,
        val store: PostgresDiscoveryStore,
        val matching: PostgresMatchingStore,
        val vault: PostgresApiKeyVault,
        val inbox: InboxService,
        val queue: PostgresTaskQueue,
        val service: MatchingService,
        val runs: MatchingRuns,
        val worker: Worker,
        val clock: MutableClock,
    )

    private lateinit var signIn: suspend (String) -> String

    private fun harness(test: suspend ApplicationTestBuilder.(Harness) -> Unit) = withDatabase { db ->
        val google = GoogleFixture()
        val accounts = PostgresAccounts(db)
        val store = PostgresDiscoveryStore(db)
        val matching = PostgresMatchingStore(db)
        val vault = PostgresApiKeyVault(db, testSecretBox())
        val registry = ConnectorRegistry(emptyList())
        val inbox = InboxService(store, store, store, registry) { matching.matchingProfile(it).takeUnless { p -> p.isEmpty }?.contextKey() }
        val queue = PostgresTaskQueue(db)
        val clock = MutableClock()
        val provider = ScriptedProvider(::scripted)
        val service = MatchingService(matching, matching, vault, matching, matching, listOf(provider), clock,
            refreshInbox = { inbox.refresh(it, inbox.context(it)) })
        val runs = MatchingRuns(queue, service::readiness)
        val worker = Worker(queue, mapOf(MatchingRuns.KIND to MatchingTaskHandler(service, clock)), "matching-worker")
        testApplication {
            application {
                apiV1 {
                    identityRoutes(google.verifier, accounts, SignInPolicy.Open)
                    discoveryRoutes(accounts, store, inbox, DiscoveryRuns(queue, store))
                    matchingRoutes(accounts, matching, AiAccounts(matching, vault, matching, clock), runs)
                }
            }
            signIn = { subject -> client.signIn(google.token(subject)) }
            test(Harness(db, provider, store, matching, vault, inbox, queue, service, runs, worker, clock))
        }
    }

    /** Answers by job title, the way a model would, with fixed usage. */
    private fun scripted(request: jobs.agent.ai.StructuredRequest): StructuredReply {
        val subject = request.subject
        fun reply(c1: String, e1: String, c2: String, e2: String, salary: String = NO_SALARY) = StructuredReply(
            """{"criteria":[{"id":"c1","verdict":"$c1","evidence":"$e1"},{"id":"c2","verdict":"$c2","evidence":"$e2"}],"salary":$salary}""",
            StopKind.Completed, USAGE, "claude-opus-5-5",
        )
        return when {
            "Kotlin Engineer" in subject -> reply("met", "We use Kotlin daily", "met", "The team is fully remote",
                """{"found":true,"min":120000,"max":140000,"currency":"USD","period":"annual","evidence":"USD 120,000 - 140,000 per year"}""")
            "Java Developer" in subject -> reply("not_met", "Java only, no Kotlin here", "unknown", "")
            // The remote quote is invented, so that verdict must become unknown.
            "Android Developer" in subject -> reply("met", "Kotlin and Compose", "not_met", "Hybrid in Munich")
            else -> StructuredReply(null, StopKind.Refused, USAGE, "claude-opus-5-5")
        }
    }

    private fun Harness.seed(userId: UUID, vararg jobs: jobs.agent.discovery.SourceJob) {
        val ids = jobs.map { store.upsert(it).id }
        inbox.evaluate(userId, ids, inbox.context(userId))
    }

    @Test
    fun matchingRanksFiltersAndCitesWithinEachUsersBudget() = harness { h ->
        val alice = signIn("alice")
        val bob = signIn("bob")
        val aliceId = h.db.userId("alice")
        val bobId = h.db.userId("bob")
        h.seed(aliceId, kotlinRemote, javaOnly, berlin, declined)
        h.seed(bobId, kotlinRemote)

        assertEquals("matching_profile_empty", client.problem(alice))
        client.putJson(alice, "/v1/me/matching-profile", Json.encodeToString(profile)).also { assertEquals(HttpStatusCode.OK, it.status) }
        assertEquals("ai_not_configured", client.problem(alice))
        val limited = client.putJson(alice, "/v1/me/ai-settings", """{"provider":"anthropic","model":"claude-opus-5-5","monthlyLimitUsd":5}""")
        assertEquals(5.0, Json.decodeFromString<AiSettingsView>(limited.bodyAsText()).monthlyLimitUsd)
        assertEquals("key_missing", client.problem(alice))
        assertEquals(HttpStatusCode.BadRequest, client.putJson(alice, "/v1/me/ai-key", """{"provider":"anthropic","apiKey":"not-a-key"}""").status)
        val stored = client.putJson(alice, "/v1/me/ai-key", """{"provider":"anthropic","apiKey":"$aliceKey"}""")
        assertEquals(HttpStatusCode.OK, stored.status)
        assertFalse(aliceKey in stored.bodyAsText(), "The key is never returned")
        assertEquals("active" to "abcd", Json.decodeFromString<AiSettingsView>(stored.bodyAsText()).key.let { it.status to it.hint })
        assertFalse(h.db.bytes("SELECT ciphertext FROM api_credential").toString(Charsets.ISO_8859_1).contains("sk-ant"))

        // Bob sees none of Alice's settings, key or spend, and cannot run with her key.
        val bobView = client.settings(bob)
        assertEquals("missing", bobView.key.status)
        assertNull(bobView.monthlyLimitUsd)
        assertEquals("matching_profile_empty", client.problem(bob))
        h.db.execute("INSERT INTO api_credential (user_id, provider, ciphertext, nonce, master_key_id, hint) " +
            "SELECT '$bobId', provider, ciphertext, nonce, master_key_id, hint FROM api_credential WHERE user_id = '$aliceId'")
        assertNull(h.vault.reveal(bobId, "anthropic"), "A copied ciphertext does not open for another user")
        assertEquals(aliceKey, h.vault.reveal(aliceId, "anthropic")?.value)

        val queued = client.post("/v1/me/matching-runs") { bearerAuth(alice) }
        assertEquals(HttpStatusCode.Accepted, queued.status)
        assertTrue(h.worker.runOnce())
        val run = client.latestRun(alice)
        assertEquals("succeeded" to "on_demand", run.status to run.trigger)
        assertEquals(MatchingSummary(assessed = 3, notAssessable = 1, remaining = 0, budgetExhausted = false, costUsd = 0.032), run.summary)
        assertEquals(4, h.provider.calls.size)
        assertTrue(h.provider.calls.all { it.apiKey == aliceKey && it.request.model == "claude-opus-5-5" })
        assertTrue(h.provider.calls.all { "c1 [must_have]: Kotlin" in it.request.sharedContext })
        assertEquals(0, h.provider.openSessions, "The session is closed after the run")

        val inbox = client.jobs(alice, "inbox")
        assertEquals(listOf("kotlin-remote", "android-berlin", "declined"), inbox.slugs(), "Ranked by score, then unassessed")
        val top = inbox.items[0].match!!
        assertEquals("assessed" to 100, top.status to top.score)
        assertEquals(listOf("met", "met"), top.criteria.map { it.verdict })
        assertEquals("We use Kotlin daily", top.criteria[0].evidence)
        assertEquals("ai_extracted", top.salary!!.provenance)
        assertEquals("USD 120,000 - 140,000 per year", top.salary!!.evidence)
        assertNull(inbox.items[0].salary, "Listing fields stay as the source states them")
        assertTrue(inbox.items[0].reasons.none { it.code == FilterReason.SALARY_UNDISCLOSED }, "Extracted pay replaces the undisclosed note")
        assertTrue(inbox.items[2].reasons.any { it.code == FilterReason.SALARY_UNDISCLOSED }, "Without extracted pay the note stays")
        val second = inbox.items[1].match!!
        assertEquals(83, second.score, "Must-have 3 and listed salary 2 of 6 points")
        assertEquals(listOf("met", "unknown"), second.criteria.map { it.verdict }, "An invented quote becomes unknown")
        assertNull(second.salary)
        assertEquals("not_assessable" to null, inbox.items[2].match!!.let { it.status to it.score })
        assertEquals(listOf("android-berlin", "kotlin-remote", "declined"), client.jobs(alice, "inbox", sort = "recent").slugs())

        val filtered = client.jobs(alice, "filtered")
        assertEquals(listOf("java-only"), filtered.slugs())
        val blocking = filtered.items.single().reasons.single { it.blocking }
        assertEquals(FilterReason.MUST_HAVE_NOT_MET, blocking.code)
        assertEquals("\"Kotlin\" is not met. The posting says: \"Java only, no Kotlin here\"", blocking.detail)

        val bobJobs = client.jobs(bob, "inbox")
        assertEquals(listOf("kotlin-remote"), bobJobs.slugs())
        assertNull(bobJobs.items.single().match, "Assessments belong to one user")

        val usage = client.settings(alice).usage
        assertEquals(0.032, usage.spentUsd)
        assertEquals(0.0, usage.reservedUsd)
        assertEquals(4.968, usage.remainingUsd)
        assertEquals(4, usage.calls)
        assertEquals(0.0, client.settings(bob).usage.spentUsd)

        // Nothing current is assessed again, including the declined posting.
        client.post("/v1/me/matching-runs") { bearerAuth(alice) }
        h.worker.runOnce()
        assertEquals(MatchingSummary(0, 0, 0, false, 0.0), client.latestRun(alice).summary)
        assertEquals(4, h.provider.calls.size)

        // Changed criteria make every assessment stale. Stale assessments are hidden, not trusted.
        client.putJson(alice, "/v1/me/matching-profile", Json.encodeToString(profile.copy(salaryExpectation = null)))
        val stale = client.jobs(alice, "inbox")
        assertEquals(4, stale.items.size)
        assertTrue(stale.items.all { it.match == null })
        assertEquals(4, h.matching.pending(aliceId, profile.copy(salaryExpectation = null).contextKey()))

        // A run after discovery is queued for users who are ready, and never for those who are not.
        val discovery = DiscoveryService(ConnectorRegistry(emptyList()), h.store, h.store, h.store, h.store, h.inbox, NoLimiter, h.clock)
        val handler = DiscoveryTaskHandler(discovery, h.clock) { user -> h.runs.request(user, MatchingRuns.AFTER_DISCOVERY) }
        assertIs<TaskOutcome.Succeeded>(handler.run(ClaimedTask(1, DiscoveryRuns.KIND, aliceId, JsonObject(emptyMap()), 1, 4)))
        assertIs<TaskOutcome.Succeeded>(handler.run(ClaimedTask(2, DiscoveryRuns.KIND, bobId, JsonObject(emptyMap()), 1, 4)))
        assertEquals("queued" to "after_discovery", client.latestRun(alice).let { it.status to it.trigger })
        assertEquals(HttpStatusCode.NotFound, client.get("/v1/me/matching-runs/latest") { bearerAuth(bob) }.status)
    }

    @Test
    fun theMonthlyLimitHoldsUnderConcurrencyAndForAbandonedCalls() = harness { h ->
        signIn("carol")
        val carol = h.db.userId("carol")
        val charge = Charge("anthropic", "claude-opus-5-5", MatchingService.PURPOSE, null)
        assertNull(h.matching.reserve(carol, charge, 1, now), "No limit means no calls")
        h.matching.replace(carol, jobs.agent.ai.AiSettings("anthropic", "claude-opus-5-5", 1_000_000))

        val pool = Executors.newFixedThreadPool(8)
        val granted = try {
            (1..20).map { pool.submit(Callable { h.matching.reserve(carol, charge, 150_000, now) }) }.mapNotNull { it.get() }
        } finally {
            pool.shutdown()
        }
        assertEquals(6, granted.size, "Six reservations of 0.15 fit into 1.00")
        h.matching.settle(granted[0], TokenUsage(1000, 100, 0, 0), 6_000, "completed")
        h.matching.release(granted[1], "ratelimited")
        assertNotNull(h.matching.reserve(carol, charge, 150_000, now), "Settled and released amounts free their reservations")
        assertNotNull(h.matching.reserve(carol, charge, 244_000, now), "The limit may be reached exactly")
        assertNull(h.matching.reserve(carol, charge, 1, now))
        assertNotNull(h.matching.reserve(carol, charge, 1, now.plus(Duration.ofDays(40))), "A new calendar month starts empty")

        h.db.execute("UPDATE ai_spend SET created_at = now() - interval '2 hours' WHERE status = 'reserved'")
        assertEquals(7, h.matching.expireReservations(Duration.ofMinutes(30)))
        val usage = h.matching.usage(carol, now)
        assertEquals(0, usage.reservedMicros)
        assertEquals(1_000_000, usage.spentMicros, "Abandoned calls are charged at their maximum")
    }

    @Test
    fun providerFailuresDeferRetryOrStopWithoutOverspending() = harness { h ->
        val dave = signIn("dave")
        val daveId = h.db.userId("dave")
        h.seed(daveId, kotlinRemote, javaOnly)
        client.putJson(dave, "/v1/me/matching-profile", Json.encodeToString(profile))
        client.putJson(dave, "/v1/me/ai-key", """{"provider":"anthropic","apiKey":"sk-ant-test-dave-key-0000-wxyz"}""")

        // A limit smaller than one call's maximum cost stops before any call.
        client.putJson(dave, "/v1/me/ai-settings", """{"provider":"anthropic","model":"claude-opus-5-5","monthlyLimitUsd":0.05}""")
        client.post("/v1/me/matching-runs") { bearerAuth(dave) }
        h.worker.runOnce()
        assertEquals(MatchingSummary(0, 0, 2, true, 0.0), client.latestRun(dave).summary)
        assertEquals(0, h.provider.calls.size)

        client.putJson(dave, "/v1/me/ai-settings", """{"provider":"anthropic","model":"claude-opus-5-5","monthlyLimitUsd":10}""")
        h.provider.respond = { throw AiFailure.RateLimited(Duration.ofSeconds(90)) }
        client.post("/v1/me/matching-runs") { bearerAuth(dave) }
        h.worker.runOnce()
        assertEquals("queued", client.latestRun(dave).status, "A rate limit defers the run")
        assertTrue(h.db.instant("SELECT run_at FROM task WHERE kind = 'matching' AND status = 'pending'") > Instant.now().plusSeconds(80))
        assertEquals(1, h.db.count("SELECT count(*) FROM ai_spend WHERE status = 'released'"), "A rate-limited call is not charged")

        h.db.execute("UPDATE task SET run_at = now() WHERE status = 'pending'")
        h.provider.respond = { throw AiFailure.OutcomeUnknown("timeout") }
        h.worker.runOnce()
        assertEquals("queued", client.latestRun(dave).status, "An unknown outcome is retried later")
        val unknown = h.db.count("SELECT count(*) FROM ai_spend WHERE status = 'settled' AND outcome = 'unknown' AND cost_micros = reserved_micros")
        assertEquals(1, unknown, "A call that may have been billed is charged at its maximum")

        h.db.execute("UPDATE task SET run_at = now() WHERE status = 'pending'")
        h.provider.respond = { throw AiFailure.CredentialRejected("Key rejected") }
        h.worker.runOnce()
        assertEquals("failed" to "key_rejected", client.latestRun(dave).let { it.status to it.failure })
        assertEquals("rejected", client.settings(dave).key.status)
        assertEquals("key_rejected", client.problem(dave))
        assertEquals(0, h.db.count("SELECT count(*) FROM ai_spend WHERE status = 'reserved'"))

        // Storing the key again reactivates it. Deleting it stops matching and keeps the spend history.
        client.putJson(dave, "/v1/me/ai-key", """{"provider":"anthropic","apiKey":"sk-ant-test-dave-key-0001-wxyz"}""")
        assertEquals("active", client.settings(dave).key.status)
        h.provider.respond = { throw AiFailure.RequestRejected("Provider spend cap reached") }
        client.post("/v1/me/matching-runs") { bearerAuth(dave) }
        h.worker.runOnce()
        assertEquals("failed" to "provider_rejected", client.latestRun(dave).let { it.status to it.failure }, "Provider details stay internal")
        assertEquals("active", client.settings(dave).key.status, "Other rejections leave the key active")
        assertEquals(HttpStatusCode.OK, client.delete("/v1/me/ai-key") { bearerAuth(dave) }.status)
        assertEquals("key_missing", client.problem(dave))
        assertEquals(4, h.db.count("SELECT count(*) FROM ai_spend"))
        assertEquals(HttpStatusCode.BadRequest,
            client.putJson(dave, "/v1/me/ai-settings", """{"provider":"anthropic","model":"gpt-x","monthlyLimitUsd":1}""").status)
        assertEquals(HttpStatusCode.BadRequest,
            client.putJson(dave, "/v1/me/ai-settings", """{"provider":"anthropic","model":"claude-opus-5-5","monthlyLimitUsd":1000.01}""").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/me/jobs?sort=score") { bearerAuth(dave) }.status)
        val rankCursor = client.jobs(dave, "inbox", limit = 1).nextCursor!!
        assertEquals(HttpStatusCode.BadRequest, client.get("/v1/me/jobs?sort=recent&cursor=$rankCursor") { bearerAuth(dave) }.status,
            "A cursor is valid only with its sort")
    }

    @Test
    fun aRunStopsWhenTheKeyOrCriteriaChangeAndALateRejectionSparesANewKey() = harness { h ->
        val erin = signIn("erin")
        val erinId = h.db.userId("erin")
        h.seed(erinId, kotlinRemote, javaOnly, berlin)
        client.putJson(erin, "/v1/me/matching-profile", Json.encodeToString(profile))
        client.putJson(erin, "/v1/me/ai-settings", """{"provider":"anthropic","model":"claude-opus-5-5","monthlyLimitUsd":10}""")
        client.putJson(erin, "/v1/me/ai-key", """{"provider":"anthropic","apiKey":"sk-ant-test-erin-key-0000-aaaa"}""")

        // Removing the key during a call stops the run before the next call.
        h.provider.respond = { request -> h.vault.delete(erinId, "anthropic"); scripted(request) }
        client.post("/v1/me/matching-runs") { bearerAuth(erin) }
        h.worker.runOnce()
        assertEquals(1, h.provider.calls.size)
        assertEquals(MatchingSummary(assessed = 1, notAssessable = 0, remaining = 2, budgetExhausted = false, costUsd = 0.008),
            client.latestRun(erin).summary)

        // Changing the criteria during a call stops the run too. Nothing is current for the new criteria yet.
        client.putJson(erin, "/v1/me/ai-key", """{"provider":"anthropic","apiKey":"sk-ant-test-erin-key-0001-bbbb"}""")
        val narrowed = profile.copy(salaryExpectation = null)
        h.provider.respond = { request -> h.matching.replace(erinId, narrowed); scripted(request) }
        client.post("/v1/me/matching-runs") { bearerAuth(erin) }
        h.worker.runOnce()
        assertEquals(2, h.provider.calls.size)
        assertEquals(3, h.matching.pending(erinId, narrowed.contextKey()))

        // A 401 for a key that was replaced while the call ran rejects only the old key.
        h.provider.respond = {
            h.vault.store(erinId, "anthropic", "sk-ant-test-erin-key-0002-cccc")
            throw AiFailure.CredentialRejected("Key rejected")
        }
        client.post("/v1/me/matching-runs") { bearerAuth(erin) }
        h.worker.runOnce()
        assertEquals("failed" to "key_rejected", client.latestRun(erin).let { it.status to it.failure })
        assertEquals("active" to "cccc", client.settings(erin).key.let { it.status to it.hint })
        assertEquals("sk-ant-test-erin-key-0002-cccc", h.vault.reveal(erinId, "anthropic")?.value)
        assertEquals(0, h.db.count("SELECT count(*) FROM ai_spend WHERE status = 'reserved'"))
    }

    private object NoLimiter : RateLimiter {
        override suspend fun acquire(key: String, interval: Duration, maxWait: Duration) = Unit
        override fun pause(key: String, duration: Duration) = Unit
    }

    private suspend fun HttpClient.signIn(idToken: String): String {
        val response = post("/v1/sessions/google") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("idToken", idToken) }.toString())
        }
        assertEquals(HttpStatusCode.Created, response.status)
        return Json.decodeFromString<Session>(response.bodyAsText()).accessToken
    }

    private suspend fun HttpClient.putJson(token: String, path: String, body: String) = put(path) {
        bearerAuth(token)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.settings(token: String): AiSettingsView {
        val response = get("/v1/me/ai-settings") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.decodeFromString(response.bodyAsText())
    }

    private suspend fun HttpClient.problem(token: String): String {
        val response = post("/v1/me/matching-runs") { bearerAuth(token) }
        assertEquals(HttpStatusCode.Conflict, response.status)
        return Json.decodeFromString<Problem>(response.bodyAsText()).code
    }

    private suspend fun HttpClient.latestRun(token: String): MatchingRun {
        val response = get("/v1/me/matching-runs/latest") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.decodeFromString(response.bodyAsText())
    }

    private suspend fun HttpClient.jobs(token: String, view: String, sort: String = "rank", limit: Int = 50): JobPage {
        val response = get("/v1/me/jobs") {
            bearerAuth(token)
            parameter("view", view)
            parameter("sort", sort)
            parameter("limit", limit)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.decodeFromString(response.bodyAsText())
    }

    private fun JobPage.slugs() = items.map { it.source.url.substringAfterLast('/') }

    private fun DataSource.count(sql: String): Int = connection.use { c -> c.createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getInt(1) } } }

    private fun DataSource.bytes(sql: String): ByteArray = connection.use { c -> c.createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getBytes(1) } } }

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

    private companion object {
        /** 1000 input and 200 output tokens cost 0.008 USD on claude-opus-5-5. */
        val USAGE = TokenUsage(input = 1000, output = 200, cacheRead = 0, cacheWrite = 0)
        const val NO_SALARY = """{"found":false,"min":0,"max":0,"currency":"","period":"annual","evidence":""}"""
    }
}
