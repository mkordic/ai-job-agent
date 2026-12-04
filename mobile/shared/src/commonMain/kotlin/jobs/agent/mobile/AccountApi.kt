package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal class AppSession(val accessToken: String, val expiresAt: String)

@Serializable
internal data class Profile(val displayName: String?, val targetRole: String?, val countryCode: String?)

@Serializable
private class GoogleExchange(val idToken: String)

internal class AccountRequestFailed(val status: HttpStatusCode) : Exception()

internal class AccountApi(private val client: HttpClient, baseUrl: String) {
    private val root = baseUrl.trimEnd('/') + "/v1"
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun exchange(idToken: String): AppSession {
        val response = client.post("$root/sessions/google") {
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(GoogleExchange(idToken)))
        }
        return json.decodeFromString(response.expect(HttpStatusCode.Created).bodyAsText())
    }

    suspend fun profile(token: String): Profile {
        val response = client.get("$root/me/profile") { bearerAuth(token) }
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    suspend fun replace(token: String, profile: Profile): Profile {
        val response = client.put("$root/me/profile") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(profile))
        }
        return json.decodeFromString(response.expect(HttpStatusCode.OK).bodyAsText())
    }

    suspend fun revoke(token: String) {
        val response = client.delete("$root/sessions/current") { bearerAuth(token) }
        if (response.status != HttpStatusCode.Unauthorized) response.expect(HttpStatusCode.NoContent)
    }

    private fun HttpResponse.expect(expected: HttpStatusCode): HttpResponse {
        if (status != expected) throw AccountRequestFailed(status)
        return this
    }
}
