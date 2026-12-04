package jobs.agent.ai.anthropic

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicInvalidDataException
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.models.messages.CacheControlEphemeral
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.JsonOutputFormat
import com.anthropic.models.messages.Message
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.StopReason
import com.anthropic.models.messages.TextBlockParam
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.time.Duration
import javax.net.ssl.SSLHandshakeException
import jobs.agent.ai.AiCatalog
import jobs.agent.ai.AiFailure
import jobs.agent.ai.AiProvider
import jobs.agent.ai.AiSession
import jobs.agent.ai.StopKind
import jobs.agent.ai.StructuredReply
import jobs.agent.ai.StructuredRequest
import jobs.agent.ai.TokenUsage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Claude Messages API adapter on the official Java SDK (ADR-006).
 * SDK retries are disabled so that each billed attempt has exactly one budget reservation. The task queue retries.
 * Server-side refusal fallbacks are not enabled, because a fallback attempt bills another model outside the reservation.
 */
class AnthropicProvider(
    private val baseUrl: String = "https://api.anthropic.com",
    private val timeout: Duration = Duration.ofSeconds(120),
) : AiProvider {
    override val id: String = AiCatalog.ANTHROPIC

    override fun open(apiKey: String): AiSession = Session(
        AnthropicOkHttpClient.builder()
            .apiKey(apiKey)
            .baseUrl(baseUrl)
            .maxRetries(0)
            .timeout(timeout)
            .build(),
    )

    private class Session(private val client: AnthropicClient) : AiSession {
        override suspend fun complete(request: StructuredRequest): StructuredReply = withContext(Dispatchers.IO) {
            val message = try {
                client.messages().create(params(request))
            } catch (e: AnthropicServiceException) {
                throw classify(e)
            } catch (e: AnthropicIoException) {
                // Only a failure before the request left this machine is certainly unbilled.
                throw if (notSent(e)) AiFailure.Unavailable("Connection not established") else AiFailure.OutcomeUnknown("Connection failed")
            } catch (e: AnthropicInvalidDataException) {
                throw AiFailure.OutcomeUnknown("Unreadable response")
            }
            reply(message)
        }

        override fun close() = client.close()
    }

    companion object {
        /** Instructions and criteria form the cached prefix. The posting follows the breakpoint. */
        internal fun params(request: StructuredRequest): MessageCreateParams = MessageCreateParams.builder()
            .model(request.model)
            .maxTokens(request.maxOutputTokens.toLong())
            .systemOfTextBlockParams(listOf(TextBlockParam.builder().text(request.instructions).build()))
            .addUserMessageOfContentBlockParams(listOf(
                ContentBlockParam.ofText(TextBlockParam.builder()
                    .text(request.sharedContext)
                    .cacheControl(CacheControlEphemeral.builder().build())
                    .build()),
                ContentBlockParam.ofText(TextBlockParam.builder().text(request.subject).build()),
            ))
            .outputConfig(OutputConfig.builder()
                // Assessment is classification and extraction. Low effort keeps thinking and spend small.
                .effort(OutputConfig.Effort.LOW)
                .format(JsonOutputFormat.builder().schema(schema(request.schema)).build())
                .build())
            .build()

        internal fun reply(message: Message): StructuredReply {
            val usage = message.usage()
            val text = message.content().mapNotNull { block -> block.text().map { it.text() }.orElse(null) }.joinToString("")
            val stop = when (message.stopReason().orElse(null)) {
                StopReason.END_TURN -> StopKind.Completed
                StopReason.REFUSAL -> StopKind.Refused
                StopReason.MAX_TOKENS -> StopKind.Truncated
                else -> StopKind.Other
            }
            return StructuredReply(
                text = text.ifEmpty { null },
                stop = stop,
                usage = TokenUsage(
                    input = usage.inputTokens(),
                    output = usage.outputTokens(),
                    cacheRead = usage.cacheReadInputTokens().orElse(0L),
                    cacheWrite = usage.cacheCreationInputTokens().orElse(0L),
                ),
                model = message.model().asString(),
            )
        }

        internal fun classify(e: AnthropicServiceException): AiFailure = when (val status = e.statusCode()) {
            401 -> AiFailure.CredentialRejected("Key rejected")
            429 -> if (e.errorCode().orElse(null) == "enforced_spend_limit_reached") {
                AiFailure.RequestRejected("Provider spend cap reached")
            } else {
                AiFailure.RateLimited(retryAfter(e))
            }
            // A gateway timeout leaves open whether the model ran and billed the call.
            504 -> AiFailure.OutcomeUnknown("Gateway timeout")
            408, 409 -> AiFailure.Unavailable("HTTP $status")
            else -> if (status >= 500) AiFailure.Unavailable("HTTP $status") else AiFailure.RequestRejected("HTTP $status ${e.errorType().map { it.toString() }.orElse("")}".trim())
        }

        /** True when the request failed while connecting, before any of it reached the provider. */
        internal fun notSent(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(16).any {
            it is ConnectException || it is UnknownHostException || it is NoRouteToHostException || it is SSLHandshakeException
        }

        private fun retryAfter(e: AnthropicServiceException): Duration? =
            e.headers().values("retry-after").firstOrNull()?.trim()?.toLongOrNull()?.takeIf { it in 0..86_400 }?.let(Duration::ofSeconds)

        private fun schema(schema: JsonObject): JsonOutputFormat.Schema = JsonOutputFormat.Schema.builder().apply {
            schema.forEach { (key, value) -> putAdditionalProperty(key, JsonValue.from(plain(value))) }
        }.build()

        private fun plain(element: JsonElement): Any? = when (element) {
            is JsonNull -> null
            is JsonObject -> element.mapValues { plain(it.value) }
            is JsonArray -> element.map(::plain)
            is JsonPrimitive -> when {
                element.isString -> element.content
                element.booleanOrNull != null -> element.booleanOrNull
                element.longOrNull != null -> element.longOrNull
                else -> element.content.toDouble()
            }
        }
    }
}
