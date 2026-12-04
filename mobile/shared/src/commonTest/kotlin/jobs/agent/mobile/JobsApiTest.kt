package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlin.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

class JobsApiTest {
    private val pageFixture = """
        {
          "items": [
            {
              "id": "6f1c2d38-6a4e-4a43-9e0e-2f1f7b0c1a11",
              "title": "Senior Android Engineer",
              "companyName": "Example Co",
              "excerpt": "Build the Android app.",
              "applicationUrl": "https://himalayas.app/companies/example/jobs/android?utm_source=api",
              "source": {"name": "Himalayas", "url": "https://himalayas.app/companies/example/jobs/android"},
              "employmentType": "Full Time",
              "seniority": ["Senior"],
              "salary": {"min": 80000, "max": 100000.5, "currency": "USD", "period": "annual", "provenance": "listing"},
              "locationRestrictions": [],
              "publishedAt": "2026-12-01T10:00:00Z",
              "expiresAt": "2027-01-01T10:00:00Z",
              "reasons": [],
              "match": {
                "status": "assessed",
                "score": 83,
                "criteria": [
                  {"text": "Kotlin", "importance": "must_have", "verdict": "met", "evidence": "Build the Android app."},
                  {"text": "Fully remote", "importance": "nice_to_have", "verdict": "unknown", "evidence": null}
                ],
                "salary": null,
                "inputTruncated": false,
                "model": "claude-opus-5-5",
                "assessedAt": "2026-12-04T10:02:00Z",
                "futureField": 1
              },
              "futureField": "ignored"
            },
            {
              "id": "0b7a6a8e-8a2f-4c7e-9b16-3cbe5e0b9f22",
              "title": "iOS Developer",
              "companyName": "Pay Bank",
              "excerpt": "Mobile banking.",
              "applicationUrl": "https://himalayas.app/companies/paybank/jobs/ios",
              "source": {"name": "Himalayas", "url": "https://himalayas.app/companies/paybank/jobs/ios"},
              "employmentType": null,
              "seniority": [],
              "salary": null,
              "locationRestrictions": ["United States"],
              "publishedAt": "2026-11-30T10:00:00Z",
              "expiresAt": null,
              "reasons": [
                {"code": "location_not_eligible", "blocking": true, "detail": "Restricted to United States"},
                {"code": "salary_undisclosed", "blocking": false, "detail": "Salary not disclosed"},
                {"code": "must_have_not_met", "blocking": true, "detail": "\"Kotlin\" is not met. The posting says: \"Swift only\""}
              ],
              "match": {
                "status": "assessed",
                "score": 0,
                "criteria": [{"text": "Kotlin", "importance": "must_have", "verdict": "not_met", "evidence": "Swift only"}],
                "salary": {"min": 5000, "max": null, "currency": "USD", "period": "monthly", "provenance": "ai_extracted", "evidence": "USD 5,000 per month"},
                "inputTruncated": true,
                "model": "claude-opus-5-5",
                "assessedAt": "2026-12-04T10:03:00Z"
              }
            }
          ],
          "nextCursor": "abc+/=="
        }
    """.trimIndent()

