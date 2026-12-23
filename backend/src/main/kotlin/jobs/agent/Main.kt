package jobs.agent

import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.net.InetAddress
import java.time.Duration
import java.util.UUID
import jobs.agent.ai.AiAccounts
import jobs.agent.ai.anthropic.AnthropicProvider
import jobs.agent.connectors.himalayas.HimalayasSource
import jobs.agent.discovery.ConnectorRegistry
import jobs.agent.discovery.DiscoveryMaintenance
import jobs.agent.discovery.DiscoveryRuns
import jobs.agent.discovery.DiscoveryService
import jobs.agent.discovery.DiscoveryTaskHandler
import jobs.agent.discovery.InboxService
import jobs.agent.discovery.discoveryRoutes
import jobs.agent.health.healthRoutes
import jobs.agent.http.apiV1
import jobs.agent.identity.GoogleIdentityVerifier
import jobs.agent.identity.SignInPolicy
import jobs.agent.identity.identityRoutes
import jobs.agent.infrastructure.ServiceDependencies
import jobs.agent.matching.MatchingRuns
import jobs.agent.matching.MatchingService
import jobs.agent.matching.MatchingTaskHandler
import jobs.agent.matching.matchingRoutes
import jobs.agent.opportunities.OpportunityService
import jobs.agent.opportunities.opportunityRoutes
import jobs.agent.tasks.Worker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/** APP_ROLES selects the HTTP API, the background worker or both (ADR-001). */
fun main() {
    val log = LoggerFactory.getLogger("jobs.agent.Main")
    val roles = (System.getenv("APP_ROLES") ?: "api,worker").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    require(roles.isNotEmpty() && roles.all { it == "api" || it == "worker" }) { "APP_ROLES accepts api and worker" }
    val intervalSetting = System.getenv("DISCOVERY_INTERVAL_MINUTES")?.takeIf { it.isNotBlank() } ?: "60"
    val interval = Duration.ofMinutes(requireNotNull(intervalSetting.trim().toLongOrNull()?.takeIf { it in 15..10_080 }) {
        "DISCOVERY_INTERVAL_MINUTES must be a whole number of minutes from 15 to 10080"
    })

    val signIn = SignInPolicy.fromSetting(System.getenv("SIGN_IN_ALLOWLIST"))
    if (signIn === SignInPolicy.Open && "api" in roles) {
        log.atWarn().log("SIGN_IN_ALLOWLIST is unset. Every Google account can create an account on this server.")
    }
    val services = ServiceDependencies.fromEnvironment()
    services.migrate()
    val store = services.discovery
    val registry = ConnectorRegistry(listOf(HimalayasSource()))
    val matchingStore = services.matching
    val inbox = InboxService(store, store, store, registry) { user ->
        matchingStore.matchingProfile(user).takeUnless { it.isEmpty }?.contextKey()
    }
    val runs = DiscoveryRuns(services.tasks, store)
    val matching = MatchingService(
        profiles = matchingStore,
        settings = matchingStore,
        keys = services.apiKeys,
        ledger = matchingStore,
        matches = matchingStore,
        providers = listOf(AnthropicProvider()),
        refreshInbox = { user -> inbox.refresh(user, inbox.context(user)) },
    )
    val matchingRuns = MatchingRuns(services.tasks, matching::readiness)
    if (services.secrets == null) log.atWarn().log("SECRETS_MASTER_KEY is unset. AI keys can be neither stored nor used.")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val workers = if ("worker" in roles) {
        val service = DiscoveryService(registry, store, store, store, store, inbox, services.rateLimiter)
        val host = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("worker")
        val owner = "$host-${ProcessHandle.current().pid()}-${UUID.randomUUID().toString().take(8)}"
        val worker = Worker(services.tasks, mapOf(
            DiscoveryRuns.KIND to DiscoveryTaskHandler(service, afterSuccess = { user ->
                withContext(Dispatchers.IO) { matchingRuns.request(user, MatchingRuns.AFTER_DISCOVERY) }
            }),
            MatchingRuns.KIND to MatchingTaskHandler(matching),
        ), owner)
        val maintenance = DiscoveryMaintenance(store, store, interval)
        log.atInfo().addKeyValue("owner", owner).addKeyValue("intervalMinutes", interval.toMinutes()).log("Worker started")
        listOf(
            scope.launch { worker.runForever() },
            scope.launch {
                while (true) {
                    try {
                        withContext(Dispatchers.IO) {
                            val recovered = services.tasks.recoverExpiredLeases()
                            val queued = maintenance.tick()
                            // Longer than any call can last. An abandoned reservation is charged at its maximum.
                            val abandoned = matchingStore.expireReservations(Duration.ofMinutes(30))
                            if (recovered > 0 || queued > 0 || abandoned > 0) {
                                log.atInfo().addKeyValue("recoveredLeases", recovered).addKeyValue("scheduledRuns", queued)
                                    .addKeyValue("abandonedReservations", abandoned).log("Maintenance")
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.atError().setCause(e).log("Maintenance failed")
                    }
                    delay(60_000)
                }
            },
        )
    } else emptyList()

    if ("api" in roles) {
        embeddedServer(
            CIO,
            host = System.getenv("HTTP_HOST") ?: "127.0.0.1",
            port = System.getenv("HTTP_PORT")?.toInt() ?: 8080,
        ) {
            healthRoutes(services::isReady)
            apiV1 {
                identityRoutes(GoogleIdentityVerifier.configured(), services.accounts, signIn)
                discoveryRoutes(services.accounts, store, inbox, runs)
                opportunityRoutes(services.accounts, OpportunityService(services.opportunities, registry))
                matchingRoutes(services.accounts, matchingStore, AiAccounts(matchingStore, services.apiKeys, matchingStore), matchingRuns)
            }
        }.start(wait = true)
    } else {
        runBlocking { workers.joinAll() }
    }
}
