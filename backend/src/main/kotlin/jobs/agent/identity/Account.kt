package jobs.agent.identity

import java.util.Locale
import java.util.UUID
import kotlinx.serialization.Serializable

data class VerifiedIdentity(val issuer: String, val subject: String)

fun interface IdentityVerifier {
    /** Returns null for invalid credentials. Provider failures are reported separately. */
    fun verify(idToken: String): VerifiedIdentity?
}

class VerificationUnavailable : Exception()

@Serializable
class Session(val accessToken: String, val expiresAt: String)

@Serializable
data class Profile(val displayName: String?, val targetRole: String?, val countryCode: String?) {
    fun isValid(): Boolean = validText(displayName, 80) && validText(targetRole, 120) &&
        (countryCode == null || countryCode in countries)

    private fun validText(value: String?, limit: Int) = value == null ||
        (value.isNotBlank() && value.codePointCount(0, value.length) <= limit && value.none(Char::isISOControl))
}

private val countries = Locale.getISOCountries().toSet()

interface Accounts {
    fun open(identity: VerifiedIdentity): Session
    /** The user owning an active session, or null. */
    fun authenticate(token: String): UUID?
    fun profile(token: String): Profile?
    fun replace(token: String, profile: Profile): Profile?
    fun revoke(token: String): Boolean
}
