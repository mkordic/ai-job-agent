package jobs.agent.connectors.himalayas

import java.io.IOException
import java.io.InputStream
import java.math.BigDecimal
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import jobs.agent.discovery.Capability
import jobs.agent.discovery.JobSource
import jobs.agent.discovery.Salary
import jobs.agent.discovery.SalaryPeriod
import jobs.agent.discovery.SourceJob
import jobs.agent.discovery.SourcePage
import jobs.agent.discovery.SourceQuery
import jobs.agent.discovery.SourceRateLimited
import jobs.agent.discovery.SourceRejectedQuery
import jobs.agent.discovery.SourceUnavailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import org.jsoup.Jsoup

/**
 * Public Himalayas search API, anonymous access. Terms: link Apply actions to the supplied applicationLink unchanged,
 * credit Himalayas with a visible link, show jobs only in this app, cache data and remove expired jobs.
 * https://himalayas.app/api · https://himalayas.app/terms (clauses 30A and 113)
 */
class HimalayasSource(
    private val base: URI = URI("https://himalayas.app"),
    private val http: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build(),
    override val requestInterval: Duration = Duration.ofSeconds(3),
    private val clock: Clock = Clock.systemUTC(),
) : JobSource {
    override val id = "himalayas"
    override val displayName = "Himalayas"
    override val capabilities = setOf(Capability.KeywordSearch, Capability.CountryFilter, Capability.NewestFirst, Capability.Expiry)
    /** Search responses are cached by the source for up to an hour. */
    override val freshness: Duration = Duration.ofMinutes(55)

    override suspend fun search(query: SourceQuery, page: Int): SourcePage = withContext(Dispatchers.IO) {
        require(page >= 1)
        val params = buildList {
            add("q" to query.text)
            query.countryCode?.let { add("country" to it) }
            add("sort" to "recent")
            add("page" to page.toString())
        }
        val uri = base.resolve("/jobs/api/search?" + params.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8)}" })
        val request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .GET().build()
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: IOException) {
            throw SourceUnavailable("Network failure: ${e.javaClass.simpleName}")
        }
        response.body().use { body ->
            when (response.statusCode()) {
                200 -> parse(readLimited(body))
                429 -> throw SourceRateLimited(retryAfter(response.headers().firstValue("Retry-After").orElse(null)))
                400 -> throw SourceRejectedQuery("HTTP 400")
                else -> throw SourceUnavailable("HTTP ${response.statusCode()}")
            }
        }
    }

    internal fun parse(body: String): SourcePage {
        val root = try {
            json.parseToJsonElement(body) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: throw SourceUnavailable("Malformed response")
        val records = (root["jobs"] as? JsonArray) ?: throw SourceUnavailable("Response without jobs")
        val now = clock.instant()
        var rejected = 0
        val jobs = LinkedHashMap<String, SourceJob>()
        for (record in records.take(MAX_RECORDS_PER_PAGE)) {
            val job = try {
                validate(json.decodeFromJsonElement(Record.serializer(), record), now)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (job == null) rejected++ else jobs.putIfAbsent(job.sourceJobId, job)
        }
        rejected += (records.size - MAX_RECORDS_PER_PAGE).coerceAtLeast(0)
        // Search has no cursor. The documented end of results is an empty page.
        return SourcePage(jobs.values.toList(), rejected, hasMore = records.isNotEmpty())
    }

    private fun validate(r: Record, now: Instant): SourceJob? {
        val guid = httpsUrl(r.guid) ?: return null
        val application = httpsUrl(r.applicationLink) ?: return null
        val title = line(r.title, 300) ?: return null
        val company = line(r.companyName, 200) ?: return null
        val published = r.pubDate?.takeIf { it > 0 }?.let(Instant::ofEpochSecond) ?: return null
        if (published > now.plus(Duration.ofDays(1))) return null
        val expires = r.expiryDate?.takeIf { it > 0 }?.let(Instant::ofEpochSecond)
        if (expires != null && expires <= now) return null
        val slug = r.companySlug?.takeIf { it.matches(SLUG) }
        return SourceJob(
            source = id,
            sourceJobId = guid,
            sourceUrl = guid,
            applicationUrl = application,
            title = title,
            companyName = company,
            companyKey = slug ?: company.lowercase(),
            excerpt = plain(r.excerpt.orEmpty(), 1_000),
            description = plain(r.description.orEmpty(), 20_000),
            employmentType = line(r.employmentType, 50),
            seniority = strings(r.seniority, 10, 50),
            categories = strings(r.categories, 50, 100),
            locationRestrictions = strings(r.locationRestrictions, 250, 100),
            timezoneRestrictions = r.timezoneRestrictions.orEmpty().filter { it.isFinite() && it in -12.0..14.0 }.distinct().take(48),
            salary = salary(r),
            publishedAt = published,
            expiresAt = expires,
        )
    }

    /** Leaves compensation unknown unless amounts, currency and period are all consistent. */
    private fun salary(r: Record): Salary? {
        fun amount(value: Double?) = value?.takeIf { it.isFinite() && it > 0 && it < 1e9 }?.let { BigDecimal.valueOf(it) }
        val min = amount(r.minSalary)
        val max = amount(r.maxSalary)
        val currency = r.currency?.takeIf { it.matches(CURRENCY) }
        val period = SalaryPeriod.fromWire(r.salaryPeriod)
        if ((min == null && max == null) || currency == null || period == null) return null
        if (min != null && max != null && min > max) return null
        return Salary(min, max, currency, period)
    }

    private fun readLimited(body: InputStream): String {
        val bytes = body.readNBytes(MAX_RESPONSE_BYTES + 1)
        if (bytes.size > MAX_RESPONSE_BYTES) throw SourceUnavailable("Response exceeds ${MAX_RESPONSE_BYTES / 1024 / 1024} MiB")
        return bytes.toString(Charsets.UTF_8)
    }

    private fun retryAfter(value: String?): Duration? {
        val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val delay = raw.toLongOrNull()?.let(Duration::ofSeconds) ?: try {
            Duration.between(clock.instant(), ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant())
        } catch (_: DateTimeParseException) {
            return null
        }
        return delay.coerceIn(Duration.ofSeconds(1), Duration.ofHours(1))
    }

    @Serializable
    private class Record(
        val title: String? = null,
        val excerpt: String? = null,
        val companyName: String? = null,
        val companySlug: String? = null,
        val employmentType: String? = null,
        val seniority: List<String>? = null,
        val minSalary: Double? = null,
        val maxSalary: Double? = null,
        val currency: String? = null,
        val salaryPeriod: String? = null,
        val locationRestrictions: List<String>? = null,
        val timezoneRestrictions: List<Double>? = null,
        val categories: List<String>? = null,
        val description: String? = null,
        val pubDate: Long? = null,
        val expiryDate: Long? = null,
        val applicationLink: String? = null,
        val guid: String? = null,
    )

    private companion object {
        const val USER_AGENT = "ai-job-agent/0.3 (private personal job discovery)"
        const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
        const val MAX_RECORDS_PER_PAGE = 100
        val SLUG = Regex("^[a-z0-9][a-z0-9-]{0,99}$")
        val CURRENCY = Regex("^[A-Z]{3}$")
        val json = Json { ignoreUnknownKeys = true }

        fun httpsUrl(value: String?): String? {
            val text = value?.trim()?.takeIf { it.length in 9..2048 && it.none { c -> c.isWhitespace() || c.isISOControl() } } ?: return null
            val uri = try {
                URI(text)
            } catch (_: java.net.URISyntaxException) {
                return null
            }
            return text.takeIf { uri.scheme.equals("https", ignoreCase = true) && !uri.host.isNullOrBlank() && uri.userInfo == null }
        }

        fun line(value: String?, max: Int): String? =
            value?.replace(Regex("[\\p{Cc}\\p{Cf}]+"), " ")?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotEmpty() }?.let { truncate(it, max) }

        fun plain(html: String, max: Int): String = truncate(Jsoup.parseBodyFragment(html).text().trim(), max)

        fun strings(values: List<String>?, maxItems: Int, maxLength: Int): List<String> =
            values.orEmpty().mapNotNull { line(it, maxLength) }.distinct().take(maxItems)

        fun truncate(text: String, max: Int): String {
            if (text.codePointCount(0, text.length) <= max) return text
            return text.substring(0, text.offsetByCodePoints(0, max - 1)) + "…"
        }
    }
}
