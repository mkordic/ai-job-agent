package jobs.agent.testing

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import javax.sql.DataSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.flywaydb.core.Flyway
import redis.embedded.RedisServer

internal fun <T> withDatabase(block: (DataSource) -> T): T =
    EmbeddedPostgres.builder().setServerConfig("listen_addresses", "127.0.0.1").start().use { pg ->
        Flyway.configure().dataSource(pg.postgresDatabase).load().migrate()
        block(pg.postgresDatabase)
    }

internal fun <T> withRedis(block: (port: Int) -> T): T {
    val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
    val redis = RedisServer.builder().port(port).setting("bind 127.0.0.1").setting("save \"\"").build()
    redis.start()
    try {
        return block(port)
    } finally {
        redis.stop()
    }
}

internal class MutableClock(var now: Instant = Instant.now()) : Clock() {
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?) = this
    override fun instant(): Instant = now
    fun advance(duration: Duration) { now = now.plus(duration) }
}

/** A loopback stand-in for the Himalayas search API serving isolated fixtures. */
internal class FakeHimalayas : AutoCloseable {
    data class Request(val q: String?, val country: String?, val sort: String?, val page: Int?, val userAgent: String?)

    val requests = CopyOnWriteArrayList<Request>()
    /** Pages keyed by "q|country". Pages past the end are empty. */
    val results = java.util.concurrent.ConcurrentHashMap<String, List<List<JsonObject>>>()
    @Volatile var failure: Pair<HttpStatusCode, String?>? = null
    @Volatile var rawBody: String? = null

    private val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        routing {
            get("/jobs/api/search") {
                val p = call.request.queryParameters
                requests += Request(p["q"], p["country"], p["sort"], p["page"]?.toIntOrNull(), call.request.header(HttpHeaders.UserAgent))
                failure?.let { (status, retryAfter) ->
                    retryAfter?.let { call.response.header(HttpHeaders.RetryAfter, it) }
                    return@get call.respondText("""{"ok":false,"errors":"fixture"}""", ContentType.Application.Json, status)
                }
                rawBody?.let { return@get call.respondText(it, ContentType.Application.Json) }
                val pages = results["${p["q"]}|${p["country"].orEmpty()}"].orEmpty()
                val page = (p["page"]?.toIntOrNull() ?: 1) - 1
                call.respondText(page(pages.getOrNull(page).orEmpty()), ContentType.Application.Json)
            }
        }
    }.start()

    val base: URI = URI("http://127.0.0.1:${runBlocking { server.engine.resolvedConnectors().single().port }}")

    override fun close() = server.stop(0, 1000)
}

internal fun page(jobs: List<JsonObject>): String = buildJsonObject {
    put("updatedAt", Instant.now().epochSecond)
    put("offset", 0)
    put("limit", 20)
    put("totalCount", jobs.size)
    put("jobs", JsonArray(jobs))
}.toString()

internal fun himalayasJob(
    slug: String,
    title: String = "Android Developer",
    company: String = "Acme Apps",
    companySlug: String = "acme-apps",
    published: Instant = Instant.now().minusSeconds(3600),
    expires: Instant = Instant.now().plus(Duration.ofDays(30)),
    locations: List<String> = emptyList(),
    categories: List<String> = listOf("Android", "Kotlin"),
    description: String = "<p>Build <b>Kotlin</b> apps.</p>",
    minSalary: Number? = 70000,
    maxSalary: Number? = 90000,
    currency: String? = "USD",
    period: String? = "annual",
    applicationLink: String = "https://himalayas.app/companies/$companySlug/jobs/$slug?utm_source=api",
    guid: String = "https://himalayas.app/companies/$companySlug/jobs/$slug",
): JsonObject = buildJsonObject {
    put("title", title)
    put("excerpt", "Join $company.")
    put("companyName", company)
    put("companySlug", companySlug)
    put("companyLogo", "")
    put("employmentType", "Full Time")
    put("seniority", buildJsonArray { add("Mid-level") })
    put("minSalary", minSalary?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
    put("maxSalary", maxSalary?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
    currency?.let { put("currency", it) }
    period?.let { put("salaryPeriod", it) }
    put("locationRestrictions", buildJsonArray { locations.forEach { add(it) } })
    put("timezoneRestrictions", buildJsonArray { add(1); add(2) })
    put("categories", buildJsonArray { categories.forEach { add(it) } })
    put("parentCategories", buildJsonArray { add("Engineering") })
    put("description", description)
    put("pubDate", published.epochSecond)
    put("expiryDate", expires.epochSecond)
    put("applicationLink", applicationLink)
    put("guid", guid)
}
