package jobs.agent.mobile

import androidx.compose.material3.*
import androidx.compose.runtime.*
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ProfileEditor(api: AccountApi, token: String, onExpired: () -> Unit) {
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf<Profile?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    fun report(error: Exception) {
        if (error is CancellationException) throw error
        when ((error as? AccountRequestFailed)?.status) {
            HttpStatusCode.Unauthorized -> onExpired()
            HttpStatusCode.BadRequest -> message = "Check field lengths and the two-letter country code."
            else -> message = "Could not reach your profile. Try again."
        }
    }

    LaunchedEffect(api, token, attempt) {
        message = null
        busy = true
        try {
            draft = api.profile(token)
        } catch (e: Exception) {
            report(e)
        } finally {
            busy = false
        }
    }

    Text("Your profile", style = MaterialTheme.typography.titleLarge)
    val values = draft
    if (values == null) {
        if (busy) Text("Loading profile…")
        else Button(onClick = { attempt++ }) { Text("Reload profile") }
    } else {
        OutlinedTextField(values.displayName.orEmpty(), { draft = values.copy(displayName = it) },
            label = { Text("Display name") }, singleLine = true, enabled = !busy)
        OutlinedTextField(values.targetRole.orEmpty(), { draft = values.copy(targetRole = it) },
            label = { Text("Target role") }, singleLine = true, enabled = !busy)
        OutlinedTextField(values.countryCode.orEmpty(), { draft = values.copy(countryCode = it) },
            label = { Text("Country of residence (two-letter code)") }, singleLine = true, enabled = !busy)
        Button(enabled = !busy, onClick = {
            busy = true
            message = null
            scope.launch {
                try {
                    draft = api.replace(token, Profile(
                        values.displayName?.trim()?.ifEmpty { null },
                        values.targetRole?.trim()?.ifEmpty { null },
                        values.countryCode?.trim()?.uppercase()?.ifEmpty { null },
                    ))
                    message = "Profile saved."
                } catch (e: Exception) {
                    report(e)
                } finally {
                    busy = false
                }
            }
        }) { Text("Save profile") }
    }
    message?.let { Text(it) }
}
