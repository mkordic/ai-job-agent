package jobs.agent.health

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing

fun Application.healthRoutes(isReady: suspend () -> Boolean) {
    routing {
        get("/health/live") {
            call.respondText("""{"status":"live"}""", ContentType.Application.Json)
        }
        get("/health/ready") {
            if (isReady()) {
                call.respondText("""{"status":"ready"}""", ContentType.Application.Json)
            } else {
                call.respondText("""{"status":"unavailable"}""", ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
            }
        }
    }
}
