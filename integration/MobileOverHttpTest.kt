package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import jobs.agent.identity.GoogleFixture
import jobs.agent.identity.identityRoutes
import jobs.agent.infrastructure.PostgresAccounts
import kotlinx.coroutines.runBlocking
import org.flywaydb.core.Flyway
import kotlin.test.*

class MobileOverHttpTest {
    @Test
    fun twoAccountsOverLoopback() = runBlocking {
        EmbeddedPostgres.builder().setServerConfig("listen_addresses", "127.0.0.1").start().use { pg ->
            Flyway.configure().dataSource(pg.postgresDatabase).load().migrate()
            val google = GoogleFixture()
            val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                identityRoutes(google.verifier, PostgresAccounts(pg.postgresDatabase))
            }.start()
            try {
                val port = server.engine.resolvedConnectors().single().port
                HttpClient(ClientCIO).use { http ->
                    val api = AccountApi(http, "http://127.0.0.1:$port")
                    val first = api.exchange(google.token("user-one")).accessToken
                    val second = api.exchange(google.token("user-two")).accessToken
                    val p1 = Profile("First", "Developer", "RS")
                    val p2 = Profile("Second", "Analyst", "GB")
                    api.replace(first, p1)
                    assertEquals(Profile(null, null, null), api.profile(second))
                    api.replace(second, p2)
                    assertEquals(p1, api.profile(first))
                    assertEquals(p2, api.profile(second))
                    api.revoke(first)
                    assertEquals(HttpStatusCode.Unauthorized, assertFailsWith<AccountRequestFailed> { api.profile(first) }.status)
                    assertEquals(p2, api.profile(second))
                }
            } finally {
                server.stop(0, 2000)
            }
        }
    }
}
