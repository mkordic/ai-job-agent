package jobs.agent.discovery

import java.time.Clock
import java.time.Duration
import java.util.UUID
import jobs.agent.tasks.ClaimedTask
import jobs.agent.tasks.TaskHandler
import jobs.agent.tasks.TaskOutcome
import jobs.agent.tasks.TaskQueue
import jobs.agent.tasks.TaskRequest
import jobs.agent.tasks.TaskStatus
import jobs.agent.tasks.TaskView
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory

@Serializable
data class DiscoveryRun(
    val status: String,
    val trigger: String,
    val requestedAt: String,
    val finishedAt: String?,
    val summary: DiscoverySummary?,
)

/** On-demand and scheduled discovery runs are queue tasks owned by one user. */
class DiscoveryRuns(private val queue: TaskQueue, private val preferences: SearchPreferencesStore) {
    /** Returns null when the user has no search terms. An active run is returned instead of a new one. */
    fun request(userId: UUID): DiscoveryRun? {
        if (preferences.preferences(userId).searchTerms.isEmpty()) return null
        return queue.enqueue(TaskRequest(
            kind = KIND,
            userId = userId,
            payload = JsonObject(mapOf(TRIGGER to JsonPrimitive(ON_DEMAND))),
            priority = ON_DEMAND_PRIORITY,
            idempotencyKey = idempotencyKey(userId),
            maxAttempts = MAX_ATTEMPTS,
        )).toRun()
    }

    fun latest(userId: UUID): DiscoveryRun? = queue.latest(KIND, userId)?.toRun()

    private fun TaskView.toRun() = DiscoveryRun(
        status = when (status) {
            TaskStatus.Pending -> "queued"
            TaskStatus.Running -> "running"
            TaskStatus.Succeeded -> "succeeded"
            TaskStatus.Failed -> "failed"
        },
        trigger = payload[TRIGGER]?.jsonPrimitive?.contentOrNull ?: SCHEDULED,
        requestedAt = createdAt.toString(),
        finishedAt = finishedAt?.toString(),
        summary = if (status == TaskStatus.Succeeded) result?.let { Json.decodeFromJsonElement(DiscoverySummary.serializer(), it) } else null,
    )

    companion object {
        const val KIND = "discovery"
        const val TRIGGER = "trigger"
        const val ON_DEMAND = "on_demand"
        const val SCHEDULED = "scheduled"
        const val ON_DEMAND_PRIORITY = 10
        const val SCHEDULED_PRIORITY = 0
        const val MAX_ATTEMPTS = 4

        fun idempotencyKey(userId: UUID) = "$KIND:$userId"
    }
}

class DiscoveryTaskHandler(
    private val service: DiscoveryService,
    private val clock: Clock = Clock.systemUTC(),
    /** Follow-up work for the user, such as AI matching. Its failure does not fail discovery. */
    private val afterSuccess: suspend (UUID) -> Unit = {},
) : TaskHandler {
    private val log = LoggerFactory.getLogger(DiscoveryTaskHandler::class.java)

    override suspend fun run(task: ClaimedTask): TaskOutcome {
        val userId = task.userId ?: return TaskOutcome.Failed("Discovery task has no owner")
        return try {
            val summary = service.run(userId)
            try {
                afterSuccess(userId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.atWarn().setCause(e).log("Follow-up after discovery failed")
            }
            TaskOutcome.Succeeded(Json.encodeToJsonElement(DiscoverySummary.serializer(), summary).jsonObject)
        } catch (e: SourceRateLimited) {
            TaskOutcome.Defer("Source rate limit", clock.instant().plus(e.retryAfter ?: Duration.ofMinutes(1)))
        } catch (e: SourceUnavailable) {
            TaskOutcome.Retry("Source unavailable: ${e.message}")
        }
    }
}
