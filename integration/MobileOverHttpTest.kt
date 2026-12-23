package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.time.Duration
import jobs.agent.ai.AiAccounts
import jobs.agent.ai.StopKind
import jobs.agent.ai.StructuredReply
import jobs.agent.ai.TokenUsage
import jobs.agent.connectors.himalayas.HimalayasSource
import jobs.agent.discovery.ConnectorRegistry
import jobs.agent.discovery.DiscoveryRuns
import jobs.agent.discovery.DiscoveryService
import jobs.agent.discovery.DiscoveryTaskHandler
import jobs.agent.discovery.InboxService
import jobs.agent.discovery.discoveryRoutes
import jobs.agent.http.apiV1
import jobs.agent.identity.GoogleFixture
import jobs.agent.identity.SignInPolicy
import jobs.agent.identity.identityRoutes
import jobs.agent.infrastructure.PostgresAccounts
import jobs.agent.infrastructure.PostgresApiKeyVault
import jobs.agent.infrastructure.PostgresDiscoveryStore
import jobs.agent.infrastructure.PostgresMatchingStore
import jobs.agent.infrastructure.PostgresOpportunityStore
import jobs.agent.infrastructure.PostgresTaskQueue
import jobs.agent.infrastructure.RedisRateLimiter
import jobs.agent.matching.MatchingRuns
import jobs.agent.matching.MatchingService
import jobs.agent.matching.MatchingTaskHandler
import jobs.agent.matching.matchingRoutes
import jobs.agent.opportunities.OpportunityService
import jobs.agent.opportunities.opportunityRoutes
import jobs.agent.tasks.Worker
import jobs.agent.testing.FakeHimalayas
import jobs.agent.testing.ScriptedProvider
import jobs.agent.testing.himalayasJob
import jobs.agent.testing.testSecretBox
import jobs.agent.testing.withDatabase
import jobs.agent.testing.withRedis
import kotlinx.coroutines.runBlocking
import redis.clients.jedis.JedisPooled
import kotlin.test.*

/**
 * Runs the shared mobile HTTP clients against a real CIO server, PostgreSQL and Redis over loopback.
 * AI matching uses a scripted provider: no request leaves the machine and nothing is billed.
 */
