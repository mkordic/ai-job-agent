package jobs.agent.discovery

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import jobs.agent.http.authenticatedUser
import jobs.agent.http.readJson
import jobs.agent.http.sendJson
import jobs.agent.identity.Accounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Every route derives the user from the session. No route accepts a user selector. */
fun Route.discoveryRoutes(
    accounts: Accounts,
    preferences: SearchPreferencesStore,
    inbox: InboxService,
    runs: DiscoveryRuns,
) {
    get("/me/search-preferences") {
        val user = call.authenticatedUser(accounts) ?: return@get
        call.sendJson(withContext(Dispatchers.IO) { preferences.preferences(user) })
    }
    put("/me/search-preferences") {
        val user = call.authenticatedUser(accounts) ?: return@put
        val requested = call.readJson<SearchPreferences>() ?: return@put
        if (!requested.isValid()) return@put call.respond(HttpStatusCode.BadRequest)
        call.sendJson(withContext(Dispatchers.IO) { preferences.replace(user, requested) })
    }
    post("/me/discovery-runs") {
        val user = call.authenticatedUser(accounts) ?: return@post
        val run = withContext(Dispatchers.IO) { runs.request(user) } ?: return@post call.respond(HttpStatusCode.Conflict)
        call.sendJson(run, HttpStatusCode.Accepted)
    }
    get("/me/discovery-runs/latest") {
        val user = call.authenticatedUser(accounts) ?: return@get
        val run = withContext(Dispatchers.IO) { runs.latest(user) } ?: return@get call.respond(HttpStatusCode.NotFound)
        call.sendJson(run)
    }
    get("/me/jobs") {
        val user = call.authenticatedUser(accounts) ?: return@get
        val parameters = call.request.queryParameters
        val view = when (parameters["view"] ?: "inbox") {
            "inbox" -> InboxView.Inbox
            "filtered" -> InboxView.Filtered
            else -> return@get call.respond(HttpStatusCode.BadRequest)
        }
        val sort = when (parameters["sort"] ?: "rank") {
            "rank" -> InboxSort.Rank
            "recent" -> InboxSort.Recent
            else -> return@get call.respond(HttpStatusCode.BadRequest)
        }
        val limit = (parameters["limit"] ?: "20").toIntOrNull()?.takeIf { it in 1..50 }
            ?: return@get call.respond(HttpStatusCode.BadRequest)
        val cursor = parameters["cursor"]?.also { if (it.isEmpty() || it.length > 200) return@get call.respond(HttpStatusCode.BadRequest) }
        val page = try {
            withContext(Dispatchers.IO) { inbox.page(user, view, sort, cursor, limit) }
        } catch (_: InvalidCursor) {
            return@get call.respond(HttpStatusCode.BadRequest)
        }
        call.sendJson(page)
    }
}
