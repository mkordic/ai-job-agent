package jobs.agent.opportunities

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.sql.DataSource
import jobs.agent.connectors.himalayas.HimalayasSource
import jobs.agent.discovery.ConnectorRegistry
import jobs.agent.discovery.DiscoveryMaintenance
import jobs.agent.discovery.DiscoveryRuns
import jobs.agent.discovery.InboxService
import jobs.agent.discovery.JobCard
import jobs.agent.discovery.JobOpportunity
import jobs.agent.discovery.JobPage
import jobs.agent.discovery.SourceAttribution
import jobs.agent.discovery.SourceJob
import jobs.agent.discovery.discoveryRoutes
import jobs.agent.http.apiV1
import jobs.agent.identity.GoogleFixture
import jobs.agent.identity.Session
import jobs.agent.identity.SignInPolicy
import jobs.agent.identity.identityRoutes
import jobs.agent.infrastructure.PostgresAccounts
import jobs.agent.infrastructure.PostgresDiscoveryStore
import jobs.agent.infrastructure.PostgresMatchingStore
import jobs.agent.infrastructure.PostgresOpportunityStore
import jobs.agent.infrastructure.PostgresTaskQueue
import jobs.agent.testing.sourceJob
import jobs.agent.testing.withDatabase
import kotlin.test.*
import kotlinx.serialization.json.Json

class OpportunityIntegrationTest {
    private val now = Instant.now()
    private val kotlin = sourceJob("kotlin", "Kotlin Engineer", "We use Kotlin daily.", published = now.minusSeconds(100))
    private val android = sourceJob("android", "Android Developer", "Kotlin and Compose.", published = now.minusSeconds(200))
    private val backend = sourceJob("backend", "Backend Developer", "Ktor services.", published = now.minusSeconds(300))
    private val us = sourceJob("us", "Mobile Lead", "Lead the team.", published = now.minusSeconds(400), locations = listOf("United States"))

    private class Harness(val db: DataSource, val discovery: PostgresDiscoveryStore, val inbox: InboxService, val store: PostgresOpportunityStore) {
        /** Stores the postings and classifies them for one user, as a discovery run does. */
        fun seed(user: UUID, vararg jobs: SourceJob): List<String> {
            val ids = jobs.map { discovery.upsert(it).id }
            inbox.evaluate(user, ids, inbox.context(user))
            return ids.map { it.toString() }
        }
    }

    private lateinit var signIn: suspend (String) -> String

    private fun harness(test: suspend ApplicationTestBuilder.(Harness) -> Unit) = withDatabase { db ->
        val google = GoogleFixture()
        val accounts = PostgresAccounts(db)
        val discovery = PostgresDiscoveryStore(db)
        val registry = ConnectorRegistry(listOf(HimalayasSource()))
        val inbox = InboxService(discovery, discovery, discovery, registry)
        val store = PostgresOpportunityStore(db)
        testApplication {
            application {
                apiV1 {
                    identityRoutes(google.verifier, accounts, SignInPolicy.Open)
                    discoveryRoutes(accounts, discovery, inbox, DiscoveryRuns(PostgresTaskQueue(db), discovery))
                    opportunityRoutes(accounts, OpportunityService(store, registry))
                }
            }
            signIn = { subject -> client.signIn(google.token(subject)) }
            test(Harness(db, discovery, inbox, store))
        }
    }

