package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*

class AccountApiTest {
    @Test
    fun exchangesCredentialAndSendsOnlyApplicationSessionToProfileAndLogout() = runTest {
        val profile = Profile("Alex", "Kotlin developer", "RS")
        val steps = mutableListOf<Pair<HttpMethod, String>>()
        val engine = MockEngine { request ->
            steps += request.method to request.url.encodedPath
            if (request.url.encodedPath == "/v1/sessions/google") {
                assertNull(request.headers[HttpHeaders.Authorization])
                assertEquals("""{"idToken":"fixture-id"}""", request.body.toByteArray().decodeToString())
                respond("""{"accessToken":"fixture-session","expiresAt":"2030-01-01T00:00:00Z"}""", HttpStatusCode.Created)
            } else {
                assertEquals("Bearer fixture-session", request.headers[HttpHeaders.Authorization])
                when (request.method) {
                    HttpMethod.Put -> {
                        assertEquals(profile, Json.decodeFromString(request.body.toByteArray().decodeToString()))
                        respond(Json.encodeToString(profile))
                    }
                    HttpMethod.Get -> respond("""{"displayName":null,"targetRole":null,"countryCode":null}""")
                    HttpMethod.Delete -> respond("", HttpStatusCode.NoContent)
                    else -> error("Unexpected method")
                }
            }
        }
        HttpClient(engine).use {
            val api = AccountApi(it, "http://localhost/")
            val session = api.exchange("fixture-id")
            assertEquals(Profile(null, null, null), api.profile(session.accessToken))
            assertEquals(profile, api.replace(session.accessToken, profile))
            api.revoke(session.accessToken)
        }
        assertEquals(listOf(
            HttpMethod.Post to "/v1/sessions/google", HttpMethod.Get to "/v1/me/profile",
            HttpMethod.Put to "/v1/me/profile", HttpMethod.Delete to "/v1/sessions/current",
        ), steps)
    }

    @Test
    fun expiredSessionRequiresLoginAndCanStillBeDiscarded() = runTest {
        HttpClient(MockEngine { respond("", HttpStatusCode.Unauthorized) }).use {
            val api = AccountApi(it, "http://localhost")
            assertEquals(HttpStatusCode.Unauthorized, assertFailsWith<AccountRequestFailed> { api.profile("expired") }.status)
            api.revoke("expired")
        }
    }
}
