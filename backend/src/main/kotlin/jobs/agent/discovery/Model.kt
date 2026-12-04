package jobs.agent.discovery

import java.math.BigDecimal
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Duration
import java.time.Instant
import java.util.Locale

/** Canonical job record produced by a connector after validating untrusted source data (ADR-007). */
data class SourceJob(
    val source: String,
    val sourceJobId: String,
    /** Visible link to the listing on the source, used for attribution. */
    val sourceUrl: String,
    /** HTTPS link that every apply action must use unchanged. */
    val applicationUrl: String,
    val title: String,
    val companyName: String,
    /** Stable company identity used for cross-listing deduplication. */
    val companyKey: String,
    val excerpt: String,
    val description: String,
    val employmentType: String?,
    val seniority: List<String>,
    val categories: List<String>,
    /** Country names stated by the source. Empty means the source lists no restriction. */
    val locationRestrictions: List<String>,
    val timezoneRestrictions: List<Double>,
    val salary: Salary?,
    val publishedAt: Instant,
    val expiresAt: Instant?,
) {
    /** Cross-listing identity: the same company advertising the same normalized title. */
    val dedupKey: String get() = companyKey + "|" + normalizeTitle(title)

    /** Changes whenever any classified or displayed attribute changes. */
    fun contentHash(): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val fields = listOf(
            sourceUrl, applicationUrl, title, companyName, excerpt, description, employmentType.orEmpty(),
            seniority.joinToString("\u0001"), categories.joinToString("\u0001"), locationRestrictions.joinToString("\u0001"),
            timezoneRestrictions.joinToString("\u0001"), salary?.let { "${it.min}|${it.max}|${it.currency}|${it.period}|${it.provenance}" }.orEmpty(),
            publishedAt.toString(), expiresAt?.toString().orEmpty(),
        )
        for (field in fields) {
            val bytes = field.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        return digest.digest()
    }

    companion object {
        fun normalizeTitle(title: String): String = Normalizer.normalize(title, Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
    }
}

enum class SalaryPeriod(val wire: String) {
    Hourly("hourly"), Weekly("weekly"), Fortnightly("fortnightly"), Monthly("monthly"), Annual("annual");

    companion object {
        fun fromWire(value: String?): SalaryPeriod? = entries.firstOrNull { it.wire == value }
    }
}

/** Compensation exactly as stated by the source. At least one bound is known. */
data class Salary(
    val min: BigDecimal?,
    val max: BigDecimal?,
    val currency: String,
    val period: SalaryPeriod,
    val provenance: String = PROVENANCE_LISTING,
) {
    init {
        require(min != null || max != null)
        require(min == null || max == null || min <= max)
    }

    companion object {
        const val PROVENANCE_LISTING = "listing"
    }
}

data class SourceQuery(val text: String, val countryCode: String?) {
    /** Stable identity of the query for incremental discovery. */
    val key: String get() = "q=${text.lowercase()}&country=${countryCode.orEmpty()}"
}

data class SourcePage(val jobs: List<SourceJob>, val rejected: Int, val hasMore: Boolean)

enum class Capability { KeywordSearch, CountryFilter, NewestFirst, Expiry }

/** Port for one job platform. Implementations treat every response as untrusted input. */
interface JobSource {
    val id: String
    val displayName: String
    val capabilities: Set<Capability>
    /** Minimum spacing between requests shared by every worker. */
    val requestInterval: Duration
    /** Responses are cached by the source for about this long, so querying more often gains nothing. */
    val freshness: Duration
    suspend fun search(query: SourceQuery, page: Int): SourcePage
}

class SourceRateLimited(val retryAfter: Duration?) : Exception("Source rate limit reached")
class SourceUnavailable(message: String) : Exception(message)
/** The source rejected this query. Retrying the same query cannot succeed. */
class SourceRejectedQuery(message: String) : Exception(message)

class ConnectorRegistry(sources: List<JobSource>) {
    private val byId = sources.associateBy { it.id }

    init {
        require(byId.size == sources.size) { "Duplicate connector id" }
    }

    fun searchable(): List<JobSource> = byId.values.filter { Capability.KeywordSearch in it.capabilities }
    fun displayName(id: String): String = byId[id]?.displayName ?: id
}
