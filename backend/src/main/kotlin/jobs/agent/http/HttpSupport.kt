package jobs.agent.http

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.util.UUID
import jobs.agent.identity.Accounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val bearer = Regex("Bearer ([A-Za-z0-9_-]{43})", RegexOption.IGNORE_CASE)

/** Versioned API root. Request bodies are limited to 16 KiB. */
fun Application.apiV1(routes: Route.() -> Unit) {
    routing {
        route("/v1") {
            install(RequestBodyLimit) { bodyLimit { 16_384L } }
            routes()
        }
    }
}

/** Reads the opaque bearer credential. Responds 401 and returns null when it is missing or malformed. */
internal suspend fun ApplicationCall.sessionToken(): String? {
    response.header(HttpHeaders.CacheControl, "no-store")
    val header = request.headers.getAll(HttpHeaders.Authorization)?.singleOrNull().orEmpty()
    val token = bearer.matchEntire(header)?.groupValues?.get(1)
    if (token == null) unauthorized()
    return token
}

/** Resolves the user of an active session. Responds 401 and returns null otherwise. */
internal suspend fun ApplicationCall.authenticatedUser(accounts: Accounts): UUID? {
    val token = sessionToken() ?: return null
    val user = withContext(Dispatchers.IO) { accounts.authenticate(token) }
    if (user == null) unauthorized()
    return user
}

internal suspend fun ApplicationCall.unauthorized() {
    response.header(HttpHeaders.WWWAuthenticate, "Bearer")
    respond(HttpStatusCode.Unauthorized)
}

internal suspend inline fun <reified T> ApplicationCall.readJson(): T? {
    if (!request.contentType().match(ContentType.Application.Json)) {
        respond(HttpStatusCode.UnsupportedMediaType)
        return null
    }
    return try {
        Json.decodeFromString<T>(receiveText())
    } catch (_: SerializationException) {
        respond(HttpStatusCode.BadRequest)
        null
    } catch (_: IllegalArgumentException) {
        respond(HttpStatusCode.BadRequest)
        null
    }
}

internal suspend inline fun <reified T> ApplicationCall.sendJson(value: T, status: HttpStatusCode = HttpStatusCode.OK) {
    respondText(Json.encodeToString(value), ContentType.Application.Json, status)
}
