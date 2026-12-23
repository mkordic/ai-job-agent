package jobs.agent.opportunities

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import jobs.agent.discovery.InvalidCursor
import jobs.agent.http.authenticatedUser
import jobs.agent.http.readJson
import jobs.agent.http.sendJson
import jobs.agent.identity.Accounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Every route derives the user from the session. Another user's record answers 404, like one that does not exist. */
fun Route.opportunityRoutes(accounts: Accounts, opportunities: OpportunityService) {
    get("/me/opportunities") {
        val user = call.authenticatedUser(accounts) ?: return@get
        val parameters = call.request.queryParameters
        val view = when (parameters["view"] ?: "saved") {
            "saved" -> OpportunityView.Saved
            "shortlisted" -> OpportunityView.Shortlisted
            "applications" -> OpportunityView.Applications
            "dismissed" -> OpportunityView.Dismissed
            else -> return@get call.respond(HttpStatusCode.BadRequest)
        }
        val limit = (parameters["limit"] ?: "20").toIntOrNull()?.takeIf { it in 1..50 }
            ?: return@get call.respond(HttpStatusCode.BadRequest)
        val cursor = parameters["cursor"]?.also { if (it.isEmpty() || it.length > 200) return@get call.respond(HttpStatusCode.BadRequest) }
        val page = try {
            withContext(Dispatchers.IO) { opportunities.page(user, view, cursor, limit) }
        } catch (_: InvalidCursor) {
            return@get call.respond(HttpStatusCode.BadRequest)
        }
        call.sendJson(page)
    }
    post("/me/opportunities") {
        val user = call.authenticatedUser(accounts) ?: return@post
        val requested = call.readJson<NewOpportunity>() ?: return@post
        call.sendChange(withContext(Dispatchers.IO) { opportunities.track(user, requested) })
    }
    patch("/me/opportunities/{id}") {
        val user = call.authenticatedUser(accounts) ?: return@patch
        val requested = call.readJson<OpportunityChange>() ?: return@patch
        val id = call.parameters["id"].orEmpty()
        call.sendChange(withContext(Dispatchers.IO) { opportunities.change(user, id, requested) })
    }
    get("/me/opportunities/{id}/history") {
        val user = call.authenticatedUser(accounts) ?: return@get
        val id = call.parameters["id"].orEmpty()
        val history = withContext(Dispatchers.IO) { opportunities.history(user, id) } ?: return@get call.respond(HttpStatusCode.NotFound)
        call.sendJson(history)
    }
}

private suspend fun ApplicationCall.sendChange(result: ChangeResponse) = when (result) {
    is ChangeResponse.Stored -> sendJson(result.opportunity, if (result.created) HttpStatusCode.Created else HttpStatusCode.OK)
    ChangeResponse.Removed -> respond(HttpStatusCode.NoContent)
    ChangeResponse.NotFound -> respond(HttpStatusCode.NotFound)
    ChangeResponse.Invalid -> respond(HttpStatusCode.BadRequest)
}
