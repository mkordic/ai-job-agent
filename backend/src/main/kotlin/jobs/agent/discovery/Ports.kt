package jobs.agent.discovery

import java.time.Duration
import java.time.Instant
import java.util.UUID

interface SearchPreferencesStore {
    fun preferences(userId: UUID): SearchPreferences
    fun replace(userId: UUID, preferences: SearchPreferences): SearchPreferences
}

fun interface ProfileFacts {
    /** Self-reported ISO country of residence, or null when unknown. */
    fun countryCode(userId: UUID): String?
}

data class StoredJob(val id: UUID, val duplicateOf: UUID?)

/** Shared catalog of public postings. Holds no user data. */
interface JobCatalog {
    /** Inserts or refreshes the posting by source identity and links cross-listing duplicates. */
    fun upsert(job: SourceJob): StoredJob
    /** Removes postings past their source expiry, as source terms require. */
    fun purgeExpired(): Int
}

data class QueryCursor(val newestPublishedAt: Instant?, val lastFetchedAt: Instant)

interface DiscoveryCursors {
    fun cursor(userId: UUID, source: String, queryKey: String): QueryCursor?
    fun save(userId: UUID, source: String, queryKey: String, newestPublishedAt: Instant?, fetchedAt: Instant)
}

data class InboxCandidate(val jobId: UUID, val contentHash: ByteArray, val duplicateOf: UUID?, val facts: JobFacts)

data class Evaluation(val candidate: InboxCandidate, val reasons: List<FilterReason>) {
    val blocked: Boolean get() = reasons.any { it.blocking }
}

data class PageKey(val publishedAt: Instant, val jobId: UUID)

data class InboxItem(
    val jobId: UUID,
    val source: String,
    val sourceUrl: String,
    val applicationUrl: String,
    val title: String,
    val companyName: String,
    val excerpt: String,
    val employmentType: String?,
    val seniority: List<String>,
    val salary: Salary?,
    val locationRestrictions: List<String>,
    val publishedAt: Instant,
    val expiresAt: Instant?,
    val reasons: List<FilterReason>,
)

/** Per-user classification of discovered postings. Every operation is scoped to one user. */
interface JobInbox {
    fun candidates(userId: UUID, jobIds: Collection<UUID>): List<InboxCandidate>
    /** Entries whose job content, duplicate link or evaluation context changed since they were evaluated. */
    fun stale(userId: UUID, contextKey: ByteArray, limit: Int): List<InboxCandidate>
    /** Upserts evaluations and returns how many entries are new for this user. */
    fun record(userId: UUID, contextKey: ByteArray, evaluations: List<Evaluation>): Int
    fun page(userId: UUID, blocked: Boolean, after: PageKey?, limit: Int): List<InboxItem>
    fun counts(userId: UUID): InboxCounts
}

data class InboxCounts(val inbox: Int, val filtered: Int)

interface RateLimiter {
    /** Waits for the next request slot. Throws [SourceRateLimited] instead of waiting longer than [maxWait]. */
    suspend fun acquire(key: String, interval: Duration, maxWait: Duration)
    /** Blocks every worker from using [key] for [duration], for example after HTTP 429. */
    fun pause(key: String, duration: Duration)
}
