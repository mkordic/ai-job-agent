package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Plain JVM-compatible client: the backend test build compiles this file for a loopback contract test.

@Serializable
internal data class Criterion(val text: String, val importance: String) {
    companion object {
        const val MUST_HAVE = "must_have"
        const val NICE_TO_HAVE = "nice_to_have"
        const val MAX = 12
    }
}

@Serializable
internal data class SalaryExpectation(val minimum: Double, val currency: String, val period: String)

/** Self-reported requirements. salaryExpectation has no default so that null is always sent, as the contract requires. */
@Serializable
internal data class MatchingProfile(val criteria: List<Criterion>, val salaryExpectation: SalaryExpectation?)

@Serializable
internal data class AiKeyState(val status: String, val hint: String? = null)

@Serializable
internal data class AiUsage(
    val periodStart: String,
    val spentUsd: Double,
    val reservedUsd: Double,
    val remainingUsd: Double? = null,
    val calls: Int,
)

@Serializable
internal data class AiModel(
    val id: String,
    val inputUsdPerMillionTokens: Double,
    val outputUsdPerMillionTokens: Double,
    val pricesAsOf: String,
)

@Serializable
internal data class AiSettings(
    val provider: String,
    val model: String,
    val monthlyLimitUsd: Double? = null,
    val key: AiKeyState,
    val usage: AiUsage,
    val models: List<AiModel>,
)

/** A null limit disables AI calls. It has no default so that null is always sent. */
@Serializable
internal data class AiSettingsUpdate(val provider: String, val model: String, val monthlyLimitUsd: Double?)

/** Write-only. Not a data class, so the key never appears in toString, logs or crash reports. */
@Serializable
internal class AiKey(val provider: String, val apiKey: String) {
    override fun toString() = "AiKey(provider=$provider, apiKey=<redacted>)"
}

@Serializable
internal data class MatchingSummary(
    val assessed: Int,
    val notAssessable: Int,
    val remaining: Int,
    val budgetExhausted: Boolean,
    val costUsd: Double,
)

@Serializable
internal data class MatchingRun(
    val status: String,
    val trigger: String,
    val requestedAt: String,
    val finishedAt: String? = null,
    val summary: MatchingSummary? = null,
    /** The contract's failure code when [status] is failed, for example key_rejected. */
    val failure: String? = null,
)

@Serializable
private class Problem(val code: String)

/** The backend refused to start matching. [code] is the contract's Problem code, for example key_missing. */
internal class MatchingNotReady(val code: String) : Exception(code)

internal class MatchingApi(private val client: HttpClient, baseUrl: String) {
    private val root = baseUrl.trimEnd('/') + "/v1"
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun matchingProfile(token: String): MatchingProfile {
        val response = client.get("$root/me/matching-profile") { bearerAuth(token) }
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    suspend fun replaceMatchingProfile(token: String, profile: MatchingProfile): MatchingProfile {
        val response = client.put("$root/me/matching-profile") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(profile))
        }
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    suspend fun aiSettings(token: String): AiSettings {
        val response = client.get("$root/me/ai-settings") { bearerAuth(token) }
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    suspend fun updateAiSettings(token: String, update: AiSettingsUpdate): AiSettings {
        val response = client.put("$root/me/ai-settings") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(update))
        }
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    /** The response reports only the key status and its last four characters. */
    suspend fun storeAiKey(token: String, key: AiKey): AiSettings {
        val response = client.put("$root/me/ai-key") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(key))
        }
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    suspend fun deleteAiKey(token: String): AiSettings {
        val response = client.delete("$root/me/ai-key") { bearerAuth(token) }
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    /** Queues ranking of unassessed inbox jobs. Throws [MatchingNotReady] when setup is incomplete. */
    suspend fun requestMatching(token: String): MatchingRun {
        val response = client.post("$root/me/matching-runs") { bearerAuth(token) }
        if (response.status == HttpStatusCode.Conflict) {
            val body = response.bodyAsText()
            val code = try {
                json.decodeFromString<Problem>(body).code
            } catch (_: IllegalArgumentException) {
                null // Not a Problem document. Report the status alone.
            }
            if (code != null) throw MatchingNotReady(code)
        }
        return json.decodeFromString(response.expect(HttpStatusCode.Accepted).bodyAsText())
    }

    suspend fun latestMatching(token: String): MatchingRun? {
        val response = client.get("$root/me/matching-runs/latest") { bearerAuth(token) }
        if (response.status == HttpStatusCode.NotFound) return null
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    private fun HttpResponse.expect(expected: HttpStatusCode): HttpResponse {
        if (status != expected) throw AccountRequestFailed(status)
        return this
    }
}
