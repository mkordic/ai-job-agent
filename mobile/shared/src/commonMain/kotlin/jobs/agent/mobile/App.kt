package jobs.agent.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout

@Composable
fun App(baseUrl: String, google: GoogleSignInLauncher) {
    val client = remember { HttpClient {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = 8000 }
    } }
    DisposableEffect(client) { onDispose { client.close() } }
    var attempt by remember { mutableIntStateOf(0) }
    var status by remember(baseUrl, attempt) { mutableStateOf<BackendStatus?>(null) }
    LaunchedEffect(baseUrl, attempt) { status = HealthApi(client, baseUrl).check() }
    val accounts = remember(baseUrl, client) { AccountApi(client, baseUrl) }
    val jobs = remember(baseUrl, client) { JobsApi(client, baseUrl) }
    val matching = remember(baseUrl, client) { MatchingApi(client, baseUrl) }
    val opportunities = remember(baseUrl, client) { OpportunitiesApi(client, baseUrl) }

    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            // No outer vertical scroll: the job tabs use lazy lists that need a bounded height.
            Column(Modifier.safeDrawingPadding().fillMaxSize()) {
                Column(Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, top = 16.dp)) {
                    Text("AI Job Agent", style = MaterialTheme.typography.headlineMedium)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            when (status) {
                                null -> "Checking backend connection…"
                                BackendStatus.Ready -> "Backend and storage are ready."
                                BackendStatus.DependenciesUnavailable -> "Backend is running. Storage is unavailable."
                                BackendStatus.Unreachable -> "Could not reach the backend."
                                BackendStatus.InvalidResponse -> "The backend returned an unexpected response."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { attempt++ }, enabled = status != null) { Text("Check again") }
                    }
                }
                AccountPanel(accounts, jobs, opportunities, matching, google, Modifier.weight(1f))
            }
        }
    }
}
