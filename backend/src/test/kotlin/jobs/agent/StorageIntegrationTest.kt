package jobs.agent

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import jobs.agent.health.healthRoutes
import jobs.agent.infrastructure.ServiceDependencies
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import redis.embedded.RedisServer

class StorageIntegrationTest {
    @Test
    fun migrationAndReadinessUseRealStorage() {
        val redisPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val redis = RedisServer.builder().port(redisPort)
            .setting("bind 127.0.0.1").setting("save \"\"").build()
        EmbeddedPostgres.builder().setServerConfig("listen_addresses", "127.0.0.1").start().use { pg ->
            val services = ServiceDependencies(pg.postgresDatabase, "127.0.0.1", redisPort)
            services.migrate()
            services.migrate()
            pg.postgresDatabase.connection.use { db ->
                db.createStatement().use { statement ->
                    statement.executeQuery("INSERT INTO app_user DEFAULT VALUES RETURNING id, created_at").use {
                        assertTrue(it.next())
                        assertTrue(it.getString("id").isNotEmpty())
                        assertTrue(it.getTimestamp("created_at") != null)
                    }
                }
            }
            val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) { healthRoutes(services::isReady) }.start()
            try {
                val port = runBlocking { server.engine.resolvedConnectors().single().port }
                val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/health/ready"))
                    .timeout(Duration.ofSeconds(5)).build()
                HttpClient.newHttpClient().use { client ->
                    fun readiness() = client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()
                    assertEquals(503, readiness())
                    redis.start()
                    try {
                        assertEquals(200, readiness())
                    } finally {
                        redis.stop()
                    }
                    assertEquals(503, readiness())
                }
            } finally {
                server.stop(0, 2000)
            }
        }
    }
}
