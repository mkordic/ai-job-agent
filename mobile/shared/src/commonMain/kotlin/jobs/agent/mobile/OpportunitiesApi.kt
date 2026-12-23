package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Plain JVM-compatible client: the backend test build compiles this file for a loopback contract test.

internal enum class Decision(val wire: String) {
    None("none"), Saved("saved"), Shortlisted("shortlisted"), Dismissed("dismissed")
}

/** Set by the user by hand. Recording a status never sends an application. */
internal enum class ApplicationStatus(val wire: String) {
    None("none"), Applied("applied"), Interview("interview"), Offer("offer"), Rejected("rejected"), Withdrawn("withdrawn")
}

/** Omitted values stay as they are. The value none undoes the earlier one. */
@Serializable
internal data class OpportunityChange(val decision: String? = null, val applicationStatus: String? = null)

@Serializable
private class NewOpportunity(val jobId: String, val decision: String? = null, val applicationStatus: String? = null)

/** Present only while the source posting is live. */
@Serializable
internal data class LiveListing(val applicationUrl: String, val expiresAt: String? = null)

/** The user's own record of a job. It stays after the source posting is gone. */
@Serializable
internal data class Opportunity(
    val id: String,
    val title: String,
    val companyName: String,
    val source: SourceAttribution,
    val publishedAt: String,
    val decision: String,
    val applicationStatus: String,
    val createdAt: String,
    val updatedAt: String,
    val listing: LiveListing? = null,
)

@Serializable
internal data class OpportunityPage(val items: List<Opportunity>, val nextCursor: String? = null)

@Serializable
internal data class OpportunityEvent(val kind: String, val value: String, val recordedAt: String)

@Serializable
private class OpportunityHistory(val items: List<OpportunityEvent>)

internal enum class OpportunityView(val wire: String) {
    Saved("saved"), Shortlisted("shortlisted"), Applications("applications"), Dismissed("dismissed")
}

internal class OpportunitiesApi(private val client: HttpClient, baseUrl: String) {
    private val root = baseUrl.trimEnd('/') + "/v1/me/opportunities"
    // Null properties are left out, so an omitted value is never sent as an undo.
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    /** Creates the record for a job from the inbox or filtered view, or changes the existing one. */
    suspend fun track(token: String, jobId: String, change: OpportunityChange): Opportunity {
        val response = client.post(root) {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(NewOpportunity(jobId, change.decision, change.applicationStatus)))
        }
        return json.decodeFromString(response.expect(HttpStatusCode.OK, HttpStatusCode.Created).bodyAsText())
    }

    /** Null when nothing was left to track and the backend deleted the record. */
    suspend fun change(token: String, id: String, change: OpportunityChange): Opportunity? {
        val response = client.patch("$root/$id") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(change))
        }
        if (response.status == HttpStatusCode.NoContent) return null
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    suspend fun opportunities(token: String, view: OpportunityView, cursor: String? = null, limit: Int = 20): OpportunityPage {
        val response = client.get(root) {
            bearerAuth(token)
            parameter("view", view.wire)
            parameter("limit", limit)
            if (cursor != null) parameter("cursor", cursor)
        }
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    /** Newest first. */
    suspend fun history(token: String, id: String): List<OpportunityEvent> {
        val response = client.get("$root/$id/history") { bearerAuth(token) }
        return json.decodeFromString<OpportunityHistory>(response.expect(HttpStatusCode.OK).bodyAsText()).items
    }

    private fun HttpResponse.expect(vararg expected: HttpStatusCode): HttpResponse {
        if (status !in expected) throw AccountRequestFailed(status)
        return this
    }
}
