package jobs.agent.testing

import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import jobs.agent.ai.AiCatalog
import jobs.agent.ai.AiProvider
import jobs.agent.ai.AiSession
import jobs.agent.ai.StructuredReply
import jobs.agent.ai.StructuredRequest
import jobs.agent.discovery.Salary
import jobs.agent.discovery.SourceJob
import jobs.agent.security.SecretBox

/** In-memory AI provider. It makes no network calls and costs nothing. */
internal class ScriptedProvider(@Volatile var respond: (StructuredRequest) -> StructuredReply) : AiProvider {
    data class Call(val apiKey: String, val request: StructuredRequest)

    val calls = CopyOnWriteArrayList<Call>()
    @Volatile var openSessions = 0

    override val id = AiCatalog.ANTHROPIC

    override fun open(apiKey: String): AiSession {
        openSessions++
        return object : AiSession {
            override suspend fun complete(request: StructuredRequest): StructuredReply {
                calls += Call(apiKey, request)
                return respond(request)
            }

            override fun close() {
                openSessions--
            }
        }
    }
}

internal fun testSecretBox(seed: Int = 7) = SecretBox(ByteArray(32) { (it * 31 + seed).toByte() })

internal fun sourceJob(
    id: String,
    title: String,
    description: String,
    company: String = "Acme Apps",
    salary: Salary? = null,
    published: Instant = Instant.now().minusSeconds(3600),
    locations: List<String> = emptyList(),
) = SourceJob(
    source = "himalayas",
    sourceJobId = id,
    sourceUrl = "https://himalayas.app/companies/acme/jobs/$id",
    applicationUrl = "https://himalayas.app/companies/acme/jobs/$id?utm_source=api",
    title = title,
    companyName = company,
    companyKey = company.lowercase(),
    excerpt = description.take(80),
    description = description,
    employmentType = "Full Time",
    seniority = listOf("Mid-level"),
    categories = listOf("Engineering"),
    locationRestrictions = locations,
    timezoneRestrictions = emptyList(),
    salary = salary,
    publishedAt = published,
    expiresAt = Instant.now().plus(Duration.ofDays(30)),
)
