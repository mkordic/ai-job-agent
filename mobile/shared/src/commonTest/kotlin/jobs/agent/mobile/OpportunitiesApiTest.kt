package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlin.test.*
import kotlinx.coroutines.test.runTest

class OpportunitiesApiTest {
    private val id = "0d2f7c1e-6a4e-4a43-9e0e-2f1f7b0c1a11"
    private val jobId = "6f1c2d38-6a4e-4a43-9e0e-2f1f7b0c1a11"

    private fun record(decision: String, status: String, listing: String = "null") = """
        {
          "id": "$id", "title": "Senior Android Engineer", "companyName": "Example Co",
          "source": {"name": "Himalayas", "url": "https://himalayas.app/companies/example/jobs/android"},
          "publishedAt": "2026-12-01T10:00:00Z", "decision": "$decision", "applicationStatus": "$status",
          "createdAt": "2026-12-23T10:00:00Z", "updatedAt": "2026-12-23T11:00:00Z", "listing": $listing, "futureField": 1
        }
    """.trimIndent()

    private val live = """{"applicationUrl": "https://himalayas.app/companies/example/jobs/android?utm_source=api", "expiresAt": null}"""

    @Test
    fun everyCallUsesContractPathMethodAndBearerSession() = runTest {
        val seen = mutableListOf<String>()
        val engine = MockEngine { request ->
            assertEquals("Bearer session", request.headers[HttpHeaders.Authorization])
            val url = request.url
            val body = request.body.toByteArray().decodeToString()
            seen += "${request.method.value} ${url.encodedPath} $body".trim()
            when (request.method) {
                HttpMethod.Post -> {
                    assertEquals(ContentType.Application.Json, request.body.contentType?.withoutParameters())
                    respond(record("saved", "none", live), HttpStatusCode.Created, jsonHeaders)
                }
                HttpMethod.Patch -> {
                    assertEquals(ContentType.Application.Json, request.body.contentType?.withoutParameters())
                    if ("none" in body) respond("", HttpStatusCode.NoContent) else respond(record("saved", "applied"), headers = jsonHeaders)
                }
                else -> if (url.encodedPath.endsWith("/history")) {
                    respond("""{"items":[{"kind":"application_status","value":"applied","recordedAt":"2026-12-23T11:00:00Z"}]}""", headers = jsonHeaders)
                } else {
                    assertEquals("applications", url.parameters["view"])
                    assertEquals("5", url.parameters["limit"])
                    assertEquals("abc+/==", url.parameters["cursor"])
                    respond("""{"items":[${record("none", "offer")}],"nextCursor":"next"}""", headers = jsonHeaders)
                }
            }
        }
        HttpClient(engine).use {
            val api = OpportunitiesApi(it, "http://localhost/")
            val created = api.track("session", jobId, OpportunityChange(decision = "saved"))
            assertEquals(id, created.id)
            assertEquals("https://himalayas.app/companies/example/jobs/android?utm_source=api", created.listing?.applicationUrl)
            val applied = assertNotNull(api.change("session", id, OpportunityChange(applicationStatus = "applied")))
            assertEquals("saved" to "applied", applied.decision to applied.applicationStatus)
            assertNull(applied.listing)
            assertNull(api.change("session", id, OpportunityChange(decision = "none", applicationStatus = "none")))
            val page = api.opportunities("session", OpportunityView.Applications, cursor = "abc+/==", limit = 5)
            assertEquals("next", page.nextCursor)
            assertEquals("offer", page.items.single().applicationStatus)
            assertEquals(listOf(OpportunityEvent("application_status", "applied", "2026-12-23T11:00:00Z")), api.history("session", id))
        }
        assertEquals(
            listOf(
                """POST /v1/me/opportunities {"jobId":"$jobId","decision":"saved"}""",
                """PATCH /v1/me/opportunities/$id {"applicationStatus":"applied"}""",
                """PATCH /v1/me/opportunities/$id {"decision":"none","applicationStatus":"none"}""",
                "GET /v1/me/opportunities",
                "GET /v1/me/opportunities/$id/history",
            ),
            seen, "An untouched value is left out of the request, not sent as null",
        )
    }

    @Test
    fun failuresSurfaceTheirStatus() = runTest {
        for (status in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.NotFound, HttpStatusCode.InternalServerError)) {
            HttpClient(MockEngine { respond("", status) }).use {
                val api = OpportunitiesApi(it, "http://localhost")
                val change = OpportunityChange(decision = "saved")
                assertEquals(status, assertFailsWith<AccountRequestFailed> { api.track("session", jobId, change) }.status)
                assertEquals(status, assertFailsWith<AccountRequestFailed> { api.change("session", id, change) }.status)
                assertEquals(status, assertFailsWith<AccountRequestFailed> { api.opportunities("session", OpportunityView.Saved) }.status)
                assertEquals(status, assertFailsWith<AccountRequestFailed> { api.history("session", id) }.status)
            }
        }
    }

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
}