    @Test
    fun everyCallUsesContractPathMethodAndBearerSession() = runTest {
        val preferences = SearchPreferences(listOf("android developer"), listOf("fintech"))
        val seen = mutableListOf<String>()
        val engine = MockEngine { request ->
            assertEquals("Bearer session", request.headers[HttpHeaders.Authorization])
            val url = request.url
            seen += "${request.method.value} ${url.encodedPath}"
            when (request.method to url.encodedPath) {
                HttpMethod.Get to "/v1/me/search-preferences" ->
                    respond("""{"searchTerms":[],"excludedTerms":[]}""", headers = jsonHeaders)
                HttpMethod.Put to "/v1/me/search-preferences" -> {
                    assertEquals(ContentType.Application.Json, request.body.contentType?.withoutParameters())
                    val sent = Json.decodeFromString<SearchPreferences>(request.body.toByteArray().decodeToString())
                    assertEquals(preferences, sent)
                    respond(Json.encodeToString(sent), headers = jsonHeaders)
                }
                HttpMethod.Post to "/v1/me/discovery-runs" -> respond(
                    """{"status":"queued","trigger":"on_demand","requestedAt":"2026-12-04T10:00:00Z","finishedAt":null,"summary":null}""",
                    HttpStatusCode.Accepted, jsonHeaders,
                )
                HttpMethod.Get to "/v1/me/discovery-runs/latest" -> respond(
                    """{"status":"succeeded","trigger":"scheduled","requestedAt":"2026-12-04T10:00:00Z",""" +
                        """"finishedAt":"2026-12-04T10:01:00Z","summary":{"fetched":40,"newJobs":3,"inbox":2,"filtered":1}}""",
                    headers = jsonHeaders,
                )
                HttpMethod.Get to "/v1/me/jobs" -> {
                    if (url.parameters["cursor"] == null) {
                        assertEquals("inbox", url.parameters["view"])
                        assertEquals("rank", url.parameters["sort"])
                        assertEquals("20", url.parameters["limit"])
                    } else {
                        assertEquals("filtered", url.parameters["view"])
                        assertEquals("recent", url.parameters["sort"])
                        assertEquals("5", url.parameters["limit"])
                        assertEquals("abc+/==", url.parameters["cursor"])
                        assertTrue("cursor=abc%2B%2F%3D%3D" in url.encodedQuery)
                    }
                    respond(pageFixture, headers = jsonHeaders)
                }
                else -> error("Unexpected ${request.method.value} ${url.encodedPath}")
            }
        }
        HttpClient(engine).use {
            val api = JobsApi(it, "http://localhost/")
            assertEquals(SearchPreferences(emptyList(), emptyList()), api.searchPreferences("session"))
            assertEquals(preferences, api.replaceSearchPreferences("session", preferences))
            val queued = api.requestDiscovery("session")
            assertEquals("queued", queued.status)
            assertEquals("on_demand", queued.trigger)
            assertNull(queued.summary)
            val latest = assertNotNull(api.latestDiscovery("session"))
            assertEquals(DiscoverySummary(40, 3, 2, 1), latest.summary)
            assertEquals("2026-12-04T10:01:00Z", latest.finishedAt)

            val page = api.jobs("session", JobView.Inbox)
            assertEquals("abc+/==", page.nextCursor)
            assertEquals(2, page.items.size)
            val first = page.items[0]
            assertEquals(Salary(80000.0, 100000.5, "USD", "annual", "listing"), first.salary)
            assertEquals(SourceAttribution("Himalayas", "https://himalayas.app/companies/example/jobs/android"), first.source)
            assertEquals(listOf("Senior"), first.seniority)
            assertTrue(first.locationRestrictions.isEmpty())
            val match = assertNotNull(first.match)
            assertEquals(83, match.score)
            assertEquals(
                listOf(
                    CriterionResult("Kotlin", "must_have", "met", "Build the Android app."),
                    CriterionResult("Fully remote", "nice_to_have", "unknown", null),
                ),
                match.criteria,
            )
            assertNull(match.salary)
            val second = page.items[1]
            assertNull(second.salary)
            assertNull(second.employmentType)
            assertNull(second.expiresAt)
            assertEquals(listOf("United States"), second.locationRestrictions)
            assertEquals(
                listOf(
                    FilterReason("location_not_eligible", true, "Restricted to United States"),
                    FilterReason("salary_undisclosed", false, "Salary not disclosed"),
                    FilterReason("must_have_not_met", true, "\"Kotlin\" is not met. The posting says: \"Swift only\""),
                ),
                second.reasons,
            )
            val extracted = assertNotNull(second.match).salary
            assertEquals(Salary(5000.0, null, "USD", "monthly", "ai_extracted", "USD 5,000 per month"), extracted)
            assertTrue(second.match!!.inputTruncated)
            api.jobs("session", JobView.Filtered, JobSort.Recent, cursor = "abc+/==", limit = 5)
        }
        assertEquals(
            listOf(
                "GET /v1/me/search-preferences", "PUT /v1/me/search-preferences", "POST /v1/me/discovery-runs",
                "GET /v1/me/discovery-runs/latest", "GET /v1/me/jobs", "GET /v1/me/jobs",
            ),
            seen,
        )
    }

    @Test
    fun missingRunIsNullAndConflictOrExpiredSessionSurfaceStatus() = runTest {
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/me/discovery-runs/latest" -> respond("", HttpStatusCode.NotFound)
                "/v1/me/discovery-runs" -> respond("", HttpStatusCode.Conflict)
                else -> respond("", HttpStatusCode.Unauthorized)
            }
        }
        HttpClient(engine).use {
            val api = JobsApi(it, "http://localhost")
            assertNull(api.latestDiscovery("session"))
            assertEquals(HttpStatusCode.Conflict, assertFailsWith<AccountRequestFailed> { api.requestDiscovery("session") }.status)
            assertEquals(HttpStatusCode.Unauthorized, assertFailsWith<AccountRequestFailed> { api.jobs("expired", JobView.Inbox) }.status)
            assertEquals(HttpStatusCode.Unauthorized, assertFailsWith<AccountRequestFailed> { api.searchPreferences("expired") }.status)
            assertEquals(
                HttpStatusCode.Unauthorized,
                assertFailsWith<AccountRequestFailed> {
                    api.replaceSearchPreferences("expired", SearchPreferences(emptyList(), emptyList()))
                }.status,
            )
        }
    }

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
}
