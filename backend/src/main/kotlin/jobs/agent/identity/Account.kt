package jobs.agent.identity

import java.util.Locale
import java.util.UUID
import kotlinx.serialization.Serializable

/** [email] is present only when the provider is authoritative for the address and has verified it. It is never stored. */
data class VerifiedIdentity(val issuer: String, val subject: String, val email: String? = null)

/** Decides which verified identities may open a session. A single-user launch admits only invited accounts. */
fun interface SignInPolicy {
    fun admits(identity: VerifiedIdentity): Boolean

    companion object {
        /** Every verified identity. For development and tests; production Compose requires an allowlist. */
        val Open = SignInPolicy { true }

        /** Admits identities whose verified email is in [emails], compared case-insensitively. */
        fun invited(emails: Collection<String>): SignInPolicy {
            val invited = emails.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            require(invited.isNotEmpty() && invited.all { it.length <= 320 && it.indexOf('@') in 1 until it.length - 1 }) {
                "SIGN_IN_ALLOWLIST must list email addresses separated by commas"
            }
            return SignInPolicy { identity -> identity.email?.lowercase() in invited }
        }

        /** Parses SIGN_IN_ALLOWLIST. Blank means [Open]. */
        fun fromSetting(value: String?): SignInPolicy = value?.takeIf { it.isNotBlank() }?.let { invited(it.split(',')) } ?: Open
    }
}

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
