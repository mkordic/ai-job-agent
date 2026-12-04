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
    val provenance: String,
)

@Serializable
internal data class FilterReason(val code: String, val blocking: Boolean, val detail: String)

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
)

@Serializable
internal data class JobPage(val items: List<JobCard>, val nextCursor: String? = null)

internal enum class JobView(val wire: String) { Inbox("inbox"), Filtered("filtered") }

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

    suspend fun jobs(token: String, view: JobView, cursor: String? = null, limit: Int = 20): JobPage {
        val response = client.get("$root/me/jobs") {
            bearerAuth(token)
            parameter("view", view.wire)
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
