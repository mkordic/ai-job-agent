package jobs.agent.identity

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import jobs.agent.http.apiV1
import jobs.agent.http.readJson
import jobs.agent.http.sendJson
import jobs.agent.http.sessionToken
import jobs.agent.http.unauthorized
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

@Serializable
private class ExchangeRequest(val idToken: String)

private val log = LoggerFactory.getLogger("jobs.agent.identity.IdentityRoutes")

// The policy has no default, so every caller decides explicitly who may sign in.
fun Application.identityRoutes(verifier: IdentityVerifier, accounts: Accounts, policy: SignInPolicy) =
    apiV1 { identityRoutes(verifier, accounts, policy) }

fun Route.identityRoutes(verifier: IdentityVerifier, accounts: Accounts, policy: SignInPolicy) {
    post("/sessions/google") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val request = call.readJson<ExchangeRequest>() ?: return@post
        if (request.idToken.isBlank() || request.idToken.length > 8192) {
            return@post call.respond(HttpStatusCode.BadRequest)
        }
        val identity = try {
            withContext(Dispatchers.IO) { verifier.verify(request.idToken) }
        } catch (_: VerificationUnavailable) {
            return@post call.respond(HttpStatusCode.ServiceUnavailable)
        } ?: return@post call.respond(HttpStatusCode.Unauthorized)
        if (!policy.admits(identity)) {
            // The address stays out of the log. The account is neither created nor touched.
            log.atWarn().log("Sign-in refused for a Google account outside SIGN_IN_ALLOWLIST")
            return@post call.respond(HttpStatusCode.Forbidden)
        }
        val session = withContext(Dispatchers.IO) { accounts.open(identity) }
        call.sendJson(session, HttpStatusCode.Created)
    }
    delete("/sessions/current") {
        val token = call.sessionToken() ?: return@delete
        if (withContext(Dispatchers.IO) { accounts.revoke(token) }) call.respond(HttpStatusCode.NoContent)
        else call.unauthorized()
    }
    get("/me/profile") {
        val token = call.sessionToken() ?: return@get
        val profile = withContext(Dispatchers.IO) { accounts.profile(token) }
        if (profile == null) call.unauthorized() else call.sendJson(profile)
    }
    put("/me/profile") {
        val token = call.sessionToken() ?: return@put
        val profile = call.readJson<Profile>() ?: return@put
        if (!profile.isValid()) return@put call.respond(HttpStatusCode.BadRequest)
        val saved = withContext(Dispatchers.IO) { accounts.replace(token, profile) }
        if (saved == null) call.unauthorized() else call.sendJson(saved)
    }
}
