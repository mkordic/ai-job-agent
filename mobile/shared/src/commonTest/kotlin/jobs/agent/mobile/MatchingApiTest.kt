package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class MatchingApiTest {
    private val settingsFixture = """
        {
          "provider": "anthropic",
          "model": "claude-opus-5-5",
          "monthlyLimitUsd": 5.0,
          "key": {"status": "active", "hint": "abcd"},
          "usage": {"periodStart": "2026-12-01", "spentUsd": 0.032, "reservedUsd": 0, "remainingUsd": 4.968, "calls": 2},
          "models": [
            {"id": "claude-opus-5-5", "inputUsdPerMillionTokens": 4, "outputUsdPerMillionTokens": 20, "pricesAsOf": "2026-11-03"},
            {"id": "claude-haiku-5-5", "inputUsdPerMillionTokens": 0.1, "outputUsdPerMillionTokens": 0.5, "pricesAsOf": "2026-11-03"}
          ],
          "futureField": true
        }
    """.trimIndent()

    private val runFixture = """
        {"status":"succeeded","trigger":"after_discovery","requestedAt":"2026-12-04T10:00:00Z","finishedAt":"2026-12-04T10:01:00Z",
         "summary":{"assessed":3,"notAssessable":1,"remaining":0,"budgetExhausted":false,"costUsd":0.032},"failure":null}
    """.trimIndent()

    @Test
    fun everyCallUsesContractPathMethodBodyAndBearerSession() = runTest {
        val profile = MatchingProfile(
            listOf(Criterion("Kotlin", Criterion.MUST_HAVE), Criterion("Fully remote", Criterion.NICE_TO_HAVE)),
            SalaryExpectation(80000.0, "EUR", "annual"),
        )
        val seen = mutableListOf<String>()
        val bodies = mutableListOf<JsonObject>()
        val engine = MockEngine { request ->
            assertEquals("Bearer session", request.headers[HttpHeaders.Authorization])
            val path = request.url.encodedPath
            seen += "${request.method.value} $path"
            if (request.method == HttpMethod.Put) {
                assertEquals(ContentType.Application.Json, request.body.contentType?.withoutParameters())
                bodies += Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            }
            when (request.method to path) {
                HttpMethod.Get to "/v1/me/matching-profile" ->
                    respond("""{"criteria":[],"salaryExpectation":null}""", headers = jsonHeaders)
                HttpMethod.Put to "/v1/me/matching-profile" -> respond(bodies.last().toString(), headers = jsonHeaders)
                HttpMethod.Get to "/v1/me/ai-settings",
                HttpMethod.Put to "/v1/me/ai-settings",
                HttpMethod.Put to "/v1/me/ai-key",
                HttpMethod.Delete to "/v1/me/ai-key" -> respond(settingsFixture, headers = jsonHeaders)
                HttpMethod.Post to "/v1/me/matching-runs" -> respond(
                    """{"status":"queued","trigger":"on_demand","requestedAt":"2026-12-04T10:00:00Z","finishedAt":null,"summary":null}""",
                    HttpStatusCode.Accepted, jsonHeaders,
                )
                HttpMethod.Get to "/v1/me/matching-runs/latest" -> respond(runFixture, headers = jsonHeaders)
                else -> error("Unexpected ${request.method.value} $path")
            }
        }
        HttpClient(engine).use {
            val api = MatchingApi(it, "http://localhost/")
            assertEquals(MatchingProfile(emptyList(), null), api.matchingProfile("session"))
            assertEquals(profile, api.replaceMatchingProfile("session", profile))
            api.replaceMatchingProfile("session", MatchingProfile(emptyList(), null))
            assertEquals(JsonNull, bodies.last()["salaryExpectation"], "A cleared expectation is sent as an explicit null")

            val settings = api.aiSettings("session")
            assertEquals(5.0, settings.monthlyLimitUsd)
            assertEquals(AiKeyState("active", "abcd"), settings.key)
            assertEquals(AiUsage("2026-12-01", 0.032, 0.0, 4.968, 2), settings.usage)
            assertEquals(listOf("claude-opus-5-5", "claude-haiku-5-5"), settings.models.map { it.id })

            api.updateAiSettings("session", AiSettingsUpdate("anthropic", "claude-haiku-5-5", null))
            assertEquals("claude-haiku-5-5", bodies.last()["model"]!!.jsonPrimitive.content)
            assertEquals(JsonNull, bodies.last()["monthlyLimitUsd"], "Turning AI off is sent as an explicit null")

            val key = AiKey("anthropic", "sk-ant-test-mobile-key-0001")
            api.storeAiKey("session", key)
            assertEquals("sk-ant-test-mobile-key-0001", bodies.last()["apiKey"]!!.jsonPrimitive.content)
            assertEquals("anthropic", bodies.last()["provider"]!!.jsonPrimitive.content)
            assertFalse("sk-ant" in key.toString(), "The key never appears in toString")
            api.deleteAiKey("session")

            val queued = api.requestMatching("session")
            assertEquals("queued", queued.status)
            assertNull(queued.summary)
            val latest = assertNotNull(api.latestMatching("session"))
            assertEquals("after_discovery", latest.trigger)
            assertEquals(MatchingSummary(3, 1, 0, false, 0.032), latest.summary)
            assertNull(latest.failure)
        }
        assertEquals(
            listOf(
                "GET /v1/me/matching-profile", "PUT /v1/me/matching-profile", "PUT /v1/me/matching-profile",
                "GET /v1/me/ai-settings", "PUT /v1/me/ai-settings", "PUT /v1/me/ai-key", "DELETE /v1/me/ai-key",
                "POST /v1/me/matching-runs", "GET /v1/me/matching-runs/latest",
            ),
            seen,
        )
    }

    @Test
    fun setupProblemsCarryTheirCodeAndOtherFailuresTheirStatus() = runTest {
        var conflictBody = """{"code":"key_missing"}"""
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/me/matching-runs/latest" -> respond("", HttpStatusCode.NotFound)
                "/v1/me/matching-runs" -> respond(conflictBody, HttpStatusCode.Conflict, jsonHeaders)
                "/v1/me/ai-key" -> respond("", HttpStatusCode.ServiceUnavailable)
                "/v1/me/ai-settings" -> respond("", HttpStatusCode.BadRequest)
                else -> respond("", HttpStatusCode.Unauthorized)
            }
        }
        HttpClient(engine).use {
            val api = MatchingApi(it, "http://localhost")
            assertNull(api.latestMatching("session"))
            assertEquals("key_missing", assertFailsWith<MatchingNotReady> { api.requestMatching("session") }.code)
            conflictBody = "not a problem document"
            assertEquals(HttpStatusCode.Conflict, assertFailsWith<AccountRequestFailed> { api.requestMatching("session") }.status)
            assertEquals(
                HttpStatusCode.ServiceUnavailable,
                assertFailsWith<AccountRequestFailed> { api.storeAiKey("session", AiKey("anthropic", "sk-ant-test-mobile-key-0001")) }.status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                assertFailsWith<AccountRequestFailed> { api.updateAiSettings("session", AiSettingsUpdate("anthropic", "x", 0.001)) }.status,
            )
            assertEquals(HttpStatusCode.Unauthorized, assertFailsWith<AccountRequestFailed> { api.matchingProfile("expired") }.status)
        }
    }

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
}
