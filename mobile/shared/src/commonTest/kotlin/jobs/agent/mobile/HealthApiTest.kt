package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

class HealthApiTest {
    private suspend fun checkResponse(code: HttpStatusCode, body: String): BackendStatus {
        val engine = MockEngine { request ->
            assertEquals("/health/ready", request.url.encodedPath)
            respond(body, code)
        }
        return HttpClient(engine).use { HealthApi(it, "http://localhost:8080/").check() }
    }

    @Test
    fun readyResponse() = runTest {
        assertEquals(BackendStatus.Ready, checkResponse(HttpStatusCode.OK, """{"status":"ready"}"""))
    }

    @Test
    fun unavailableResponse() = runTest {
        assertEquals(BackendStatus.DependenciesUnavailable,
            checkResponse(HttpStatusCode.ServiceUnavailable, """{"status":"unavailable"}"""))
    }

    @Test
    fun inconsistentOrMalformedResponse() = runTest {
        assertEquals(BackendStatus.InvalidResponse, checkResponse(HttpStatusCode.OK, """{"status":"unavailable"}"""))
        assertEquals(BackendStatus.InvalidResponse, checkResponse(HttpStatusCode.OK, "<html/>"))
    }

    @Test
    fun disconnected() = runTest {
        HttpClient(MockEngine { throw kotlinx.io.IOException("disconnected") }).use {
            assertEquals(BackendStatus.Unreachable, HealthApi(it, "http://localhost:8080").check())
        }
    }
}
