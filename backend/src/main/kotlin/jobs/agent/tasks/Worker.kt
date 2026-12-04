package jobs.agent.tasks

import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.milliseconds

/** Claims one task at a time, keeps its lease alive while the handler runs and records the outcome. */
class Worker(
    private val queue: TaskQueue,
    private val handlers: Map<String, TaskHandler>,
    private val owner: String,
    private val lease: Duration = Duration.ofMinutes(2),
    private val idleDelay: Duration = Duration.ofSeconds(2),
) {
    private val log = LoggerFactory.getLogger(Worker::class.java)

    /** Runs at most one task. Returns false when nothing was ready. */
    suspend fun runOnce(): Boolean {
        val task = withContext(Dispatchers.IO) { queue.claim(owner, lease, handlers.keys) } ?: return false
        val handler = handlers[task.kind]
        val outcome = if (handler == null) {
            TaskOutcome.Failed("No handler for ${task.kind}")
        } else {
            coroutineScope {
                val heartbeat = launch {
                    while (isActive) {
                        delay((lease.toMillis() / 3).milliseconds)
                        // A transient storage error must not abort the handler. The lease covers two missed beats.
                        val extended = try {
                            withContext(Dispatchers.IO) { queue.heartbeat(task.id, owner, lease) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log.atWarn().addKeyValue("taskId", task.id).setCause(e).log("Task heartbeat failed")
                            continue
                        }
                        if (!extended) log.atWarn().addKeyValue("taskId", task.id).log("Task lease lost")
                    }
                }
                try {
                    handler.run(task)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.atError().addKeyValue("taskId", task.id).addKeyValue("kind", task.kind).setCause(e).log("Task handler failed")
                    TaskOutcome.Retry(e.javaClass.simpleName)
                } finally {
                    heartbeat.cancel()
                }
            }
        }
        val recorded = withContext(Dispatchers.IO) { queue.finish(task.id, owner, outcome) }
        log.atInfo().addKeyValue("taskId", task.id).addKeyValue("kind", task.kind)
            .addKeyValue("attempt", task.attempt).addKeyValue("outcome", outcome.javaClass.simpleName)
            .addKeyValue("recorded", recorded).log("Task finished")
        return true
    }

    suspend fun runForever() {
        while (true) {
            val ran = try {
                runOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.atError().setCause(e).log("Task queue unavailable")
                false
            }
            if (!ran) delay(idleDelay.toMillis().milliseconds)
        }
    }
}
