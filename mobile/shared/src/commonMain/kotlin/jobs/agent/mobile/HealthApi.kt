package jobs.agent.mobile

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

internal enum class BackendStatus { Ready, DependenciesUnavailable, Unreachable, InvalidResponse }

@Serializable
private data class HealthResponse(val status: String)

internal class HealthApi(private val client: HttpClient, private val baseUrl: String) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun check(): BackendStatus {
        return try {
            val response = client.get("${baseUrl.trimEnd('/')}/health/ready")
            val payload = json.decodeFromString<HealthResponse>(response.bodyAsText())
            when {
                response.status == HttpStatusCode.OK && payload.status == "ready" -> BackendStatus.Ready
                response.status == HttpStatusCode.ServiceUnavailable && payload.status == "unavailable" ->
                    BackendStatus.DependenciesUnavailable
                else -> BackendStatus.InvalidResponse
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SerializationException) {
            BackendStatus.InvalidResponse
        } catch (_: Exception) {
            BackendStatus.Unreachable
        }
    }
}
