package jobs.agent

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import jobs.agent.health.healthRoutes
import jobs.agent.identity.GoogleIdentityVerifier
import jobs.agent.identity.identityRoutes
import jobs.agent.infrastructure.ServiceDependencies

fun main() {
    val services = ServiceDependencies.fromEnvironment()
    services.migrate()
    embeddedServer(
        CIO,
        host = System.getenv("HTTP_HOST") ?: "127.0.0.1",
        port = System.getenv("HTTP_PORT")?.toInt() ?: 8080,
    ) {
        healthRoutes(services::isReady)
        identityRoutes(GoogleIdentityVerifier.configured(), services.accounts)
    }.start(wait = true)
}
