package jobs.agent.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

// Process-local only. Android configuration changes retain the session; disk and OS backups never receive it.
private object CurrentSession {
    var value by mutableStateOf<AppSession?>(null)
}

private val tabs = listOf("Inbox", "Filtered", "My jobs", "Matching", "Profile")
private const val MY_JOBS_TAB = 2
private const val MATCHING_TAB = 3

/** Fills the remaining height. Signed-out content scrolls; signed-in tabs manage their own scrolling. */
@Composable
internal fun AccountPanel(
    accounts: AccountApi,
    jobs: JobsApi,
    opportunities: OpportunitiesApi,
    matching: MatchingApi,
    google: GoogleSignInLauncher,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val session = CurrentSession.value
    var notice by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }

    if (session == null) {
        Column(
            modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Profile", style = MaterialTheme.typography.titleLarge)
            if (!google.configured) Text("Configure Google sign-in for this build to open your profile.")
            Button(enabled = google.configured && !working, onClick = {
                working = true
                notice = null
                scope.launch {
                    try {
                        google.requestToken()?.let { CurrentSession.value = accounts.exchange(it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: AccountRequestFailed) {
                        notice = signInFailureMessage(e.status)
                    } catch (_: Exception) {
                        notice = "Could not sign in. Please try again."
                    } finally {
                        working = false
                    }
                }
            }) { Text(if (working) "Signing in…" else "Sign in with Google") }
            notice?.let { Text(it) }
        }
        return
    }

    val expire = {
        CurrentSession.value = null
        notice = "Your session has ended. Sign in again."
    }
    val signOut = {
        working = true
        notice = null
        CurrentSession.value = null
        google.signOut()
        scope.launch {
            try {
                accounts.revoke(session.accessToken)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice = "Signed out on this device. The server session will expire automatically."
            } finally {
                working = false
            }
        }
        Unit
    }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var sortWire by rememberSaveable { mutableStateOf(JobSort.Rank.wire) }
    val sort = JobSort.entries.firstOrNull { it.wire == sortWire } ?: JobSort.Rank
    var myJobsWire by rememberSaveable { mutableStateOf(OpportunityView.Saved.wire) }
    val myJobs = OpportunityView.entries.firstOrNull { it.wire == myJobsWire } ?: OpportunityView.Saved

    Column(modifier.fillMaxWidth()) {
        // Five labels do not fit a narrow phone side by side.
        PrimaryScrollableTabRow(selectedTabIndex = tab, edgePadding = 0.dp) {
            tabs.forEachIndexed { index, title ->
                Tab(selected = tab == index, onClick = { tab = index }, text = { Text(title) })
            }
        }
        key(session) {
            val token = session.accessToken
            when (tab) {
                0 -> JobList(jobs, opportunities, token, JobView.Inbox, sort, expire, Modifier.weight(1f)) { refresh ->
                    var statusKey by remember { mutableIntStateOf(0) }
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        DiscoveryPanel(jobs, token, expire) {
                            refresh()
                            statusKey++
                        }
                        MatchingPanel(matching, token, statusKey, expire, onOpenSettings = { tab = MATCHING_TAB })
                        SortChips(sort) { sortWire = it.wire }
                    }
                }
                1 -> JobList(jobs, opportunities, token, JobView.Filtered, JobSort.Recent, expire, Modifier.weight(1f)) { refresh ->
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Jobs your preferences excluded. Each card shows why.", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = refresh) { Text("Refresh") }
                    }
                }
                MY_JOBS_TAB -> OpportunityList(opportunities, token, myJobs, { myJobsWire = it.wire }, expire, Modifier.weight(1f))
                MATCHING_TAB -> Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    MatchingProfileEditor(matching, token, expire)
                    HorizontalDivider()
                    AiSettingsEditor(matching, token, expire)
                }
                else -> Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    ProfileEditor(accounts, token, expire)
                    SearchPreferencesEditor(jobs, token, expire)
                    Button(enabled = !working, onClick = signOut) { Text("Sign out") }
                    notice?.let { Text(it) }
                }
            }
        }
    }
}
