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

enum class InboxSort { Rank, Recent }

/** Keyset position. [rank] is set for [InboxSort.Rank] pages. */
data class PageKey(val publishedAt: Instant, val jobId: UUID, val rank: Int? = null)

/** A current AI assessment, already validated and scored. */
data class StoredMatch(
    val status: String,
    val score: Int?,
    val blocked: Boolean,
    val criteria: List<CriterionResult>,
    val salary: SalaryDto?,
    val reasons: List<FilterReason>,
    val inputTruncated: Boolean,
    val model: String,
    val assessedAt: Instant,
) {
    /** Assessed jobs rank by score. Others rank below every score. */
    val rank: Int get() = if (status == ASSESSED) score ?: UNRANKED else UNRANKED

    companion object {
        const val ASSESSED = "assessed"
        const val UNRANKED = -1
    }
}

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
    val match: StoredMatch?,
    val opportunity: JobOpportunity?,
)

/** Per-user classification of discovered postings. Every operation is scoped to one user. */
interface JobInbox {
    fun candidates(userId: UUID, jobIds: Collection<UUID>): List<InboxCandidate>
    /** Entries whose job content, duplicate link or evaluation context changed since they were evaluated. */
    fun stale(userId: UUID, contextKey: ByteArray, limit: Int): List<InboxCandidate>
    /** Upserts evaluations and returns how many entries are new for this user. */
    fun record(userId: UUID, contextKey: ByteArray, evaluations: List<Evaluation>): Int
    /**
     * One page of the inbox or filtered view. A job is blocked when a deterministic filter or its current assessment blocks it.
     * Assessments count only when they were made for the job's current content and [matchContext]. A null context ignores them.
     * Jobs the user dismissed are in neither view and are not counted.
     */
    fun page(userId: UUID, blocked: Boolean, sort: InboxSort, after: PageKey?, limit: Int, matchContext: ByteArray?): List<InboxItem>
    fun counts(userId: UUID, matchContext: ByteArray?): InboxCounts
}

data class InboxCounts(val inbox: Int, val filtered: Int)

interface RateLimiter {
    /** Waits for the next request slot. Throws [SourceRateLimited] instead of waiting longer than [maxWait]. */
    suspend fun acquire(key: String, interval: Duration, maxWait: Duration)
    /** Blocks every worker from using [key] for [duration], for example after HTTP 429. */
    fun pause(key: String, duration: Duration)
}
