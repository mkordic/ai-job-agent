package jobs.agent.discovery

import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import kotlinx.serialization.Serializable

enum class InboxView { Inbox, Filtered }

@Serializable
data class JobPage(val items: List<JobCard>, val nextCursor: String?)

@Serializable
data class JobCard(
    val id: String,
    val title: String,
    val companyName: String,
    val excerpt: String,
    val applicationUrl: String,
    val source: SourceAttribution,
    val employmentType: String?,
    val seniority: List<String>,
    val salary: SalaryDto?,
    val locationRestrictions: List<String>,
    val publishedAt: String,
    val expiresAt: String?,
    val reasons: List<FilterReason>,
    val match: MatchDto?,
    val opportunity: JobOpportunity?,
)

/** The user's own record for a job: its id, decision and hand-set application status. */
@Serializable
data class JobOpportunity(val id: String, val decision: String, val applicationStatus: String)

@Serializable
data class SourceAttribution(val name: String, val url: String)

@Serializable
data class SalaryDto(
    val min: Double?,
    val max: Double?,
    val currency: String,
    val period: String,
    val provenance: String,
    /** Verbatim quote from the posting. Present for AI-extracted compensation. */
    val evidence: String? = null,
)

@Serializable
data class CriterionResult(val text: String, val importance: String, val verdict: String, val evidence: String?)

@Serializable
data class MatchDto(
    val status: String,
    val score: Int?,
    val criteria: List<CriterionResult>,
    val salary: SalaryDto?,
    val inputTruncated: Boolean,
    val model: String,
    val assessedAt: String,
)

class InvalidCursor : Exception()

/** Classifies discovered postings per user and serves the inbox and filtered views. */
class InboxService(
    private val inbox: JobInbox,
    private val preferences: SearchPreferencesStore,
    private val profiles: ProfileFacts,
    private val registry: ConnectorRegistry,
    /** The user's current matching context key, or null without a matching profile. */
    private val matchContext: (UUID) -> ByteArray? = { null },
) {
    /** Evaluates the given postings for the user and returns how many are new to the user. */
    fun evaluate(userId: UUID, jobIds: Collection<UUID>, context: EvaluationContext): Int {
        if (jobIds.isEmpty()) return 0
        val evaluations = inbox.candidates(userId, jobIds).map { Evaluation(it, JobFilter.evaluate(it.facts, context)) }
        return inbox.record(userId, contextKey(context), evaluations)
    }

    /** Re-evaluates entries affected by changed preferences, country, postings or duplicate links. */
    fun refresh(userId: UUID, context: EvaluationContext) {
        val key = contextKey(context)
        repeat(MAX_REFRESH_BATCHES) {
            val stale = inbox.stale(userId, key, REFRESH_BATCH)
            if (stale.isEmpty()) return
            inbox.record(userId, key, stale.map { Evaluation(it, JobFilter.evaluate(it.facts, context)) })
        }
    }

    fun context(userId: UUID) = EvaluationContext(preferences.preferences(userId).excludedTerms, profiles.countryCode(userId))

    fun page(userId: UUID, view: InboxView, sort: InboxSort, cursor: String?, limit: Int): JobPage {
        val after = cursor?.let { decodeCursor(it, sort) }
        refresh(userId, context(userId))
        val rows = inbox.page(userId, view == InboxView.Filtered, sort, after, limit + 1, matchContext(userId))
        val items = rows.take(limit)
        val next = if (rows.size > limit) {
            items.last().let { encodeCursor(PageKey(it.publishedAt, it.jobId, if (sort == InboxSort.Rank) rankOf(it) else null)) }
        } else null
        return JobPage(items.map(::card), next)
    }

    fun counts(userId: UUID) = inbox.counts(userId, matchContext(userId))

    private fun rankOf(item: InboxItem) = item.match?.rank ?: StoredMatch.UNRANKED

    /** Compensation read from the posting text replaces the listing's "not disclosed" note. */
    private fun reasonsOf(item: InboxItem): List<FilterReason> {
        val match = item.match ?: return item.reasons
        val listing = if (match.salary == null) item.reasons else item.reasons.filterNot { it.code == FilterReason.SALARY_UNDISCLOSED }
        return listing + match.reasons
    }

    private fun card(item: InboxItem) = JobCard(
        id = item.jobId.toString(),
        title = item.title,
        companyName = item.companyName,
        excerpt = item.excerpt,
        applicationUrl = item.applicationUrl,
        source = SourceAttribution(registry.displayName(item.source), item.sourceUrl),
        employmentType = item.employmentType,
        seniority = item.seniority,
        salary = item.salary?.let { SalaryDto(it.min?.toDouble(), it.max?.toDouble(), it.currency, it.period.wire, it.provenance) },
        locationRestrictions = item.locationRestrictions,
        publishedAt = item.publishedAt.toString(),
        expiresAt = item.expiresAt?.toString(),
        reasons = reasonsOf(item),
        match = item.match?.let {
            MatchDto(it.status, it.score, it.criteria, it.salary, it.inputTruncated, it.model, it.assessedAt.toString())
        },
        opportunity = item.opportunity,
    )

    companion object {
        private const val REFRESH_BATCH = 500
        private const val MAX_REFRESH_BATCHES = 20

        fun contextKey(context: EvaluationContext): ByteArray {
            val canonical = context.excludedTerms.map { it.lowercase() }.sorted().joinToString("\n") + "\u0000" + context.countryCode.orEmpty()
            return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        }

        /** Recent cursors hold "time|id". Rank cursors hold "rank|time|id". */
        fun encodeCursor(key: PageKey): String {
            val plain = listOfNotNull(key.rank?.toString(), key.publishedAt.toString(), key.jobId.toString()).joinToString("|")
            return Base64.getUrlEncoder().withoutPadding().encodeToString(plain.toByteArray(Charsets.UTF_8))
        }

        fun decodeCursor(value: String, sort: InboxSort): PageKey = try {
            val parts = String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8).split('|')
            when (sort) {
                InboxSort.Recent -> {
                    require(parts.size == 2)
                    PageKey(Instant.parse(parts[0]), UUID.fromString(parts[1]))
                }
                InboxSort.Rank -> {
                    require(parts.size == 3)
                    val rank = requireNotNull(parts[0].toIntOrNull()?.takeIf { it in StoredMatch.UNRANKED..100 })
                    PageKey(Instant.parse(parts[1]), UUID.fromString(parts[2]), rank)
                }
            }
        } catch (_: IllegalArgumentException) {
            throw InvalidCursor()
        } catch (_: java.time.format.DateTimeParseException) {
            throw InvalidCursor()
        }
    }
}
