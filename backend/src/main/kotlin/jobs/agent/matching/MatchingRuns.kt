package jobs.agent.matching

import java.time.Clock
import java.time.Duration
import java.util.UUID
import jobs.agent.ai.AiFailure
import jobs.agent.tasks.ClaimedTask
import jobs.agent.tasks.TaskHandler
import jobs.agent.tasks.TaskOutcome
import jobs.agent.tasks.TaskQueue
import jobs.agent.tasks.TaskRequest
import jobs.agent.tasks.TaskStatus
import jobs.agent.tasks.TaskView
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class MatchingRun(
    val status: String,
    val trigger: String,
    val requestedAt: String,
    val finishedAt: String?,
    val summary: MatchingSummary?,
)

@Serializable
data class Problem(val code: String)

sealed interface RunRequest {
    data class Queued(val run: MatchingRun) : RunRequest
    data class NotReady(val code: String) : RunRequest
}

/** Matching runs are queue tasks owned by one user, at most one active per user. */
class MatchingRuns(private val queue: TaskQueue, private val readiness: (UUID) -> String?) {
    fun request(userId: UUID, trigger: String): RunRequest {
        readiness(userId)?.let { return RunRequest.NotReady(it) }
        val view = queue.enqueue(TaskRequest(
            kind = KIND,
            userId = userId,
            payload = JsonObject(mapOf(TRIGGER to JsonPrimitive(trigger))),
            priority = if (trigger == ON_DEMAND) ON_DEMAND_PRIORITY else AFTER_DISCOVERY_PRIORITY,
            idempotencyKey = "$KIND:$userId",
            maxAttempts = MAX_ATTEMPTS,
        ))
        return RunRequest.Queued(view.toRun())
    }

    fun latest(userId: UUID): MatchingRun? = queue.latest(KIND, userId)?.toRun()

    private fun TaskView.toRun() = MatchingRun(
        status = when (status) {
            TaskStatus.Pending -> "queued"
            TaskStatus.Running -> "running"
            TaskStatus.Succeeded -> "succeeded"
            TaskStatus.Failed -> "failed"
        },
        trigger = payload[TRIGGER]?.jsonPrimitive?.contentOrNull ?: AFTER_DISCOVERY,
        requestedAt = createdAt.toString(),
        finishedAt = finishedAt?.toString(),
        summary = if (status == TaskStatus.Succeeded) result?.let { Json.decodeFromJsonElement(MatchingSummary.serializer(), it) } else null,
    )

    companion object {
        const val KIND = "matching"
        const val TRIGGER = "trigger"
        const val ON_DEMAND = "on_demand"
        const val AFTER_DISCOVERY = "after_discovery"
        const val ON_DEMAND_PRIORITY = 10
        const val AFTER_DISCOVERY_PRIORITY = 0
        const val MAX_ATTEMPTS = 4
    }
}

class MatchingTaskHandler(private val service: MatchingService, private val clock: Clock = Clock.systemUTC()) : TaskHandler {
    override suspend fun run(task: ClaimedTask): TaskOutcome {
        val userId = task.userId ?: return TaskOutcome.Failed("Matching task has no owner")
        return try {
            TaskOutcome.Succeeded(Json.encodeToJsonElement(MatchingSummary.serializer(), service.run(userId)).jsonObject)
        } catch (e: MatchingNotReady) {
            TaskOutcome.Failed("Not ready: ${e.code}")
        } catch (e: AiFailure.RateLimited) {
            TaskOutcome.Defer("Provider rate limit", clock.instant().plus(e.retryAfter ?: Duration.ofMinutes(1)))
        } catch (e: AiFailure.Unavailable) {
            TaskOutcome.Retry("Provider unavailable: ${e.message}")
        } catch (e: AiFailure.OutcomeUnknown) {
            TaskOutcome.Retry("Provider outcome unknown: ${e.message}")
        } catch (e: AiFailure.CredentialRejected) {
            TaskOutcome.Failed("Provider rejected the key")
        } catch (e: AiFailure.RequestRejected) {
            TaskOutcome.Failed("Provider rejected the request: ${e.message}")
        }
    }
}
