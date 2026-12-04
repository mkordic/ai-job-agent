package jobs.agent.identity

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import java.time.Instant
import java.util.Date

internal class GoogleFixture {
    private val signingKey = RSAKeyGenerator(2048).keyID("local-test-key").generate()
    val audience = "server.test"
    val keys = ImmutableJWKSet<SecurityContext>(JWKSet(signingKey.toPublicJWK()))
    val verifier = GoogleIdentityVerifier(audience, keys)

    fun token(subject: String, customize: JWTClaimsSet.Builder.() -> Unit = {}): String {
        val now = Instant.now()
        val claims = JWTClaimsSet.Builder().issuer("https://accounts.google.com").subject(subject)
            .audience(audience).claim("email", "same@example.invalid")
            .issueTime(Date.from(now.minusSeconds(10))).expirationTime(Date.from(now.plusSeconds(600)))
            .apply(customize).build()
        return SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signingKey.keyID).build(), claims)
            .apply { sign(RSASSASigner(signingKey)) }.serialize()
    }
}
