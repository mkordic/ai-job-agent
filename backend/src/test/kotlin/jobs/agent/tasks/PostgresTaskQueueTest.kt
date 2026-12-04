package jobs.agent.tasks

import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import javax.sql.DataSource
import jobs.agent.infrastructure.PostgresTaskQueue
import jobs.agent.testing.withDatabase
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class PostgresTaskQueueTest {
    private val lease = Duration.ofMinutes(1)
    private val empty = JsonObject(emptyMap())

    private fun user(db: DataSource): UUID = db.connection.use { c ->
        c.createStatement().use { s -> s.executeQuery("INSERT INTO app_user DEFAULT VALUES RETURNING id").use { it.next(); it.getObject(1, UUID::class.java) } }
    }

    private fun runAt(db: DataSource, id: Long): Instant = db.connection.use { c ->
        c.prepareStatement("SELECT run_at FROM task WHERE id = ?").use { s -> s.setLong(1, id); s.executeQuery().use { it.next(); it.getTimestamp(1).toInstant() } }
    }

    @Test
    fun idempotencyKeyDeduplicatesOnlyActiveTasks() = withDatabase { db ->
        val queue = PostgresTaskQueue(db)
        val owner = user(db)
        val request = TaskRequest("discovery", owner, idempotencyKey = "discovery:$owner")
        val first = queue.enqueue(request)
        assertEquals(first.id, queue.enqueue(request).id)
        val claimed = assertNotNull(queue.claim("w1", lease))
        assertEquals(first.id, queue.enqueue(request).id, "Running task still holds the key")
        assertTrue(queue.finish(claimed.id, "w1", TaskOutcome.Succeeded(empty)))
        val second = queue.enqueue(request)
        assertNotEquals(first.id, second.id)
        assertEquals(TaskStatus.Pending, queue.latest("discovery", owner)!!.status)
    }

    @Test
    fun claimsByPriorityThenScheduleAndSkipsFutureTasks() = withDatabase { db ->
        val queue = PostgresTaskQueue(db)
        val low = queue.enqueue(TaskRequest("k", null, priority = 0))
        val high = queue.enqueue(TaskRequest("k", null, priority = 10))
        queue.enqueue(TaskRequest("k", null, priority = 99, runAt = Instant.now().plusSeconds(3600)))
        assertEquals(high.id, queue.claim("w", lease)!!.id)
        assertEquals(low.id, queue.claim("w", lease)!!.id)
        assertNull(queue.claim("w", lease))
    }

    @Test
    fun concurrentWorkersNeverClaimTheSameTask() = withDatabase { db ->
        val queue = PostgresTaskQueue(db)
        repeat(40) { queue.enqueue(TaskRequest("k", null)) }
        val pool = Executors.newFixedThreadPool(4)
        try {
            val claims = (1..4).map { worker ->
                pool.submit(Callable {
                    buildList { while (true) add(queue.claim("w$worker", lease)?.id ?: break) }
                })
            }.flatMap { it.get() }
            assertEquals(40, claims.size)
            assertEquals(40, claims.toSet().size)
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun onlyTheLeaseOwnerCanHeartbeatOrFinish() = withDatabase { db ->
        val queue = PostgresTaskQueue(db)
        queue.enqueue(TaskRequest("k", null))
        val task = queue.claim("owner", lease)!!
        assertFalse(queue.heartbeat(task.id, "intruder", lease))
        assertFalse(queue.finish(task.id, "intruder", TaskOutcome.Succeeded(empty)))
        assertTrue(queue.heartbeat(task.id, "owner", lease))
        assertTrue(queue.finish(task.id, "owner", TaskOutcome.Failed("permanent")))
        assertFalse(queue.finish(task.id, "owner", TaskOutcome.Succeeded(empty)), "A finished task cannot change again")
    }

    @Test
    fun retriesBackOffAndStopAtTheAttemptLimit() = withDatabase { db ->
        val queue = PostgresTaskQueue(db, baseBackoff = Duration.ofSeconds(30))
        val created = queue.enqueue(TaskRequest("k", null, maxAttempts = 2))
        val first = queue.claim("w", lease)!!
        assertEquals(1, first.attempt)
        val before = Instant.now()
        assertTrue(queue.finish(first.id, "w", TaskOutcome.Retry("boom")))
        assertTrue(runAt(db, created.id) >= before.plusSeconds(29))
        assertNull(queue.claim("w", lease), "Backoff delays the retry")

        db.connection.use { it.createStatement().use { s -> s.executeUpdate("UPDATE task SET run_at = now()") } }
        val notBefore = Instant.now().plus(Duration.ofHours(2))
        val second = queue.claim("w", lease)!!
        assertEquals(2, second.attempt)
        assertTrue(queue.finish(second.id, "w", TaskOutcome.Retry("boom", notBefore)))
        assertEquals(TaskStatus.Failed, queue.latestById(db, created.id))

        val delayed = queue.enqueue(TaskRequest("k", null, maxAttempts = 3))
        val third = queue.claim("w", lease)!!
        queue.finish(third.id, "w", TaskOutcome.Retry("rate limit", notBefore))
        assertTrue(runAt(db, delayed.id) >= notBefore.minusMillis(1), "Retry-After is honored")
    }

    @Test
    fun expiredLeasesAreRecoveredAndTheStaleOwnerIsFenced() = withDatabase { db ->
        val queue = PostgresTaskQueue(db)
        val created = queue.enqueue(TaskRequest("k", null, maxAttempts = 2))
        val first = queue.claim("crashed", Duration.ofMillis(1))!!
        Thread.sleep(20)
        assertEquals(1, queue.recoverExpiredLeases())
        val second = queue.claim("healthy", lease)!!
        assertEquals(created.id, second.id)
        assertEquals(2, second.attempt)
        assertFalse(queue.finish(first.id, "crashed", TaskOutcome.Succeeded(empty)))
        assertTrue(queue.finish(second.id, "healthy", TaskOutcome.Succeeded(JsonObject(mapOf("ok" to JsonPrimitive(true))))))

        queue.enqueue(TaskRequest("k", null, maxAttempts = 1))
        queue.claim("crashed", Duration.ofMillis(1))!!
        Thread.sleep(20)
        assertEquals(1, queue.recoverExpiredLeases())
        assertNull(queue.claim("healthy", lease), "No attempts remain")
    }

    @Test
    fun workerRecordsHandlerOutcomes() = withDatabase { db ->
        val queue = PostgresTaskQueue(db)
        val owner = user(db)
        val worker = Worker(queue, mapOf(
            "ok" to TaskHandler { TaskOutcome.Succeeded(JsonObject(mapOf("user" to JsonPrimitive(it.userId.toString())))) },
            "crash" to TaskHandler { error("unexpected") },
        ), "worker-1")
        val ok = queue.enqueue(TaskRequest("ok", owner))
        queue.enqueue(TaskRequest("crash", owner, maxAttempts = 1))
        queue.enqueue(TaskRequest("unknown", owner))
        runBlocking {
            assertTrue(worker.runOnce())
            assertTrue(worker.runOnce())
            assertFalse(worker.runOnce(), "The unknown kind is not claimed")
        }
        assertEquals(TaskStatus.Succeeded, queue.latestById(db, ok.id))
        assertEquals(owner.toString(), queue.latest("ok", owner)!!.result!!["user"]!!.let { (it as JsonPrimitive).content })
        assertEquals(TaskStatus.Failed, queue.latest("crash", owner)!!.status)
        assertEquals(TaskStatus.Pending, queue.latest("unknown", owner)!!.status, "Kinds without a handler stay queued")
    }

    @Test
    fun claimsOnlyKindsTheWorkerHandles() = withDatabase { db ->
        val queue = PostgresTaskQueue(db)
        val future = queue.enqueue(TaskRequest("future-kind", null, priority = 99))
        val known = queue.enqueue(TaskRequest("k", null))
        assertEquals(known.id, queue.claim("w", lease, listOf("k"))!!.id)
        assertNull(queue.claim("w", lease, listOf("k")))
        assertEquals(future.id, queue.claim("w", lease, listOf("future-kind"))!!.id)
    }

    @Test
    fun deferralKeepsAttemptsUntilTheDeferralWindowCloses() = withDatabase { db ->
        val queue = PostgresTaskQueue(db, deferralWindow = Duration.ofHours(1))
        val created = queue.enqueue(TaskRequest("k", null, maxAttempts = 1))
        repeat(3) {
            val task = queue.claim("w", lease)!!
            assertEquals(1, task.attempt, "Deferral does not spend the only attempt")
            val until = Instant.now().plusSeconds(120)
            assertTrue(queue.finish(task.id, "w", TaskOutcome.Defer("rate limit", until)))
            assertTrue(runAt(db, created.id) >= until.minusMillis(1))
            assertNull(queue.claim("w", lease))
            db.connection.use { it.createStatement().use { s -> s.executeUpdate("UPDATE task SET run_at = now()") } }
        }
        db.connection.use { it.createStatement().use { s -> s.executeUpdate("UPDATE task SET created_at = now() - interval '2 hours'") } }
        val old = queue.claim("w", lease)!!
        assertTrue(queue.finish(old.id, "w", TaskOutcome.Defer("rate limit", Instant.now().plusSeconds(60))))
        assertEquals(TaskStatus.Failed, queue.latestById(db, created.id), "Old tasks spend attempts and stop")
        assertFalse(queue.finish(old.id, "intruder", TaskOutcome.Defer("x", Instant.now())))
    }

    @Test
    fun heartbeatFailureDoesNotAbortTheHandler() = withDatabase { db ->
        val real = PostgresTaskQueue(db)
        var heartbeats = 0
        val flaky = object : TaskQueue by real {
            override fun heartbeat(id: Long, owner: String, lease: Duration): Boolean {
                heartbeats++
                throw java.sql.SQLTransientConnectionException("fixture outage")
            }
        }
        val created = real.enqueue(TaskRequest("k", null))
        val worker = Worker(flaky, mapOf("k" to TaskHandler {
            kotlinx.coroutines.delay(400)
            TaskOutcome.Succeeded(empty)
        }), "w", lease = Duration.ofMillis(900))
        runBlocking { assertTrue(worker.runOnce()) }
        assertTrue(heartbeats >= 1)
        assertEquals(TaskStatus.Succeeded, real.latestById(db, created.id))
    }

    private fun PostgresTaskQueue.claim(owner: String, lease: Duration) = claim(owner, lease, listOf("k", "discovery"))

    private fun PostgresTaskQueue.latestById(db: DataSource, id: Long): TaskStatus = db.connection.use { c ->
        c.prepareStatement("SELECT status FROM task WHERE id = ?").use { s ->
            s.setLong(1, id)
            s.executeQuery().use { it.next(); TaskStatus.valueOf(it.getString(1).replaceFirstChar(Char::uppercase)) }
        }
    }
}