    @Test
    fun aUserDecidesChangesAndUndoesWithADatedHistory() = harness { h ->
        val alice = signIn("alice")
        val (kotlinId) = h.seed(h.db.userId("alice"), kotlin, android)
        assertNull(client.jobs(alice).card("Kotlin Engineer").opportunity)

        val created = client.track(alice, """{"jobId":"$kotlinId","decision":"saved"}""")
        assertEquals(HttpStatusCode.Created, created.status)
        val saved = created.opportunity()
        assertEquals("Kotlin Engineer" to "Acme Apps", saved.title to saved.companyName)
        assertEquals(SourceAttribution("Himalayas", "https://himalayas.app/companies/acme/jobs/kotlin"), saved.source)
        assertEquals("saved" to "none", saved.decision to saved.applicationStatus)
        assertEquals("https://himalayas.app/companies/acme/jobs/kotlin?utm_source=api", saved.listing?.applicationUrl,
            "The source's application link is passed on unchanged")
        assertEquals(JobOpportunity(saved.id, "saved", "none"), client.jobs(alice).card("Kotlin Engineer").opportunity)

        // The same job is changed, not recorded twice, whichever route the client uses.
        val again = client.track(alice, """{"jobId":"$kotlinId","decision":"shortlisted","applicationStatus":"applied"}""")
        assertEquals(HttpStatusCode.OK, again.status)
        assertEquals(saved.id, again.opportunity().id)
        assertEquals(1, h.db.count("SELECT count(*) FROM opportunity"))
        assertEquals("shortlisted" to "interview",
            client.change(alice, saved.id, """{"applicationStatus":"interview"}""").opportunity().let { it.decision to it.applicationStatus },
            "An omitted field keeps its value")

        val before = client.change(alice, saved.id, """{"applicationStatus":"offer"}""").opportunity()
        val repeated = client.change(alice, saved.id, """{"applicationStatus":"offer"}""").opportunity()
        assertEquals(before, repeated, "Repeating a value changes nothing")
        client.change(alice, saved.id, """{"applicationStatus":"rejected","decision":"none"}""")

        val history = client.history(alice, saved.id)
        assertEquals(
            listOf("application_status" to "rejected", "decision" to "none", "application_status" to "offer",
                "application_status" to "interview", "application_status" to "applied", "decision" to "shortlisted", "decision" to "saved"),
            history.map { it.kind to it.value },
        )
        val times = history.map { Instant.parse(it.recordedAt) }
        assertEquals(times.sortedDescending(), times)
        assertTrue(times.all { it in now.minusSeconds(60)..Instant.now().plusSeconds(60) })

        assertEquals(listOf("Kotlin Engineer"), client.list(alice, "applications").titles())
        assertEquals(emptyList(), client.list(alice, "saved").titles())
        assertEquals(emptyList(), client.list(alice, "shortlisted").titles())

        // Undoing the last value leaves nothing to track, so the posting's snapshot is not kept either.
        assertEquals(HttpStatusCode.NoContent, client.change(alice, saved.id, """{"applicationStatus":"none"}""").status)
        assertEquals(0, h.db.count("SELECT (SELECT count(*) FROM opportunity) + (SELECT count(*) FROM opportunity_event)"))
        assertEquals(HttpStatusCode.NotFound, client.change(alice, saved.id, """{"decision":"saved"}""").status)
        assertNull(client.jobs(alice).card("Kotlin Engineer").opportunity)
    }

