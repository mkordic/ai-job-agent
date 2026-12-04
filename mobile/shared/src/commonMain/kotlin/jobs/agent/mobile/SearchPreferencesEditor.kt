package jobs.agent.mobile

import androidx.compose.material3.*
import androidx.compose.runtime.*
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun termsFrom(text: String): List<String> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

@Composable
internal fun SearchPreferencesEditor(api: JobsApi, token: String, onExpired: () -> Unit) {
    val scope = rememberCoroutineScope()
    var searchText by remember { mutableStateOf("") }
    var excludedText by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    fun show(preferences: SearchPreferences) {
        searchText = preferences.searchTerms.joinToString("\n")
        excludedText = preferences.excludedTerms.joinToString("\n")
        loaded = true
    }

    fun report(error: Exception) {
        if (error is CancellationException) throw error
        when ((error as? AccountRequestFailed)?.status) {
            HttpStatusCode.Unauthorized -> onExpired()
            HttpStatusCode.BadRequest -> message = "Each term needs 2–60 characters with a letter or digit. " +
                "Use at most 5 search terms and 30 exclusions, without duplicates."
            else -> message = "Could not reach your search preferences. Try again."
        }
    }

    LaunchedEffect(api, token, attempt) {
        busy = true
        message = null
        try {
            show(api.searchPreferences(token))
        } catch (e: Exception) {
            report(e)
        } finally {
            busy = false
        }
    }

    Text("Job search", style = MaterialTheme.typography.titleLarge)
    if (!loaded) {
        if (busy) Text("Loading search preferences…")
        else Button(onClick = { attempt++ }) { Text("Reload search preferences") }
    } else {
        OutlinedTextField(searchText, { searchText = it }, enabled = !busy, minLines = 2,
            label = { Text("Search terms, one per line (max 5)") })
        OutlinedTextField(excludedText, { excludedText = it }, enabled = !busy, minLines = 2,
            label = { Text("Exclude jobs mentioning, one per line") })
        Button(enabled = !busy, onClick = {
            busy = true
            message = null
            scope.launch {
                try {
                    show(api.replaceSearchPreferences(token, SearchPreferences(termsFrom(searchText), termsFrom(excludedText))))
                    message = "Search preferences saved."
                } catch (e: Exception) {
                    report(e)
                } finally {
                    busy = false
                }
            }
        }) { Text("Save search preferences") }
    }
    message?.let { Text(it) }
}
