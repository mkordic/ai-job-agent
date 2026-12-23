package jobs.agent.infrastructure

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.sql.SQLException
import javax.sql.DataSource
import jobs.agent.security.SecretBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.flywaydb.core.Flyway
import org.postgresql.ds.PGSimpleDataSource
import redis.clients.jedis.DefaultJedisClientConfig
import redis.clients.jedis.HostAndPort
import redis.clients.jedis.Jedis
import redis.clients.jedis.JedisPooled
import redis.clients.jedis.exceptions.JedisException

class ServiceDependencies(
    private val database: DataSource,
    private val redisHost: String,
    private val redisPort: Int,
) {
    val accounts = PostgresAccounts(database)
    val tasks = PostgresTaskQueue(database)
    val discovery = PostgresDiscoveryStore(database)
    val matching = PostgresMatchingStore(database)
    val opportunities = PostgresOpportunityStore(database)
    /** Null when SECRETS_MASTER_KEY is unset. AI keys can then be neither stored nor used. */
    val secrets: SecretBox? = SecretBox.fromEnvironment()
    val apiKeys = PostgresApiKeyVault(database, secrets)
    val rateLimiter by lazy {
        val config = DefaultJedisClientConfig.builder().connectionTimeoutMillis(2000).socketTimeoutMillis(2000).build()
        RedisRateLimiter(JedisPooled(HostAndPort(redisHost, redisPort), config))
    }

    fun migrate() {
        Flyway.configure().dataSource(database).load().migrate()
    }

    suspend fun isReady(): Boolean = withContext(Dispatchers.IO) {
        try {
            database.connection.use { it.isValid(2) } &&
                Jedis(redisHost, redisPort, 2000).use { it.ping() == "PONG" }
        } catch (_: SQLException) {
            false
        } catch (_: JedisException) {
            false
        }
    }

    companion object {
        fun fromEnvironment(): ServiceDependencies {
            val db = PGSimpleDataSource().apply {
                serverNames = arrayOf(System.getenv("DB_HOST") ?: "127.0.0.1")
                portNumbers = intArrayOf(System.getenv("DB_PORT")?.toInt() ?: 5432)
                databaseName = "job_agent"
                user = "job_agent"
                password = requireNotNull(System.getenv("DB_PASSWORD")?.takeIf { it.isNotBlank() }) {
                    "DB_PASSWORD is required"
                }
                connectTimeout = 2
                // Long enough for migrations and maintenance; the server bounds ordinary statements.
                socketTimeout = 120
                options = "-c statement_timeout=60000"
            }
            val pool = HikariDataSource(HikariConfig().apply {
                dataSource = db
                poolName = "job-agent"
                maximumPoolSize = 6
                connectionTimeout = 3000
                validationTimeout = 2000
                initializationFailTimeout = -1
            })
            return ServiceDependencies(
                pool,
                System.getenv("REDIS_HOST") ?: "127.0.0.1",
                System.getenv("REDIS_PORT")?.toInt() ?: 6379,
            )
        }
    }
}
