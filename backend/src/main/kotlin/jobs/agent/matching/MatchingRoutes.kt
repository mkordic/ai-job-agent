package jobs.agent.matching

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import jobs.agent.ai.AiAccounts
import jobs.agent.ai.AiKeyUpdate
import jobs.agent.ai.AiSettingsUpdate
import jobs.agent.ai.SecretsUnavailable
import jobs.agent.http.authenticatedUser
import jobs.agent.http.readJson
import jobs.agent.http.sendJson
import jobs.agent.identity.Accounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Every route derives the user from the session. No route accepts a user selector, and no response contains a key. */
fun Route.matchingRoutes(
    accounts: Accounts,
    profiles: MatchingProfileStore,
    ai: AiAccounts,
    runs: MatchingRuns,
) {
    get("/me/matching-profile") {
        val user = call.authenticatedUser(accounts) ?: return@get
        call.sendJson(withContext(Dispatchers.IO) { profiles.matchingProfile(user) })
    }
    put("/me/matching-profile") {
        val user = call.authenticatedUser(accounts) ?: return@put
        val requested = call.readJson<MatchingProfile>() ?: return@put
        if (!requested.isValid()) return@put call.respond(HttpStatusCode.BadRequest)
        call.sendJson(withContext(Dispatchers.IO) { profiles.replace(user, requested) })
    }
    get("/me/ai-settings") {
        val user = call.authenticatedUser(accounts) ?: return@get
        call.sendJson(withContext(Dispatchers.IO) { ai.view(user) })
    }
    put("/me/ai-settings") {
        val user = call.authenticatedUser(accounts) ?: return@put
        val requested = call.readJson<AiSettingsUpdate>() ?: return@put
        val view = withContext(Dispatchers.IO) { ai.update(user, requested) } ?: return@put call.respond(HttpStatusCode.BadRequest)
        call.sendJson(view)
    }
    put("/me/ai-key") {
        val user = call.authenticatedUser(accounts) ?: return@put
        val requested = call.readJson<AiKeyUpdate>() ?: return@put
        val view = try {
            withContext(Dispatchers.IO) { ai.storeKey(user, requested) }
        } catch (_: SecretsUnavailable) {
            return@put call.respond(HttpStatusCode.ServiceUnavailable)
        } ?: return@put call.respond(HttpStatusCode.BadRequest)
        call.sendJson(view)
    }
    delete("/me/ai-key") {
        val user = call.authenticatedUser(accounts) ?: return@delete
        call.sendJson(withContext(Dispatchers.IO) { ai.deleteKey(user) })
    }
    post("/me/matching-runs") {
        val user = call.authenticatedUser(accounts) ?: return@post
        when (val result = withContext(Dispatchers.IO) { runs.request(user, MatchingRuns.ON_DEMAND) }) {
            is RunRequest.Queued -> call.sendJson(result.run, HttpStatusCode.Accepted)
            is RunRequest.NotReady -> call.sendJson(Problem(result.code), HttpStatusCode.Conflict)
        }
    }
    get("/me/matching-runs/latest") {
        val user = call.authenticatedUser(accounts) ?: return@get
        val run = withContext(Dispatchers.IO) { runs.latest(user) } ?: return@get call.respond(HttpStatusCode.NotFound)
        call.sendJson(run)
    }
}
