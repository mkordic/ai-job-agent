package jobs.agent.identity

import com.nimbusds.jose.JOSEException
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.BadJOSEException
import com.nimbusds.jose.proc.JWSVerificationKeySelector
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.proc.DefaultJWTProcessor
import java.net.URI
import java.text.ParseException
import java.time.Clock

class GoogleIdentityVerifier(
    private val audience: String,
    keys: JWKSource<SecurityContext>,
    private val clock: Clock = Clock.systemUTC(),
) : IdentityVerifier {
    private val processor = DefaultJWTProcessor<SecurityContext>().apply {
        jwsKeySelector = JWSVerificationKeySelector(JWSAlgorithm.RS256, keys)
    }

    override fun verify(idToken: String): VerifiedIdentity? {
        if (audience.isBlank()) throw VerificationUnavailable()
        val claims = try {
            processor.process(idToken, null)
        } catch (_: BadJOSEException) {
            return null
        } catch (_: ParseException) {
            return null
        } catch (_: JOSEException) {
            throw VerificationUnavailable()
        }
        val now = clock.instant()
        if (claims.issuer !in issuers || claims.audience != listOf(audience)) return null
        val expires = claims.expirationTime?.toInstant() ?: return null
        val issued = claims.issueTime?.toInstant() ?: return null
        if (expires <= now || issued >= expires || issued > now.plusSeconds(60)) return null
        val subject = claims.subject?.takeIf { it.isNotBlank() && it.length <= 255 } ?: return null
        return VerifiedIdentity("https://accounts.google.com", subject)
    }

    companion object {
        private val issuers = setOf("accounts.google.com", "https://accounts.google.com")

        fun configured(): GoogleIdentityVerifier {
            val url = URI("https://www.googleapis.com/oauth2/v3/certs").toURL()
            return GoogleIdentityVerifier(
                System.getenv("GOOGLE_SERVER_CLIENT_ID").orEmpty().trim(),
                JWKSourceBuilder.create<SecurityContext>(url).build(),
            )
        }
    }
}
