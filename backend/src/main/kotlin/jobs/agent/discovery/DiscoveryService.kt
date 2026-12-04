package jobs.agent.discovery

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

@Serializable
data class DiscoverySummary(val fetched: Int, val newJobs: Int, val inbox: Int, val filtered: Int)

/**
 * Runs every search term of one user against every searchable connector, imports new postings incrementally,
 * deduplicates them in the shared catalog and classifies them for that user only.
 */
class DiscoveryService(
    private val registry: ConnectorRegistry,
    private val preferences: SearchPreferencesStore,
    private val profiles: ProfileFacts,
    private val catalog: JobCatalog,
    private val cursors: DiscoveryCursors,
    private val inbox: InboxService,
    private val limiter: RateLimiter,
    private val clock: Clock = Clock.systemUTC(),
    private val maxPages: Int = 3,
    private val maxRateLimitWait: Duration = Duration.ofSeconds(30),
) {
    private val log = LoggerFactory.getLogger(DiscoveryService::class.java)

    suspend fun run(userId: UUID): DiscoverySummary {
        val terms = io { preferences.preferences(userId) }.searchTerms
        val context = io { inbox.context(userId) }
        var fetched = 0
        var newJobs = 0
        for (source in registry.searchable()) {
            for (term in terms) {
                val query = SourceQuery(term, context.countryCode.takeIf { Capability.CountryFilter in source.capabilities })
                val cursor = io { cursors.cursor(userId, source.id, query.key) }
                val startedAt = clock.instant()
                if (cursor != null && cursor.lastFetchedAt > startedAt.minus(source.freshness)) continue
                val found = LinkedHashSet<UUID>()
                var newest = cursor?.newestPublishedAt
                try {
                    for (page in 1..maxPages) {
                        limiter.acquire(source.id, source.requestInterval, maxRateLimitWait)
                        val result = try {
                            source.search(query, page)
                        } catch (e: SourceRateLimited) {
                            limiter.pause(source.id, e.retryAfter ?: Duration.ofMinutes(1))
                            throw e
                        }
                        fetched += result.jobs.size
                        if (result.rejected > 0) {
                            log.atWarn().addKeyValue("source", source.id).addKeyValue("rejected", result.rejected)
                                .log("Source records failed validation")
                        }
                        for (job in result.jobs) {
                            val stored = io { catalog.upsert(job) }
                            found += stored.id
                            stored.duplicateOf?.let(found::add)
                        }
                        newest = listOfNotNull(newest, result.jobs.maxOfOrNull { it.publishedAt }).maxOrNull()
                        val known = cursor?.newestPublishedAt
                        val reachedKnown = known != null && result.jobs.all { it.publishedAt <= known }
                        if (result.jobs.isEmpty() || !result.hasMore || reachedKnown) break
                    }
                } catch (e: SourceRejectedQuery) {
                    log.atWarn().addKeyValue("source", source.id).addKeyValue("reason", e.message).log("Source rejected a query")
                }
                // Classify before advancing the cursor so a crash repeats the import instead of losing it.
                newJobs += io { inbox.evaluate(userId, found, context) }
                io { cursors.save(userId, source.id, query.key, newest, startedAt) }
            }
        }
        io { inbox.refresh(userId, context) }
        val counts = io { inbox.counts(userId) }
        return DiscoverySummary(fetched, newJobs, counts.inbox, counts.filtered)
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
}

/** Keeps public catalog data within source terms and schedules periodic discovery. */
class DiscoveryMaintenance(
    private val catalog: JobCatalog,
    private val schedule: DiscoverySchedule,
    private val interval: Duration,
) {
    fun tick(): Int {
        catalog.purgeExpired()
        return schedule.enqueueDue(interval)
    }
}

fun interface DiscoverySchedule {
    /** Queues a scheduled run for each user with search terms whose last run was requested before [interval]. */
    fun enqueueDue(interval: Duration): Int
}
