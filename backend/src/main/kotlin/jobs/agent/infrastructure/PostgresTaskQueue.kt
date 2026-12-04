package jobs.agent.infrastructure

import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import jobs.agent.tasks.ClaimedTask
import jobs.agent.tasks.TaskOutcome
import jobs.agent.tasks.TaskQueue
import jobs.agent.tasks.TaskRequest
import jobs.agent.tasks.TaskStatus
import jobs.agent.tasks.TaskView
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

class PostgresTaskQueue(
    private val database: DataSource,
    private val baseBackoff: Duration = Duration.ofSeconds(30),
    private val maxBackoff: Duration = Duration.ofHours(1),
    private val deferralWindow: Duration = Duration.ofHours(6),
) : TaskQueue {

    override fun enqueue(request: TaskRequest): TaskView {
        repeat(3) {
            database.connection.use { db ->
                db.prepareStatement("""
                    INSERT INTO task (kind, user_id, payload, priority, run_at, idempotency_key, max_attempts)
                    VALUES (?, ?, ?::jsonb, ?, coalesce(?, now()), ?, ?)
                    ON CONFLICT (idempotency_key) WHERE status IN ('pending', 'running') DO NOTHING
                    RETURNING $VIEW_COLUMNS
                """.trimIndent()).use { stmt ->
                    stmt.setString(1, request.kind)
                    stmt.setObject(2, request.userId)
                    stmt.setString(3, request.payload.toString())
                    stmt.setInt(4, request.priority)
                    if (request.runAt == null) stmt.setNull(5, Types.TIMESTAMP_WITH_TIMEZONE)
                    else stmt.setTimestamp(5, Timestamp.from(request.runAt))
                    stmt.setString(6, request.idempotencyKey)
                    stmt.setInt(7, request.maxAttempts)
                    stmt.executeQuery().use { if (it.next()) return it.toView() }
                }
                val key = checkNotNull(request.idempotencyKey) { "Insert returned no row" }
                db.prepareStatement("SELECT $VIEW_COLUMNS FROM task WHERE idempotency_key = ? AND status IN ('pending', 'running')").use { stmt ->
                    stmt.setString(1, key)
                    stmt.executeQuery().use { if (it.next()) return it.toView() }
                }
            }
            // The active task finished between both statements. Insert again.
        }
        error("Could not enqueue ${request.kind}")
    }

    override fun claim(owner: String, lease: Duration, kinds: Collection<String>): ClaimedTask? = database.connection.use { db ->
        db.prepareStatement("""
            UPDATE task SET status = 'running', lease_owner = ?, lease_expires_at = now() + ? * interval '1 millisecond',
                heartbeat_at = now(), attempts = attempts + 1, started_at = now()
            WHERE id = (
                SELECT id FROM task WHERE status = 'pending' AND run_at <= now() AND kind = ANY(?)
                ORDER BY priority DESC, run_at, id FOR UPDATE SKIP LOCKED LIMIT 1
            )
            RETURNING id, kind, user_id, payload::text, attempts, max_attempts
        """.trimIndent()).use { stmt ->
            stmt.setString(1, owner)
            stmt.setLong(2, lease.toMillis())
            stmt.setArray(3, db.createArrayOf("text", kinds.toTypedArray()))
            stmt.executeQuery().use {
                if (!it.next()) return@use null
                ClaimedTask(
                    id = it.getLong("id"),
                    kind = it.getString("kind"),
                    userId = it.getObject("user_id", UUID::class.java),
                    payload = Json.decodeFromString(JsonObject.serializer(), it.getString("payload")),
                    attempt = it.getInt("attempts"),
                    maxAttempts = it.getInt("max_attempts"),
                )
            }
        }
    }

    override fun heartbeat(id: Long, owner: String, lease: Duration): Boolean = database.connection.use { db ->
        db.prepareStatement("""
            UPDATE task SET heartbeat_at = now(), lease_expires_at = now() + ? * interval '1 millisecond'
            WHERE id = ? AND status = 'running' AND lease_owner = ?
        """.trimIndent()).use {
            it.setLong(1, lease.toMillis())
            it.setLong(2, id)
            it.setString(3, owner)
            it.executeUpdate() == 1
        }
    }

    override fun finish(id: Long, owner: String, outcome: TaskOutcome): Boolean {
        if (outcome is TaskOutcome.Defer) {
            val deferred = database.connection.use { db ->
                db.prepareStatement("""
                    UPDATE task SET status = 'pending', run_at = greatest(?, now()), attempts = attempts - 1,
                        last_error = ?, lease_owner = NULL, lease_expires_at = NULL
                    WHERE id = ? AND status = 'running' AND lease_owner = ?
                      AND created_at > now() - ? * interval '1 millisecond'
                """.trimIndent()).use { stmt ->
                    stmt.setTimestamp(1, Timestamp.from(outcome.until))
                    stmt.setString(2, outcome.reason.take(500))
                    stmt.setLong(3, id)
                    stmt.setString(4, owner)
                    stmt.setLong(5, deferralWindow.toMillis())
                    stmt.executeUpdate() == 1
                }
            }
            return deferred || finish(id, owner, TaskOutcome.Retry(outcome.reason, outcome.until))
        }
        return finishOnce(id, owner, outcome)
    }

    private fun finishOnce(id: Long, owner: String, outcome: TaskOutcome): Boolean = database.connection.use { db ->
        val sql = when (outcome) {
            is TaskOutcome.Succeeded -> """
                UPDATE task SET status = 'succeeded', result = ?::jsonb, last_error = NULL, finished_at = now(),
                    lease_owner = NULL, lease_expires_at = NULL
                WHERE id = ? AND status = 'running' AND lease_owner = ?
            """
            is TaskOutcome.Retry -> """
                UPDATE task SET
                    status = CASE WHEN attempts < max_attempts THEN 'pending' ELSE 'failed' END,
                    run_at = CASE WHEN attempts < max_attempts
                        THEN greatest(now() + least(? * power(2, attempts - 1), ?) * interval '1 millisecond', coalesce(?, now()))
                        ELSE run_at END,
                    finished_at = CASE WHEN attempts < max_attempts THEN NULL ELSE now() END,
                    last_error = ?, lease_owner = NULL, lease_expires_at = NULL
                WHERE id = ? AND status = 'running' AND lease_owner = ?
            """
            is TaskOutcome.Failed -> """
                UPDATE task SET status = 'failed', last_error = ?, finished_at = now(), lease_owner = NULL, lease_expires_at = NULL
                WHERE id = ? AND status = 'running' AND lease_owner = ?
            """
            is TaskOutcome.Defer -> error("Handled by finish")
        }.trimIndent()
        db.prepareStatement(sql).use { stmt ->
            var i = 1
            when (outcome) {
                is TaskOutcome.Succeeded -> stmt.setString(i++, outcome.result.toString())
                is TaskOutcome.Retry -> {
                    stmt.setLong(i++, baseBackoff.toMillis())
                    stmt.setLong(i++, maxBackoff.toMillis())
                    if (outcome.notBefore == null) stmt.setNull(i++, Types.TIMESTAMP_WITH_TIMEZONE)
                    else stmt.setTimestamp(i++, Timestamp.from(outcome.notBefore))
                    stmt.setString(i++, outcome.error.take(500))
                }
                is TaskOutcome.Failed -> stmt.setString(i++, outcome.error.take(500))
                is TaskOutcome.Defer -> error("Handled by finish")
            }
            stmt.setLong(i++, id)
            stmt.setString(i, owner)
            stmt.executeUpdate() == 1
        }
    }

    override fun recoverExpiredLeases(): Int = database.connection.use { db ->
        db.prepareStatement("""
            UPDATE task SET
                status = CASE WHEN attempts < max_attempts THEN 'pending' ELSE 'failed' END,
                finished_at = CASE WHEN attempts < max_attempts THEN NULL ELSE now() END,
                last_error = 'Lease expired', lease_owner = NULL, lease_expires_at = NULL
            WHERE status = 'running' AND lease_expires_at < now()
        """.trimIndent()).use { it.executeUpdate() }
    }

    override fun latest(kind: String, userId: UUID): TaskView? = database.connection.use { db ->
        db.prepareStatement("SELECT $VIEW_COLUMNS FROM task WHERE kind = ? AND user_id = ? ORDER BY created_at DESC, id DESC LIMIT 1").use {
            it.setString(1, kind)
            it.setObject(2, userId)
            it.executeQuery().use { rows -> if (rows.next()) rows.toView() else null }
        }
    }

    private fun ResultSet.toView() = TaskView(
        id = getLong("id"),
        status = when (val status = getString("status")) {
            "pending" -> TaskStatus.Pending
            "running" -> TaskStatus.Running
            "succeeded" -> TaskStatus.Succeeded
            "failed" -> TaskStatus.Failed
            else -> error("Unknown task status $status")
        },
        payload = Json.decodeFromString(JsonObject.serializer(), getString("payload")),
        result = getString("result")?.let { Json.decodeFromString(JsonObject.serializer(), it) },
        createdAt = getTimestamp("created_at").toInstant(),
        finishedAt = getTimestamp("finished_at")?.toInstant(),
        lastError = getString("last_error"),
    )

    private companion object {
        const val VIEW_COLUMNS = "id, status, payload::text AS payload, result::text AS result, created_at, finished_at, last_error"
    }
}