class MobileOverHttpTest {
    @Test
    fun twoAccountsOverLoopback() = withDatabase { db ->
        withRedis { redisPort ->
            FakeHimalayas().use { fake ->
                fake.results["android|RS"] = listOf(listOf(
                    himalayasJob("android-dev"),
                    himalayasJob("us-only", company = "Statesia", companySlug = "statesia", locations = listOf("United States")),
                ))
                val google = GoogleFixture()
                val accounts = PostgresAccounts(db)
                val store = PostgresDiscoveryStore(db)
                val queue = PostgresTaskQueue(db)
                val registry = ConnectorRegistry(listOf(HimalayasSource(fake.base, requestInterval = Duration.ofMillis(5))))
                val matchingStore = PostgresMatchingStore(db)
                val vault = PostgresApiKeyVault(db, testSecretBox())
                val inbox = InboxService(store, store, store, registry) { user ->
                    matchingStore.matchingProfile(user).takeUnless { it.isEmpty }?.contextKey()
                }
                val service = DiscoveryService(registry, store, store, store, store, inbox, RedisRateLimiter(JedisPooled("127.0.0.1", redisPort)))
                val provider = ScriptedProvider {
                    StructuredReply(
                        """{"criteria":[{"id":"c1","verdict":"met","evidence":"Build Kotlin apps"}],""" +
                            """"salary":{"found":false,"min":0,"max":0,"currency":"","period":"annual","evidence":""}}""",
                        StopKind.Completed, TokenUsage(input = 1_000, output = 200, cacheRead = 0, cacheWrite = 0), "claude-haiku-5-5",
                    )
                }
                val matching = MatchingService(matchingStore, matchingStore, vault, matchingStore, matchingStore, listOf(provider),
                    refreshInbox = { inbox.refresh(it, inbox.context(it)) })
                val matchingRuns = MatchingRuns(queue, matching::readiness)
                val worker = Worker(queue, mapOf(
                    DiscoveryRuns.KIND to DiscoveryTaskHandler(service) { matchingRuns.request(it, MatchingRuns.AFTER_DISCOVERY) },
                    MatchingRuns.KIND to MatchingTaskHandler(matching),
                ), "loopback-worker")
                val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                    apiV1 {
                        identityRoutes(google.verifier, accounts, SignInPolicy.Open)
                        discoveryRoutes(accounts, store, inbox, DiscoveryRuns(queue, store))
                        opportunityRoutes(accounts, OpportunityService(PostgresOpportunityStore(db), registry))
                        matchingRoutes(accounts, matchingStore, AiAccounts(matchingStore, vault, matchingStore), matchingRuns)
                    }
                }.start()
                try {
                    runBlocking {
                        val port = server.engine.resolvedConnectors().single().port
                        HttpClient(ClientCIO).use { http ->
                            val base = "http://127.0.0.1:$port"
                            val api = AccountApi(http, base)
                            val jobsApi = JobsApi(http, base)
                            val matchingApi = MatchingApi(http, base)
                            val opportunitiesApi = OpportunitiesApi(http, base)
                            val first = api.exchange(google.token("user-one")).accessToken
                            val second = api.exchange(google.token("user-two")).accessToken
                            val p1 = Profile("First", "Developer", "RS")
                            val p2 = Profile("Second", "Analyst", "GB")
                            api.replace(first, p1)
                            assertEquals(Profile(null, null, null), api.profile(second))
                            api.replace(second, p2)
                            assertEquals(p1, api.profile(first))
                            assertEquals(p2, api.profile(second))

                            assertEquals(HttpStatusCode.Conflict, assertFailsWith<AccountRequestFailed> { jobsApi.requestDiscovery(first) }.status)
                            assertNull(jobsApi.latestDiscovery(first))
                            val prefs = SearchPreferences(listOf("android"), listOf("fintech"))
                            assertEquals(prefs, jobsApi.replaceSearchPreferences(first, prefs))
                            assertEquals(SearchPreferences(emptyList(), emptyList()), jobsApi.searchPreferences(second))
                            assertEquals("queued", jobsApi.requestDiscovery(first).status)
                            assertTrue(worker.runOnce())
                            val run = assertNotNull(jobsApi.latestDiscovery(first))
                            assertEquals(DiscoverySummary(fetched = 2, newJobs = 2, inbox = 1, filtered = 1), run.summary)

                            val inboxPage = jobsApi.jobs(first, JobView.Inbox, limit = 1)
                            val card = inboxPage.items.single()
                            assertEquals("Himalayas", card.source.name)
                            assertTrue(card.applicationUrl.startsWith("https://himalayas.app/"))
                            assertEquals(Salary(70000.0, 90000.0, "USD", "annual", "listing"), card.salary)
                            assertNull(inboxPage.nextCursor)
                            val filtered = jobsApi.jobs(first, JobView.Filtered).items.single()
                            assertEquals(listOf("location_not_eligible"), filtered.reasons.filter { it.blocking }.map { it.code })
                            assertTrue(jobsApi.jobs(second, JobView.Inbox).items.isEmpty())
                            assertTrue(jobsApi.jobs(second, JobView.Filtered).items.isEmpty())
                            assertNull(jobsApi.latestDiscovery(second))

                            // Discovery queued no matching run because matching was not set up.
                            assertNull(matchingApi.latestMatching(first))
                            suspend fun notReady() = assertFailsWith<MatchingNotReady> { matchingApi.requestMatching(first) }.code
                            assertEquals("matching_profile_empty", notReady())
                            val criteria = MatchingProfile(listOf(Criterion("Kotlin", Criterion.MUST_HAVE)), SalaryExpectation(60000.0, "USD", "annual"))
                            assertEquals(criteria, matchingApi.replaceMatchingProfile(first, criteria))
                            assertEquals(criteria, matchingApi.matchingProfile(first))
                            assertEquals(MatchingProfile(emptyList(), null), matchingApi.matchingProfile(second))
                            assertEquals("ai_not_configured", notReady())
                            val configured = matchingApi.updateAiSettings(first, AiSettingsUpdate("anthropic", "claude-haiku-5-5", 1.0))
                            assertEquals(1.0, configured.monthlyLimitUsd)
                            assertEquals("missing", configured.key.status)
                            assertEquals("key_missing", notReady())
                            val keyed = matchingApi.storeAiKey(first, AiKey("anthropic", "sk-ant-test-mobile-loopback-0001"))
                            assertEquals(AiKeyState("active", "0001"), keyed.key)
                            val other = matchingApi.aiSettings(second)
                            assertEquals(AiKeyState("missing", null), other.key)
                            assertNull(other.monthlyLimitUsd)

                            assertEquals("queued", matchingApi.requestMatching(first).status)
                            assertTrue(worker.runOnce())
                            assertEquals(listOf("sk-ant-test-mobile-loopback-0001"), provider.calls.map { it.apiKey })
                            val ranked = assertNotNull(matchingApi.latestMatching(first))
                            assertEquals("succeeded", ranked.status)
                            assertEquals(1, ranked.summary?.assessed)
                            val match = assertNotNull(jobsApi.jobs(first, JobView.Inbox).items.single().match)
                            assertEquals("assessed", match.status)
                            assertEquals(100, match.score)
                            assertEquals(listOf(CriterionResult("Kotlin", "must_have", "met", "Build Kotlin apps")), match.criteria)
                            assertEquals(match, jobsApi.jobs(first, JobView.Inbox, JobSort.Recent).items.single().match)
                            val usage = matchingApi.aiSettings(first).usage
                            assertEquals(1, usage.calls)
                            assertTrue(usage.spentUsd > 0.0 && usage.spentUsd < 0.01)
                            assertEquals(0, matchingApi.aiSettings(second).usage.calls)
                            assertTrue(jobsApi.jobs(second, JobView.Inbox).items.isEmpty())
                            assertEquals(AiKeyState("missing", null), matchingApi.deleteAiKey(first).key)
                            assertEquals("key_missing", notReady())

                            // Decisions and a hand-set status, from the inbox card to the record that outlives it.
                            assertNull(card.opportunity)
                            val saved = opportunitiesApi.track(first, card.id, OpportunityChange(decision = "saved"))
                            assertEquals(card.applicationUrl, saved.listing?.applicationUrl)
                            assertEquals(JobOpportunity(saved.id, "saved", "none"), jobsApi.jobs(first, JobView.Inbox).items.single().opportunity)
                            val applied = opportunitiesApi.change(first, saved.id, OpportunityChange(applicationStatus = "applied"))
                            assertEquals("saved" to "applied", applied?.let { it.decision to it.applicationStatus })
                            assertEquals(applied, opportunitiesApi.opportunities(first, OpportunityView.Applications).items.single())
                            assertEquals(listOf("applied", "saved"), opportunitiesApi.history(first, saved.id).map { it.value })
                            suspend fun denied(call: suspend () -> Unit) = assertFailsWith<AccountRequestFailed> { call() }.status
                            assertEquals(HttpStatusCode.NotFound, denied { opportunitiesApi.track(second, card.id, OpportunityChange(decision = "saved")) })
                            assertEquals(HttpStatusCode.NotFound, denied { opportunitiesApi.change(second, saved.id, OpportunityChange(decision = "none")) })
                            assertEquals(HttpStatusCode.NotFound, denied { opportunitiesApi.history(second, saved.id) })
                            for (view in OpportunityView.entries) assertTrue(opportunitiesApi.opportunities(second, view).items.isEmpty())
                            opportunitiesApi.change(first, saved.id, OpportunityChange(decision = "dismissed"))
                            assertTrue(jobsApi.jobs(first, JobView.Inbox).items.isEmpty())
                            db.connection.use { c -> c.createStatement().use { it.executeUpdate("UPDATE job_posting SET expires_at = now()") } }
                            store.purgeExpired()
                            val kept = opportunitiesApi.opportunities(first, OpportunityView.Dismissed).items.single()
                            assertEquals(saved.id to "applied", kept.id to kept.applicationStatus)
                            assertNull(kept.listing)
                            assertNull(opportunitiesApi.change(first, saved.id, OpportunityChange("none", "none")))
                            assertTrue(opportunitiesApi.opportunities(first, OpportunityView.Applications).items.isEmpty())

                            api.revoke(first)
                            assertEquals(HttpStatusCode.Unauthorized, assertFailsWith<AccountRequestFailed> { api.profile(first) }.status)
                            assertEquals(HttpStatusCode.Unauthorized, assertFailsWith<AccountRequestFailed> { jobsApi.jobs(first, JobView.Inbox) }.status)
                            assertEquals(HttpStatusCode.Unauthorized, assertFailsWith<AccountRequestFailed> { matchingApi.aiSettings(first) }.status)
                            assertEquals(HttpStatusCode.Unauthorized, denied { opportunitiesApi.opportunities(first, OpportunityView.Saved) })
                            assertEquals(p2, api.profile(second))
                        }
                    }
                } finally {
                    server.stop(0, 2000)
                }
            }
        }
    }
}
