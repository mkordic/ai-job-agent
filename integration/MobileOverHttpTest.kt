package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.time.Duration
import jobs.agent.connectors.himalayas.HimalayasSource
import jobs.agent.discovery.ConnectorRegistry
import jobs.agent.discovery.DiscoveryRuns
import jobs.agent.discovery.DiscoveryService
import jobs.agent.discovery.DiscoveryTaskHandler
import jobs.agent.discovery.InboxService
import jobs.agent.discovery.discoveryRoutes
import jobs.agent.http.apiV1
import jobs.agent.identity.GoogleFixture
import jobs.agent.identity.identityRoutes
import jobs.agent.infrastructure.PostgresAccounts
import jobs.agent.infrastructure.PostgresDiscoveryStore
import jobs.agent.infrastructure.PostgresTaskQueue
import jobs.agent.infrastructure.RedisRateLimiter
import jobs.agent.tasks.Worker
import jobs.agent.testing.FakeHimalayas
import jobs.agent.testing.himalayasJob
import jobs.agent.testing.withDatabase
import jobs.agent.testing.withRedis
import kotlinx.coroutines.runBlocking
import redis.clients.jedis.JedisPooled
import kotlin.test.*

/** Runs the shared mobile HTTP clients against a real CIO server, PostgreSQL and Redis over loopback. */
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
                val inbox = InboxService(store, store, store, registry)
                val service = DiscoveryService(registry, store, store, store, store, inbox, RedisRateLimiter(JedisPooled("127.0.0.1", redisPort)))
                val worker = Worker(queue, mapOf(DiscoveryRuns.KIND to DiscoveryTaskHandler(service)), "loopback-worker")
                val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                    apiV1 {
                        identityRoutes(google.verifier, accounts)
                        discoveryRoutes(accounts, store, inbox, DiscoveryRuns(queue, store))
                    }
                }.start()
                try {
                    runBlocking {
                        val port = server.engine.resolvedConnectors().single().port
                        HttpClient(ClientCIO).use { http ->
                            val base = "http://127.0.0.1:$port"
                            val api = AccountApi(http, base)
                            val jobsApi = JobsApi(http, base)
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

                            api.revoke(first)
                            assertEquals(HttpStatusCode.Unauthorized, assertFailsWith<AccountRequestFailed> { api.profile(first) }.status)
                            assertEquals(HttpStatusCode.Unauthorized, assertFailsWith<AccountRequestFailed> { jobsApi.jobs(first, JobView.Inbox) }.status)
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
