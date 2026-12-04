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
)

@Serializable
data class SourceAttribution(val name: String, val url: String)

@Serializable
data class SalaryDto(val min: Double?, val max: Double?, val currency: String, val period: String, val provenance: String)

class InvalidCursor : Exception()

/** Classifies discovered postings per user and serves the inbox and filtered views. */
class InboxService(
    private val inbox: JobInbox,
    private val preferences: SearchPreferencesStore,
    private val profiles: ProfileFacts,
    private val registry: ConnectorRegistry,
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

    fun page(userId: UUID, view: InboxView, cursor: String?, limit: Int): JobPage {
        val after = cursor?.let(::decodeCursor)
        refresh(userId, context(userId))
        val rows = inbox.page(userId, view == InboxView.Filtered, after, limit + 1)
        val items = rows.take(limit)
        val next = if (rows.size > limit) items.last().let { encodeCursor(PageKey(it.publishedAt, it.jobId)) } else null
        return JobPage(items.map(::card), next)
    }

    fun counts(userId: UUID) = inbox.counts(userId)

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
        reasons = item.reasons,
    )

    companion object {
        private const val REFRESH_BATCH = 500
        private const val MAX_REFRESH_BATCHES = 20

        fun contextKey(context: EvaluationContext): ByteArray {
            val canonical = context.excludedTerms.map { it.lowercase() }.sorted().joinToString("\n") + "\u0000" + context.countryCode.orEmpty()
            return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        }

        fun encodeCursor(key: PageKey): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString("${key.publishedAt}|${key.jobId}".toByteArray(Charsets.UTF_8))

        fun decodeCursor(value: String): PageKey = try {
            val (time, id) = String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8).split('|').also { require(it.size == 2) }
            PageKey(Instant.parse(time), UUID.fromString(id))
        } catch (_: IllegalArgumentException) {
            throw InvalidCursor()
        } catch (_: java.time.format.DateTimeParseException) {
            throw InvalidCursor()
        }
    }
}
