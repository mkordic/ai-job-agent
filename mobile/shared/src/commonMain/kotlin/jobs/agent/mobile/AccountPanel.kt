package jobs.agent.mobile

import androidx.compose.material3.*
import androidx.compose.runtime.*
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

// Process-local only. Android configuration changes retain the session; disk and OS backups never receive it.
private object CurrentSession {
    var value by mutableStateOf<AppSession?>(null)
}

@Composable
internal fun AccountPanel(api: AccountApi, google: GoogleSignInLauncher) {
    val scope = rememberCoroutineScope()
    val session = CurrentSession.value
    var notice by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }

    if (session == null) {
        Text("Profile", style = MaterialTheme.typography.titleLarge)
        if (!google.configured) Text("Configure Google sign-in for this build to open your profile.")
        Button(enabled = google.configured && !working, onClick = {
            working = true
            notice = null
            scope.launch {
                try {
                    google.requestToken()?.let { CurrentSession.value = api.exchange(it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: AccountRequestFailed) {
                    notice = if (e.status == HttpStatusCode.Unauthorized) "Google credential was rejected."
                        else "Sign-in is unavailable. Check the backend configuration and try again."
                } catch (_: Exception) {
                    notice = "Could not sign in. Please try again."
                } finally {
                    working = false
                }
            }
        }) { Text(if (working) "Signing in…" else "Sign in with Google") }
    } else {
        key(session) {
            ProfileEditor(api, session.accessToken) {
                CurrentSession.value = null
                notice = "Your session has ended. Sign in again."
            }
        }
        Button(enabled = !working, onClick = {
            working = true
            notice = null
            CurrentSession.value = null
            google.signOut()
            scope.launch {
                try {
                    api.revoke(session.accessToken)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    notice = "Signed out on this device. The server session will expire automatically."
                } finally {
                    working = false
                }
            }
        }) { Text("Sign out") }
    }
    notice?.let { Text(it) }
}
