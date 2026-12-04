package jobs.agent.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout

@Composable
fun App(baseUrl: String) {
    val client = remember { HttpClient { install(HttpTimeout) { requestTimeoutMillis = 8000 } } }
    DisposableEffect(client) { onDispose { client.close() } }
    var attempt by remember { mutableIntStateOf(0) }
    var status by remember(baseUrl, attempt) { mutableStateOf<BackendStatus?>(null) }
    LaunchedEffect(baseUrl, attempt) { status = HealthApi(client, baseUrl).check() }

    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.safeDrawingPadding().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("AI Job Agent", style = MaterialTheme.typography.headlineMedium)
                Text(when (status) {
                    null -> "Checking backend connection…"
                    BackendStatus.Ready -> "Backend and storage are ready."
                    BackendStatus.DependenciesUnavailable -> "Backend is running. Storage is unavailable."
                    BackendStatus.Unreachable -> "Could not reach the backend."
                    BackendStatus.InvalidResponse -> "The backend returned an unexpected response."
                })
                Button(onClick = { attempt++ }, enabled = status != null) { Text("Check again") }
            }
        }
    }
}
