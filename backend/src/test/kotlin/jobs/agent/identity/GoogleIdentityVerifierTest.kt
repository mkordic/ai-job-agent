package jobs.agent.identity

import java.time.Instant
import java.util.Date
import kotlin.test.*

class GoogleIdentityVerifierTest {
    private val google = GoogleFixture()

    @Test
    fun canonicalizesGoogleIssuerAndUsesSubject() {
        val expected = VerifiedIdentity("https://accounts.google.com", "local-user")
        assertEquals(expected, google.verifier.verify(google.token("local-user")))
        assertEquals(expected, google.verifier.verify(google.token("local-user") { issuer("accounts.google.com") }))
    }

    @Test
    fun rejectsUntrustedOrInvalidCredentials() {
        val tokens = listOf(
            "invalid",
            GoogleFixture().token("user"),
            google.token("user") { audience("other-client") },
            google.token("user") { issuer("https://example.invalid") },
            google.token("user") { expirationTime(Date.from(Instant.now().minusSeconds(1))) },
            google.token("user") { issueTime(Date.from(Instant.now().plusSeconds(300))) },
            google.token("user") { expirationTime(null) },
            google.token(""),
        )
        tokens.forEach { assertNull(google.verifier.verify(it)) }
    }

    @Test
    fun absentConfigurationFailsClosed() {
        assertFailsWith<VerificationUnavailable> {
            GoogleIdentityVerifier("", google.keys).verify(google.token("user"))
        }
    }
}
