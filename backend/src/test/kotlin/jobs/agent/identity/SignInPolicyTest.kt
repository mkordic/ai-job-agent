package jobs.agent.identity

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import jobs.agent.infrastructure.PostgresAccounts
import kotlin.test.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.flywaydb.core.Flyway

/** A single-user deployment admits only invited Google accounts, identified by their verified email. */
class SignInPolicyTest {
    private val google = GoogleFixture()

    private fun identity(email: String?) = VerifiedIdentity("https://accounts.google.com", "subject", email)

    @Test
    fun theAllowlistMatchesVerifiedEmailsOnly() {
        val policy = SignInPolicy.fromSetting(" Owner@Example.invalid , second@example.invalid")
        assertTrue(policy.admits(identity("owner@example.invalid")))
        assertTrue(policy.admits(identity("SECOND@example.invalid")))
        assertFalse(policy.admits(identity("other@example.invalid")))
        assertFalse(policy.admits(identity(null)), "An unverified or missing email is never admitted")
        assertSame(SignInPolicy.Open, SignInPolicy.fromSetting(null))
        assertSame(SignInPolicy.Open, SignInPolicy.fromSetting("  "))
        for (malformed in listOf(",", "owner", "@example.invalid", "owner@", "a".repeat(320) + "@x.invalid")) {
            assertFailsWith<IllegalArgumentException>(malformed) { SignInPolicy.fromSetting(malformed) }
        }
    }

    @Test
    fun theVerifierPassesOnlyAddressesGoogleIsAuthoritativeFor() {
        fun email(address: String, customize: com.nimbusds.jwt.JWTClaimsSet.Builder.() -> Unit) =
            google.verifier.verify(google.token("user") { claim("email", address); customize() })?.email
        // Gmail and Workspace (hd matches the domain) addresses are vouched for by Google.
        assertEquals("job.agent.owner@gmail.com", email("job.agent.owner@gmail.com") { claim("email_verified", true) })
        assertEquals("job.agent.owner@gmail.com", email("job.agent.owner@gmail.com") { claim("email_verified", "true") })
        assertEquals("owner@example.invalid", email("owner@example.invalid") { claim("email_verified", true); claim("hd", "example.invalid") })
        // Unverified, or verified once for an address Google does not host, which may have changed hands since.
        assertNull(email("job.agent.owner@gmail.com") { claim("email_verified", false) })
        assertNull(email("job.agent.owner@gmail.com") { })
        assertNull(email("owner@example.invalid") { claim("email_verified", true) })
        assertNull(email("owner@example.invalid") { claim("email_verified", true); claim("hd", "other.invalid") })
    }

    @Test
    fun uninvitedAccountsGetNoSessionAndNoAccount() {
        EmbeddedPostgres.builder().setServerConfig("listen_addresses", "127.0.0.1").start().use { pg ->
            val db = pg.postgresDatabase
            Flyway.configure().dataSource(db).load().migrate()
            testApplication {
                application { identityRoutes(google.verifier, PostgresAccounts(db), SignInPolicy.invited(listOf("owner@example.invalid"))) }
                suspend fun exchange(subject: String, email: String, verified: Boolean) = client.post("/v1/sessions/google") {
                    contentType(ContentType.Application.Json)
                    setBody(buildJsonObject {
                        put("idToken", google.token(subject) {
                            claim("email", email)
                            claim("email_verified", verified)
                            claim("hd", "example.invalid")
                        })
                    }.toString())
                }.status

                assertEquals(HttpStatusCode.Forbidden, exchange("stranger", "stranger@example.invalid", verified = true))
                assertEquals(HttpStatusCode.Forbidden, exchange("impostor", "owner@example.invalid", verified = false))
                assertEquals(0, db.connection.use { c -> c.createStatement().executeQuery("SELECT count(*) FROM app_user").use { it.next(); it.getInt(1) } })
                assertEquals(HttpStatusCode.Created, exchange("owner", "OWNER@example.invalid", verified = true))
                assertEquals(1, db.connection.use { c -> c.createStatement().executeQuery("SELECT count(*) FROM app_user").use { it.next(); it.getInt(1) } })
            }
        }
    }
}
