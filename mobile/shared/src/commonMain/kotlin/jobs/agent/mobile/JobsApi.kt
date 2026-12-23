package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Plain JVM-compatible client: the backend test build compiles this file for a loopback contract test.

@Serializable
internal data class SearchPreferences(val searchTerms: List<String>, val excludedTerms: List<String>)

@Serializable
internal data class DiscoverySummary(val fetched: Int, val newJobs: Int, val inbox: Int, val filtered: Int)

@Serializable
internal data class DiscoveryRun(
    val status: String,
    val trigger: String,
    val requestedAt: String,
    val finishedAt: String? = null,
    val summary: DiscoverySummary? = null,
)

@Serializable
internal data class SourceAttribution(val name: String, val url: String)

@Serializable
internal data class Salary(
    val min: Double? = null,
    val max: Double? = null,
    val currency: String,
    val period: String,
    /** listing or ai_extracted. AI-extracted amounts carry the verbatim quote they were read from. */
    val provenance: String,
    val evidence: String? = null,
)

@Serializable
internal data class CriterionResult(val text: String, val importance: String, val verdict: String, val evidence: String? = null)

/** AI assessment of one job. The score is computed by the backend from validated verdicts, never by the model. */
@Serializable
internal data class MatchResult(
    val status: String,
    val score: Int? = null,
    val criteria: List<CriterionResult>,
    val salary: Salary? = null,
    val inputTruncated: Boolean,
    val model: String,
    val assessedAt: String,
)

@Serializable
internal data class FilterReason(val code: String, val blocking: Boolean, val detail: String)

/** The user's own record for a job. Null on a card until the user decides on the job or marks an application. */
@Serializable
internal data class JobOpportunity(val id: String, val decision: String, val applicationStatus: String)

@Serializable
internal data class JobCard(
    val id: String,
    val title: String,
    val companyName: String,
    val excerpt: String,
    val applicationUrl: String,
    val source: SourceAttribution,
    val employmentType: String? = null,
    val seniority: List<String>,
    val salary: Salary? = null,
    val locationRestrictions: List<String>,
    val publishedAt: String,
    val expiresAt: String? = null,
    val reasons: List<FilterReason>,
    val match: MatchResult? = null,
    val opportunity: JobOpportunity? = null,
)

@Serializable
internal data class JobPage(val items: List<JobCard>, val nextCursor: String? = null)

internal enum class JobView(val wire: String) { Inbox("inbox"), Filtered("filtered") }

/** Rank puts the best AI match first and unassessed jobs last. Recent is newest first. */
internal enum class JobSort(val wire: String) { Rank("rank"), Recent("recent") }

internal class JobsApi(private val client: HttpClient, baseUrl: String) {
    private val root = baseUrl.trimEnd('/') + "/v1"
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun searchPreferences(token: String): SearchPreferences {
        val response = client.get("$root/me/search-preferences") { bearerAuth(token) }
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    suspend fun replaceSearchPreferences(token: String, preferences: SearchPreferences): SearchPreferences {
        val response = client.put("$root/me/search-preferences") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(preferences))
        }
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    suspend fun requestDiscovery(token: String): DiscoveryRun {
        val response = client.post("$root/me/discovery-runs") { bearerAuth(token) }
        return json.decodeFromString(response.expect(HttpStatusCode.Accepted).bodyAsText())
    }

    suspend fun latestDiscovery(token: String): DiscoveryRun? {
        val response = client.get("$root/me/discovery-runs/latest") { bearerAuth(token) }
        if (response.status == HttpStatusCode.NotFound) return null
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    suspend fun jobs(token: String, view: JobView, sort: JobSort = JobSort.Rank, cursor: String? = null, limit: Int = 20): JobPage {
        val response = client.get("$root/me/jobs") {
            bearerAuth(token)
            parameter("view", view.wire)
            parameter("sort", sort.wire)
            parameter("limit", limit)
            if (cursor != null) parameter("cursor", cursor)
        }
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    private fun HttpResponse.expect(expected: HttpStatusCode): HttpResponse {
        if (status != expected) throw AccountRequestFailed(status)
        return this
    }
}
