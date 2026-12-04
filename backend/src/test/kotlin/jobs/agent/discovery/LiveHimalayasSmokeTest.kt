package jobs.agent.discovery

import java.util.UUID
import jobs.agent.connectors.himalayas.HimalayasSource
import jobs.agent.identity.Profile
import jobs.agent.identity.VerifiedIdentity
import jobs.agent.infrastructure.PostgresAccounts
import jobs.agent.infrastructure.PostgresDiscoveryStore
import jobs.agent.infrastructure.RedisRateLimiter
import jobs.agent.testing.withDatabase
import jobs.agent.testing.withRedis
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import redis.clients.jedis.JedisPooled

/**
 * Opt-in evidence against the real public Himalayas API: one anonymous search request for one query.
 * Skipped unless run with -PliveHimalayas=true. Stores data only in a disposable local database.
 */
class LiveHimalayasSmokeTest {
    @Test
    fun oneRealSearchFlowsIntoAClassifiedInbox() {
        assumeTrue(System.getProperty("live.himalayas") == "true")
        withDatabase { db ->
            withRedis { redisPort ->
                val accounts = PostgresAccounts(db)
                val token = accounts.open(VerifiedIdentity("https://accounts.google.com", "live-smoke")).accessToken
                accounts.replace(token, Profile(null, null, "RS"))
                val user: UUID = accounts.authenticate(token)!!
                val store = PostgresDiscoveryStore(db)
                store.replace(user, SearchPreferences(listOf("android developer"), listOf("fintech", "banking")))
                val registry = ConnectorRegistry(listOf(HimalayasSource()))
                val inbox = InboxService(store, store, store, registry)
                val service = DiscoveryService(registry, store, store, store, store, inbox,
                    RedisRateLimiter(JedisPooled("127.0.0.1", redisPort)), maxPages = 1)
                val summary = runBlocking { service.run(user) }
                println("LIVE summary: $summary")
                val inboxPage = inbox.page(user, InboxView.Inbox, InboxSort.Recent, null, 50)
                val filteredPage = inbox.page(user, InboxView.Filtered, InboxSort.Recent, null, 50)
                val salaries = (inboxPage.items + filteredPage.items).count { it.salary != null }
                println("LIVE inbox=${inboxPage.items.size} filtered=${filteredPage.items.size} withSalary=$salaries")
                (inboxPage.items + filteredPage.items).take(5).forEach { card ->
                    println("LIVE job: ${card.title} | ${card.companyName} | ${card.salary} | ${card.locationRestrictions} | " +
                        card.reasons.joinToString { "${it.code}${if (it.blocking) "!" else ""}" })
                }
                val reasonCounts = filteredPage.items.flatMap { it.reasons }.filter { it.blocking }.groupingBy { it.code }.eachCount()
                println("LIVE blocking reasons: $reasonCounts")
                (inboxPage.items + filteredPage.items).forEach {
                    assertTrue(it.applicationUrl.startsWith("https://"))
                    assertTrue(it.source.url.startsWith("https://himalayas.app/"))
                }
                assertTrue(summary.newJobs == summary.inbox + summary.filtered, "Every imported posting is classified")
            }
        }
    }
}