    @Test
    fun neitherUserCanSeeOrChangeTheOthersRecords() = harness { h ->
        val alice = signIn("alice")
        val bob = signIn("bob")
        val (sharedId, aliceOnlyId) = h.seed(h.db.userId("alice"), kotlin, android)
        h.seed(h.db.userId("bob"), kotlin)
        val hers = client.track(alice, """{"jobId":"$sharedId","decision":"shortlisted","applicationStatus":"applied"}""").opportunity()
        val his = client.track(bob, """{"jobId":"$sharedId","decision":"dismissed"}""").opportunity()
        assertNotEquals(hers.id, his.id, "One shared posting, one record per user")

        assertEquals(emptyList(), client.jobs(bob).items, "Bob's dismissal empties his own inbox")
        assertEquals(listOf("Kotlin Engineer", "Android Developer"), client.jobs(alice).items.map { it.title }, "Alice's inbox is unaffected")
        assertEquals(hers.id, client.jobs(alice).card("Kotlin Engineer").opportunity?.id)

        val views = listOf("saved", "shortlisted", "applications", "dismissed")
        assertEquals(setOf(hers.id), views.flatMap { client.list(alice, it).items }.mapTo(HashSet()) { it.id })
        assertEquals(setOf(his.id), views.flatMap { client.list(bob, it).items }.mapTo(HashSet()) { it.id })

        for ((token, foreign) in listOf(bob to hers.id, alice to his.id)) {
            assertEquals(HttpStatusCode.NotFound, client.change(token, foreign, """{"applicationStatus":"rejected"}""").status)
            assertEquals(HttpStatusCode.NotFound, client.change(token, foreign, """{"decision":"none","applicationStatus":"none"}""").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/v1/me/opportunities/$foreign/history") { bearerAuth(token) }.status)
        }
        assertEquals(hers, client.list(alice, "applications").items.single())
        assertEquals(his, client.list(bob, "dismissed").items.single())
        assertEquals(2, client.history(alice, hers.id).size)
        assertEquals(1, client.history(bob, his.id).size)

        // Bob's discovery never found this posting, so he can neither record it nor learn that it exists.
        val foreignJob = client.track(bob, """{"jobId":"$aliceOnlyId","decision":"saved"}""")
        val unknownJob = client.track(bob, """{"jobId":"${UUID.randomUUID()}","decision":"saved"}""")
        assertEquals(HttpStatusCode.NotFound to "", foreignJob.status to foreignJob.bodyAsText())
        assertEquals(unknownJob.status to unknownJob.bodyAsText(), foreignJob.status to foreignJob.bodyAsText())

        // No request can name another user.
        val aliceId = h.db.userId("alice")
        assertEquals(HttpStatusCode.BadRequest, client.track(bob, """{"jobId":"$sharedId","decision":"saved","userId":"$aliceId"}""").status)
        assertEquals(HttpStatusCode.BadRequest, client.change(bob, his.id, """{"decision":"saved","userId":"$aliceId"}""").status)
        val selector = client.get("/v1/me/opportunities?view=applications&userId=$aliceId") { bearerAuth(bob) }
        assertEquals(emptyList(), Json.decodeFromString<OpportunityPage>(selector.bodyAsText()).items)

        // Deleting an account removes only its own records.
        h.db.execute("DELETE FROM app_user WHERE id = '${h.db.userId("bob")}'")
        assertEquals(1, h.db.count("SELECT count(*) FROM opportunity"))
        assertEquals(2, h.db.count("SELECT count(*) FROM opportunity_event"))
        assertEquals(hers, client.list(alice, "applications").items.single())
    }

    @Test
    fun aDismissedJobLeavesTheInboxCostsNoAssessmentAndCanBeRestored() = harness { h ->
        val alice = signIn("alice")
        val aliceId = h.db.userId("alice")
        client.put("/v1/me/profile") {
            bearerAuth(alice); contentType(ContentType.Application.Json)
            setBody("""{"displayName":null,"targetRole":null,"countryCode":"RS"}""")
        }
        val (kotlinId, _, usId) = h.seed(aliceId, kotlin, android, us)
        val matching = PostgresMatchingStore(h.db)
        val context = ByteArray(32)
        assertEquals(listOf("Mobile Lead"), client.jobs(alice, "filtered").items.map { it.title })
        assertEquals(2 to 1, h.inbox.counts(aliceId).let { it.inbox to it.filtered })
        assertEquals(2, matching.pending(aliceId, context))

        val dismissed = client.track(alice, """{"jobId":"$kotlinId","decision":"dismissed"}""").opportunity()
        client.track(alice, """{"jobId":"$usId","decision":"dismissed"}""")
        for (sort in listOf("rank", "recent")) assertEquals(listOf("Android Developer"), client.jobs(alice, sort = sort).items.map { it.title })
        assertEquals(emptyList(), client.jobs(alice, "filtered").items)
        assertEquals(1 to 0, h.inbox.counts(aliceId).let { it.inbox to it.filtered })
        assertEquals(1, matching.pending(aliceId, context))
        assertEquals(listOf("Android Developer"), matching.candidates(aliceId, context, 20).map { it.posting.title })
        assertEquals(listOf("Mobile Lead", "Kotlin Engineer"), client.list(alice, "dismissed").titles(), "Last changed first")

        // Discovering the posting again does not bring a dismissed job back.
        h.seed(aliceId, kotlin)
        assertEquals(listOf("Android Developer"), client.jobs(alice).items.map { it.title })

        assertEquals(HttpStatusCode.NoContent, client.change(alice, dismissed.id, """{"decision":"none"}""").status)
        assertEquals(listOf("Kotlin Engineer", "Android Developer"), client.jobs(alice).items.map { it.title })
        assertEquals(2, matching.pending(aliceId, context))
    }

    @Test
    fun aRecordSurvivesThePurgeOfItsPosting() = harness { h ->
        val alice = signIn("alice")
        val aliceId = h.db.userId("alice")
        val (kotlinId, androidId) = h.seed(aliceId, kotlin, android, backend)
        val applied = client.track(alice, """{"jobId":"$kotlinId","decision":"saved","applicationStatus":"applied"}""").opportunity()
        assertNotNull(applied.listing)
        client.track(alice, """{"jobId":"$androidId","decision":"dismissed"}""")

        h.db.execute("UPDATE job_posting SET expires_at = now() - interval '1 second'")
        val expired = client.list(alice, "applications").items.single()
        assertEquals(applied.copy(listing = null), expired, "An expired posting offers no apply link even before the purge")
        DiscoveryMaintenance(h.discovery, h.discovery, Duration.ofHours(1)).tick()
        assertEquals(0, h.db.count("SELECT (SELECT count(*) FROM job_posting) + (SELECT count(*) FROM inbox_entry)"))

        assertEquals(expired, client.list(alice, "applications").items.single())
        assertEquals(listOf("applied", "saved"), client.history(alice, applied.id).map { it.value })
        val updated = client.change(alice, applied.id, """{"applicationStatus":"interview"}""")
        assertEquals(HttpStatusCode.OK, updated.status)
        assertEquals(listOf("interview", "applied", "saved"), client.history(alice, applied.id).map { it.value })
        assertEquals(HttpStatusCode.NotFound, client.track(alice, """{"jobId":"$kotlinId","decision":"shortlisted"}""").status,
            "The removed posting cannot be recorded anew")

        // Only this snapshot of the posting is kept: no description, excerpt, salary, location or application link.
        assertEquals(
            setOf("id", "user_id", "source", "source_job_id", "source_url", "title", "company_name", "published_at", "decision",
                "application_status", "created_at", "updated_at"),
            h.db.strings("SELECT column_name FROM information_schema.columns WHERE table_name = 'opportunity'").toSet(),
        )

        // A relisted posting gets a new catalog id. The user's earlier decisions still apply to it.
        val (relistedId) = h.seed(aliceId, kotlin, android)
        assertNotEquals(kotlinId, relistedId)
        val inbox = client.jobs(alice)
        assertEquals(listOf("Kotlin Engineer"), inbox.items.map { it.title }, "The dismissed job stays dismissed")
        assertEquals(JobOpportunity(applied.id, "saved", "interview"), inbox.items.single().opportunity)
        assertNotNull(client.list(alice, "saved").items.single().listing)
    }

    @Test
    fun concurrentRequestsShareOneRecordAndLoseNoChange() = harness { h ->
        signIn("alice")
        val aliceId = h.db.userId("alice")
        val jobId = UUID.fromString(h.seed(aliceId, kotlin).single())
        val changes = listOf(TrackingChange(Decision.Saved, null), TrackingChange(null, ApplicationStatus.Applied))
        val pool = Executors.newFixedThreadPool(8)
        val results = try {
            (1..16).map { i -> pool.submit(Callable { h.store.track(aliceId, jobId, changes[i % 2]) }) }.map { it.get() }
        } finally {
            pool.shutdown()
        }
        val stored = results.map { assertIs<ChangeResult.Stored>(it) }
        assertEquals(1, stored.count { it.created })
        assertEquals(1, stored.distinctBy { it.record.id }.size)
        val record = h.store.page(aliceId, OpportunityView.Applications, null, 10).single()
        assertEquals(Tracking(Decision.Saved, ApplicationStatus.Applied), record.tracking)
        assertEquals(2, h.store.history(aliceId, record.id, 10)?.size, "Each actual change is recorded once")
    }

    @Test
    fun listsArePagedAndInvalidRequestsAreRejected() = harness { h ->
        val alice = signIn("alice")
        val ids = h.seed(h.db.userId("alice"), kotlin, android, backend)
        for (id in ids) client.track(alice, """{"jobId":"$id","decision":"saved"}""")
        val seen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val page = client.list(alice, "saved", limit = 1, cursor = cursor)
            assertEquals(1, page.items.size)
            seen += page.titles()
            cursor = page.nextCursor
        } while (cursor != null)
        assertEquals(listOf("Backend Developer", "Android Developer", "Kotlin Engineer"), seen)

        val record = client.list(alice, "saved").items.first()
        val job = ids.first()
        val invalidNew = listOf(
            """{"decision":"saved"}""", """{"jobId":"$job"}""", """{"jobId":"$job","decision":"none"}""",
            """{"jobId":"$job","decision":"saved","applicationStatus":"none"}""", """{"jobId":"$job","decision":"Saved"}""",
            """{"jobId":"not-a-uuid","decision":"saved"}""", """{"jobId":"$job","applicationStatus":"hired"}""", "[]", "",
        )
        for (body in invalidNew) assertEquals(HttpStatusCode.BadRequest, client.track(alice, body).status, body)
        for (body in listOf("{}", """{"decision":null}""", """{"decision":"applied"}""", """{"applicationStatus":"saved"}""", """{"title":"x"}""")) {
            assertEquals(HttpStatusCode.BadRequest, client.change(alice, record.id, body).status, body)
        }
        assertEquals(HttpStatusCode.NotFound, client.change(alice, "not-a-uuid", """{"decision":"saved"}""").status)
        assertEquals(HttpStatusCode.UnsupportedMediaType,
            client.post("/v1/me/opportunities") { bearerAuth(alice); setBody("""{"jobId":"$job","decision":"saved"}""") }.status)
        for (query in listOf("view=all", "limit=0", "limit=51", "cursor=", "cursor=bm90LWEta2V5", "cursor=%21%21")) {
            assertEquals(HttpStatusCode.BadRequest, client.get("/v1/me/opportunities?$query") { bearerAuth(alice) }.status, query)
        }
        assertEquals(record, client.list(alice, "saved").items.first(), "Rejected requests change nothing")

        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/me/opportunities").status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/me/opportunities").status)
        assertEquals(HttpStatusCode.Unauthorized, client.patch("/v1/me/opportunities/${record.id}").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/me/opportunities/${record.id}/history").status)
    }

    private suspend fun HttpClient.signIn(idToken: String): String {
        val response = post("/v1/sessions/google") { contentType(ContentType.Application.Json); setBody("""{"idToken":"$idToken"}""") }
        assertEquals(HttpStatusCode.Created, response.status)
        return Json.decodeFromString<Session>(response.bodyAsText()).accessToken
    }

    private suspend fun HttpClient.track(token: String, body: String): HttpResponse =
        post("/v1/me/opportunities") { bearerAuth(token); contentType(ContentType.Application.Json); setBody(body) }

    private suspend fun HttpClient.change(token: String, id: String, body: String): HttpResponse =
        patch("/v1/me/opportunities/$id") { bearerAuth(token); contentType(ContentType.Application.Json); setBody(body) }

    private suspend fun HttpResponse.opportunity(): OpportunityDto {
        assertTrue(status == HttpStatusCode.OK || status == HttpStatusCode.Created, "Unexpected $status")
        return Json.decodeFromString(bodyAsText())
    }

    private suspend fun HttpClient.history(token: String, id: String): List<OpportunityEventDto> {
        val response = get("/v1/me/opportunities/$id/history") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.decodeFromString<OpportunityHistory>(response.bodyAsText()).items
    }

    private suspend fun HttpClient.list(token: String, view: String, limit: Int = 50, cursor: String? = null): OpportunityPage {
        val response = get("/v1/me/opportunities") {
            bearerAuth(token)
            parameter("view", view)
            parameter("limit", limit)
            cursor?.let { parameter("cursor", it) }
        }
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.decodeFromString(response.bodyAsText())
    }

    private suspend fun HttpClient.jobs(token: String, view: String = "inbox", sort: String = "recent"): JobPage {
        val response = get("/v1/me/jobs?view=$view&sort=$sort&limit=50") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.decodeFromString(response.bodyAsText())
    }

    private fun OpportunityPage.titles() = items.map { it.title }

    private fun JobPage.card(title: String): JobCard = items.single { it.title == title }

    private fun DataSource.count(sql: String): Int = connection.use { c -> c.createStatement().use { s -> s.executeQuery(sql).use { it.next(); it.getInt(1) } } }

    private fun DataSource.strings(sql: String): List<String> = connection.use { c ->
        c.createStatement().use { s -> s.executeQuery(sql).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } } }
    }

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
