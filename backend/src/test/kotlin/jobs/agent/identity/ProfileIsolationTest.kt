package jobs.agent.identity

import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import jobs.agent.infrastructure.PostgresAccounts
import kotlinx.serialization.json.*
import org.flywaydb.core.Flyway
import java.security.MessageDigest
import java.time.Instant
import kotlin.test.*

class ProfileIsolationTest {
    private val path = "/v1/me/profile"
    private val google = GoogleFixture()

    @Test
    fun profilesAndRevocationRemainScopedAcrossTwoUsersAndRepeatLogin() {
        EmbeddedPostgres.builder().setServerConfig("listen_addresses", "127.0.0.1").start().use { pg ->
            val db = pg.postgresDatabase
            Flyway.configure().dataSource(db).load().migrate()
            testApplication {
                application { identityRoutes(google.verifier, PostgresAccounts(db), SignInPolicy.Open) }
                val a = client.signIn(google.token("user-a"))
                val b = client.signIn(google.token("user-b"))
                val empty = Profile(null, null, null)
                val alice = Profile("Alice", "Mobile developer", "RS")
                val bob = Profile("Bob", "Designer", "IT")

                assertEquals(empty, client.read(a))
                assertEquals(empty, client.read(b))
                assertEquals(alice, client.save(a, alice))
                assertEquals(empty, client.read(b))
                assertEquals(bob, client.save(b, bob))
                assertEquals(alice, client.read(a))

                val aliceId = db.connection.use { connection ->
                    connection.prepareStatement("SELECT id FROM app_user WHERE identity_subject = ?").use { stmt ->
                        stmt.setString(1, "user-a")
                        stmt.executeQuery().use { rows -> check(rows.next()); rows.getString("id") }
                    }
                }
                assertEquals(bob, client.get("$path?userId=$aliceId") { bearerAuth(b) }.asProfile())
                val foreignSelector = client.put(path) {
                    bearerAuth(b)
                    contentType(ContentType.Application.Json)
                    setBody("""{"displayName":"Changed","targetRole":null,"countryCode":null,"userId":"$aliceId"}""")
                }
                assertEquals(HttpStatusCode.BadRequest, foreignSelector.status)
                assertEquals(alice, client.read(a))
                assertEquals(bob, client.read(b))

                val a2 = client.signIn(google.token("user-a") { issuer("accounts.google.com") })
                assertTrue(a != a2)
                assertEquals(alice, client.read(a2))
                assertEquals(HttpStatusCode.NoContent, client.delete("/v1/sessions/current") { bearerAuth(a) }.status)
                assertEquals(HttpStatusCode.Unauthorized, client.get(path) { bearerAuth(a) }.status)
                assertEquals(HttpStatusCode.Unauthorized, client.write(a, empty).status)
                assertEquals(alice, client.read(a2))
                assertEquals(bob, client.read(b))

                db.connection.use { connection ->
                    connection.prepareStatement("UPDATE app_session SET expires_at = now() WHERE token_digest = ?").use {
                        it.setBytes(1, MessageDigest.getInstance("SHA-256").digest(b.toByteArray()))
                        assertEquals(1, it.executeUpdate())
                    }
                }
                assertEquals(HttpStatusCode.Unauthorized, client.get(path) { bearerAuth(b) }.status)
                assertEquals(HttpStatusCode.Unauthorized, client.write(b, alice).status)
                val b2 = client.signIn(google.token("user-b"))
                assertEquals(bob, client.read(b2))
                assertEquals(empty, client.save(a2, empty))
            }
        }
    }

    @Test
    fun unauthenticatedRequestsAndInvalidInputsCannotCreateOrChangeProfiles() {
        EmbeddedPostgres.builder().setServerConfig("listen_addresses", "127.0.0.1").start().use { pg ->
            Flyway.configure().dataSource(pg.postgresDatabase).load().migrate()
            testApplication {
                application { identityRoutes(google.verifier, PostgresAccounts(pg.postgresDatabase), SignInPolicy.Open) }
                assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
                val rejected = client.post("/v1/sessions/google") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"idToken":"invalid"}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, rejected.status)
                val a = client.signIn(google.token("user"))
                for (invalid in listOf(Profile(" ", null, null), Profile(null, "x".repeat(121), null), Profile(null, null, "ZZ"))) {
                    assertEquals(HttpStatusCode.BadRequest, client.write(a, invalid).status)
                }
                assertEquals(Profile(null, null, null), client.read(a))
                val oversized = client.post("/v1/sessions/google") {
                    contentType(ContentType.Application.Json)
                    setBody(" ".repeat(17_000))
                }
                assertEquals(HttpStatusCode.PayloadTooLarge, oversized.status)
            }
        }
    }

    private suspend fun HttpClient.signIn(idToken: String): String {
        val response = post("/v1/sessions/google") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("idToken", idToken) }.toString())
        }
        assertEquals(HttpStatusCode.Created, response.status)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        val session = Json.decodeFromString<Session>(response.bodyAsText())
        assertTrue(session.accessToken.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertTrue(Instant.parse(session.expiresAt) > Instant.now())
        return session.accessToken
    }

    private suspend fun HttpClient.read(token: String) = get(path) { bearerAuth(token) }.asProfile()

    private suspend fun HttpClient.write(token: String, profile: Profile) = put(path) {
        bearerAuth(token)
        contentType(ContentType.Application.Json)
        setBody(Json.encodeToString(profile))
    }

    private suspend fun HttpClient.save(token: String, profile: Profile) = write(token, profile).asProfile()

    private suspend fun HttpResponse.asProfile(): Profile {
        assertEquals(HttpStatusCode.OK, status)
        return Json.decodeFromString(bodyAsText())
    }
}
