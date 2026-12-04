package jobs.agent.ai

import java.time.Duration
import kotlinx.serialization.json.JsonObject

/** One vendor-neutral request for JSON output constrained by [schema]. */
data class StructuredRequest(
    val model: String,
    /** Static instructions, identical across users and calls so that providers can cache them. */
    val instructions: String,
    /** Context shared by a series of calls, such as one user's criteria. Providers may cache it. */
    val sharedContext: String,
    /** The untrusted subject of this call, such as one job posting. */
    val subject: String,
    val schema: JsonObject,
    val maxOutputTokens: Int,
) {
    /**
     * Upper bound for billed input tokens. A token covers at least one UTF-8 byte, and the margin covers message framing
     * and the provider's schema instructions.
     */
    fun inputTokenBound(): Long =
        listOf(instructions, sharedContext, subject, schema.toString()).sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() } +
            FRAMING_MARGIN_TOKENS

    companion object {
        const val FRAMING_MARGIN_TOKENS = 4_000L
    }
}

enum class StopKind { Completed, Refused, Truncated, Other }

data class StructuredReply(val text: String?, val stop: StopKind, val usage: TokenUsage, val model: String)

/** Port for one AI vendor. Adapters translate vendor errors into [AiFailure]. */
interface AiProvider {
    val id: String
    /** Opens a client bound to one user's key. Callers close it after the run. */
    fun open(apiKey: String): AiSession
}

interface AiSession : AutoCloseable {
    suspend fun complete(request: StructuredRequest): StructuredReply
}

/** Vendor failures, classified by whether the call may have been billed and whether retrying can help. */
sealed class AiFailure(message: String) : Exception(message) {
    /** Not billed. Retry after [retryAfter]. */
    class RateLimited(val retryAfter: Duration?) : AiFailure("Provider rate limit")
    /** Not billed. Retry later. */
    class Unavailable(message: String) : AiFailure(message)
    /** Not billed. The key is invalid or revoked and must be replaced. */
    class CredentialRejected(message: String) : AiFailure(message)
    /** Not billed. The same request cannot succeed, for example an unavailable model or a provider spend cap. */
    class RequestRejected(message: String) : AiFailure(message)
    /** The provider may have processed and billed the call, for example after a timeout. */
    class OutcomeUnknown(message: String) : AiFailure(message)
}
