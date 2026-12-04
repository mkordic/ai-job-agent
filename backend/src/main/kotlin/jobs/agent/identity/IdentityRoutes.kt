package jobs.agent.identity

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
private class ExchangeRequest(val idToken: String)

private val bearer = Regex("Bearer ([A-Za-z0-9_-]{43})", RegexOption.IGNORE_CASE)

fun Application.identityRoutes(verifier: IdentityVerifier, accounts: Accounts) {
    routing {
        route("/v1") {
            install(RequestBodyLimit) { bodyLimit { 16_384L } }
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
    }
}

private suspend fun ApplicationCall.sessionToken(): String? {
    response.header(HttpHeaders.CacheControl, "no-store")
    val header = request.headers.getAll(HttpHeaders.Authorization)?.singleOrNull().orEmpty()
    val token = bearer.matchEntire(header)?.groupValues?.get(1)
    if (token == null) unauthorized()
    return token
}

private suspend fun ApplicationCall.unauthorized() {
    response.header(HttpHeaders.WWWAuthenticate, "Bearer")
    respond(HttpStatusCode.Unauthorized)
}

private suspend inline fun <reified T> ApplicationCall.readJson(): T? {
    if (!request.contentType().match(ContentType.Application.Json)) {
        respond(HttpStatusCode.UnsupportedMediaType)
        return null
    }
    return try {
        Json.decodeFromString<T>(receiveText())
    } catch (_: SerializationException) {
        respond(HttpStatusCode.BadRequest)
        null
    }
}

private suspend inline fun <reified T> ApplicationCall.sendJson(value: T, status: HttpStatusCode = HttpStatusCode.OK) {
    respondText(Json.encodeToString(value), ContentType.Application.Json, status)
}
