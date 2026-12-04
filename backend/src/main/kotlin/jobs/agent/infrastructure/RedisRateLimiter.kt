package jobs.agent.infrastructure

import java.time.Duration
import jobs.agent.discovery.RateLimiter
import jobs.agent.discovery.SourceRateLimited
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.params.SetParams

/** Spaces requests per key across every worker process. A held key means the next slot is not yet available. */
class RedisRateLimiter(private val redis: JedisPooled) : RateLimiter {
    override suspend fun acquire(key: String, interval: Duration, maxWait: Duration) {
        val deadline = System.nanoTime() + maxWait.toNanos()
        while (true) {
            val waitMillis = withContext(Dispatchers.IO) {
                if (redis.set(redisKey(key), "1", SetParams().nx().px(interval.toMillis())) == "OK") 0L
                else redis.pttl(redisKey(key)).let { if (it < 0) 20L else it }
            }
            if (waitMillis == 0L) return
            val remainingMillis = (deadline - System.nanoTime()) / 1_000_000
            if (waitMillis > remainingMillis) throw SourceRateLimited(Duration.ofMillis(waitMillis))
            delay(waitMillis.coerceAtLeast(10))
        }
    }

    override fun pause(key: String, duration: Duration) {
        redis.set(redisKey(key), "paused", SetParams().px(duration.toMillis().coerceAtLeast(1)))
    }

    private fun redisKey(key: String) = "ratelimit:$key"
}
