package jobs.agent.tasks

import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonObject

data class TaskRequest(
    val kind: String,
    val userId: UUID?,
    val payload: JsonObject = JsonObject(emptyMap()),
    val priority: Int = 0,
    val runAt: Instant? = null,
    /** While a task with this key is pending or running, enqueueing it again returns the active task. */
    val idempotencyKey: String? = null,
    val maxAttempts: Int = 5,
)

data class ClaimedTask(
    val id: Long,
    val kind: String,
    val userId: UUID?,
    val payload: JsonObject,
    val attempt: Int,
    val maxAttempts: Int,
)

enum class TaskStatus { Pending, Running, Succeeded, Failed }

data class TaskView(
    val id: Long,
    val status: TaskStatus,
    val payload: JsonObject,
    val result: JsonObject?,
    val createdAt: Instant,
    val finishedAt: Instant?,
    /** The handler's last error. Handlers decide what of it, if anything, reaches users. */
    val lastError: String? = null,
)

sealed interface TaskOutcome {
    data class Succeeded(val result: JsonObject) : TaskOutcome
    /** Retry no earlier than [notBefore], or after exponential backoff when null. Stops after the attempt limit. */
    data class Retry(val error: String, val notBefore: Instant? = null) : TaskOutcome
    data class Failed(val error: String) : TaskOutcome
    /**
     * Postpone until [until] without spending an attempt, for example when a source asks us to wait.
     * Tasks older than the queue's deferral window spend an attempt as a [Retry] would.
     */
    data class Defer(val reason: String, val until: Instant) : TaskOutcome
}

/**
 * Durable queue with priorities, scheduling, leases, heartbeats, bounded retries and recovery (ADR-005).
 * Every state change after a claim requires the current lease owner.
 */
interface TaskQueue {
    fun enqueue(request: TaskRequest): TaskView
    /** Claims the most urgent ready task among [kinds], the kinds this worker can handle. */
    fun claim(owner: String, lease: Duration, kinds: Collection<String>): ClaimedTask?
    fun heartbeat(id: Long, owner: String, lease: Duration): Boolean
    fun finish(id: Long, owner: String, outcome: TaskOutcome): Boolean
    /** Returns expired leases to the queue, or fails them when no attempts remain. */
    fun recoverExpiredLeases(): Int
    fun latest(kind: String, userId: UUID): TaskView?
}

fun interface TaskHandler {
    suspend fun run(task: ClaimedTask): TaskOutcome
}
