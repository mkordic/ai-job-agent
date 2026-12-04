package jobs.agent

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import jobs.agent.health.healthRoutes
import kotlin.test.Test
import kotlin.test.assertEquals

class HealthRoutesTest {
    @Test
    fun livenessDoesNotQueryStorage() = testApplication {
        application { healthRoutes { error("Liveness accessed storage") } }
        val response = client.get("/health/live")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(ContentType.Application.Json, response.contentType()?.withoutParameters())
        assertEquals("""{"status":"live"}""", response.bodyAsText())
    }

    @Test
    fun readinessReflectsDependencyRecovery() = testApplication {
        var ready = false
        application { healthRoutes { ready } }
        val unavailable = client.get("/health/ready")
        assertEquals(HttpStatusCode.ServiceUnavailable, unavailable.status)
        assertEquals("""{"status":"unavailable"}""", unavailable.bodyAsText())

        ready = true
        val recovered = client.get("/health/ready")
        assertEquals(HttpStatusCode.OK, recovered.status)
        assertEquals("""{"status":"ready"}""", recovered.bodyAsText())
    }
}
