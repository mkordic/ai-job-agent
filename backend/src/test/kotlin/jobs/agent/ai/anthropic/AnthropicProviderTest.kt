package jobs.agent.ai.anthropic

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import jobs.agent.ai.AiFailure
import jobs.agent.ai.StopKind
import jobs.agent.ai.StructuredRequest
import jobs.agent.ai.TokenUsage
import jobs.agent.matching.MatchPrompt
import kotlin.test.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Simulated check: the official SDK talks to a loopback stand-in for the Messages API.
 * It verifies the request this adapter builds and its error mapping. No request reaches Anthropic.
 */
class AnthropicProviderTest {
    private class Captured(val authorization: String?, val apiKeyHeader: String?, val body: JsonObject)

    private class FakeMessagesApi : AutoCloseable {
        val requests = CopyOnWriteArrayList<Captured>()
        @Volatile var status = HttpStatusCode.OK
        @Volatile var body = ""
        @Volatile var headers = emptyMap<String, String>()
        @Volatile var delayMillis = 0L

        private val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/v1/messages") {
                    val headers = call.request.headers
                    requests += Captured(headers["Authorization"], headers["x-api-key"], Json.parseToJsonElement(call.receiveText()).jsonObject)
                    if (delayMillis > 0) delay(delayMillis)
                    this@FakeMessagesApi.headers.forEach { (k, v) -> call.response.header(k, v) }
                    call.respondText(body, ContentType.Application.Json, status)
                }
            }
        }.start()

        val base = "http://127.0.0.1:${runBlocking { server.engine.resolvedConnectors().single().port }}"

        override fun close() = server.stop(0, 1000)
    }

    private val request = StructuredRequest(
        model = "claude-opus-5-5",
        instructions = MatchPrompt.instructions,
        sharedContext = "criteria block",
        subject = "<posting>\nTitle: Android\n</posting>",
        schema = MatchPrompt.schema,
        maxOutputTokens = 4_096,
    )

    private fun message(stop: String, text: String) = """
        {"id":"msg_fixture","type":"message","role":"assistant","model":"claude-opus-5-5",
         "content":[{"type":"text","text":${Json.encodeToString(text)}}],
         "stop_reason":"$stop","stop_sequence":null,
         "usage":{"input_tokens":1200,"output_tokens":310,"cache_creation_input_tokens":800,"cache_read_input_tokens":0}}
    """.trimIndent()

    private fun error(type: String) = """{"type":"error","error":{"type":"$type","message":"fixture"}}"""

    @Test
    fun sendsOneStructuredRequestWithTheUsersKeyAndReadsUsage(): Unit = FakeMessagesApi().use { api ->
        api.body = message("end_turn", """{"criteria":[],"salary":{}}""")
        val reply = AnthropicProvider(api.base).open("sk-ant-test-user-key-0001").use { runBlocking { it.complete(request) } }

        assertEquals(StopKind.Completed, reply.stop)
        assertEquals("""{"criteria":[],"salary":{}}""", reply.text)
        assertEquals(TokenUsage(input = 1200, output = 310, cacheRead = 0, cacheWrite = 800), reply.usage)
        assertEquals("claude-opus-5-5", reply.model)

        val sent = api.requests.single()
        // SDK 3.17 sends the configured key as a bearer credential. It must be this user's key, never ambient credentials.
        assertEquals("Bearer sk-ant-test-user-key-0001", sent.authorization)
        assertNull(sent.apiKeyHeader)
        val body = sent.body
        assertEquals("claude-opus-5-5", body["model"]!!.jsonPrimitive.content)
        assertEquals(4096, body["max_tokens"]!!.jsonPrimitive.content.toInt())
        assertEquals(MatchPrompt.instructions, body["system"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
        val content = body["messages"]!!.jsonArray.single().jsonObject["content"]!!.jsonArray
        assertEquals("criteria block", content[0].jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("ephemeral", content[0].jsonObject["cache_control"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertNull(content[1].jsonObject["cache_control"], "The posting is not cached")
        val output = body["output_config"]!!.jsonObject
        assertEquals("low", output["effort"]!!.jsonPrimitive.content)
        assertEquals("json_schema", output["format"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(MatchPrompt.schema, output["format"]!!.jsonObject["schema"])
        listOf("temperature", "fallbacks", "thinking", "speed").forEach { assertNull(body[it], "$it is not sent") }
    }

    @Test
    fun reportsRefusalsAndTruncationWithTheirUsage(): Unit = FakeMessagesApi().use { api ->
        val provider = AnthropicProvider(api.base)
        api.body = message("refusal", "")
        assertEquals(StopKind.Refused, provider.open("sk-ant-test-user-key-0001").use { runBlocking { it.complete(request) } }.stop)
        api.body = message("max_tokens", "{\"criteria\":[")
        val truncated = provider.open("sk-ant-test-user-key-0001").use { runBlocking { it.complete(request) } }
        assertEquals(StopKind.Truncated, truncated.stop)
        assertEquals(310, truncated.usage.output)
    }

    @Test
    fun mapsErrorsByBillingAndRetryabilityWithoutRetrying(): Unit = FakeMessagesApi().use { api ->
        val session = AnthropicProvider(api.base).open("sk-ant-test-user-key-0001")
        fun fails(status: Int, type: String, headers: Map<String, String> = emptyMap()): AiFailure {
            api.requests.clear()
            api.status = HttpStatusCode.fromValue(status)
            api.body = error(type)
            api.headers = headers
            val failure = assertFailsWith<AiFailure> { runBlocking { session.complete(request) } }
            assertEquals(1, api.requests.size, "HTTP $status is not retried by the SDK")
            return failure
        }

        val limited = fails(429, "rate_limit_error", mapOf("retry-after" to "17"))
        assertEquals(Duration.ofSeconds(17), assertIs<AiFailure.RateLimited>(limited).retryAfter)
        assertIs<AiFailure.CredentialRejected>(fails(401, "authentication_error"))
        assertIs<AiFailure.RequestRejected>(fails(400, "invalid_request_error"))
        assertIs<AiFailure.RequestRejected>(fails(404, "not_found_error"))
        assertIs<AiFailure.RequestRejected>(fails(402, "billing_error"))
        assertIs<AiFailure.Unavailable>(fails(529, "overloaded_error"))
        assertIs<AiFailure.Unavailable>(fails(500, "api_error"))
        assertIs<AiFailure.OutcomeUnknown>(fails(504, "timeout_error"))
        session.close()
    }

    @Test
    fun aConnectionThatNeverOpensIsNotBilled() {
        // Nothing listens on the discard port, so the request never leaves this machine.
        val session = AnthropicProvider("http://127.0.0.1:9", timeout = Duration.ofSeconds(2)).open("sk-ant-test-user-key-0001")
        assertIs<AiFailure.Unavailable>(assertFailsWith<AiFailure> { runBlocking { session.complete(request) } })
        session.close()
    }

    @Test
    fun aResponseThatNeverArrivesIsAnUnknownOutcome(): Unit = FakeMessagesApi().use { api ->
        // The request was delivered, so the provider may have run and billed it.
        api.body = message("end_turn", """{"criteria":[],"salary":{}}""")
        api.delayMillis = 5_000
        val session = AnthropicProvider(api.base, timeout = Duration.ofSeconds(1)).open("sk-ant-test-user-key-0001")
        assertIs<AiFailure.OutcomeUnknown>(assertFailsWith<AiFailure> { runBlocking { session.complete(request) } })
        assertEquals(1, api.requests.size, "The timed-out request reached the provider once")
        session.close()
    }
}
