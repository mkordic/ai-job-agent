package jobs.agent.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Decision chips and the application status menu. Tapping a selected chip undoes the decision. */
@Composable
internal fun TrackingControls(
    decision: String,
    applicationStatus: String,
    listingLive: Boolean,
    enabled: Boolean,
    onChange: (OpportunityChange) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var unconfirmed by remember { mutableStateOf<OpportunityChange?>(null) }

    fun request(change: OpportunityChange) {
        if (removalNeedsConfirmation(decision, applicationStatus, listingLive, change)) unconfirmed = change else onChange(change)
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(Decision.Saved, Decision.Shortlisted, Decision.Dismissed).forEach { option ->
            val selected = decision == option.wire
            FilterChip(
                selected = selected,
                enabled = enabled,
                onClick = { request(OpportunityChange(decision = if (selected) Decision.None.wire else option.wire)) },
                label = { Text(if (selected) decisionLabel(option.wire) else decisionAction(option)) },
            )
        }
        Box {
            FilterChip(
                selected = applicationStatus != ApplicationStatus.None.wire,
                enabled = enabled,
                onClick = { menuOpen = true },
                label = { Text(applicationStatusLabel(applicationStatus) + " \u25BE") },
            )
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                ApplicationStatus.entries.forEach { option ->
                    DropdownMenuItem(
                        text = { Text(applicationStatusLabel(option.wire)) },
                        enabled = option.wire != applicationStatus,
                        onClick = {
                            menuOpen = false
                            request(OpportunityChange(applicationStatus = option.wire))
                        },
                    )
                }
            }
        }
    }

    unconfirmed?.let { change ->
        AlertDialog(
            onDismissRequest = { unconfirmed = null },
            title = { Text("Stop tracking this job?") },
            text = { Text(removalWarning(listingLive)) },
            confirmButton = {
                TextButton(onClick = {
                    unconfirmed = null
                    onChange(change)
                }) { Text("Delete record") }
            },
            dismissButton = { TextButton(onClick = { unconfirmed = null }) { Text("Keep") } },
        )
    }
}

/** The source's own application link and the visible attribution. A null link means the posting is gone. */
@Composable
internal fun SourceActions(applicationUrl: String?, source: SourceAttribution) {
    val links = LocalUriHandler.current
    fun open(url: String) {
        if (!isOpenableLink(url)) return
        try {
            links.openUri(url)
        } catch (_: Exception) {
            // No browser available. The link stays visible on the card.
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (applicationUrl != null) {
            Button(enabled = isOpenableLink(applicationUrl), onClick = { open(applicationUrl) }) { Text("Apply on source") }
        }
        if (isOpenableLink(source.url)) {
            TextButton(onClick = { open(source.url) }) { Text("Source: ${source.name}") }
        }
    }
    if (!isOpenableLink(source.url)) Text("Source: ${source.name}", style = MaterialTheme.typography.labelMedium)
}

/** Saved jobs and hand-tracked applications, last changed first. The parent must not scroll vertically; this list is lazy. */
@Composable
internal fun OpportunityList(
    api: OpportunitiesApi,
    token: String,
    view: OpportunityView,
    onView: (OpportunityView) -> Unit,
    onExpired: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val records = remember { mutableStateListOf<Opportunity>() }
    val changing = remember { mutableStateMapOf<String, Unit>() }
    val problems = remember { mutableStateMapOf<String, String>() }
    var cursor by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }

    fun report(error: Exception) {
        if (error is CancellationException) throw error
        if ((error as? AccountRequestFailed)?.status == HttpStatusCode.Unauthorized) onExpired()
        else message = "Could not load your jobs. Try again."
    }

    fun change(record: Opportunity, change: OpportunityChange) {
        if (record.id in changing) return
        changing[record.id] = Unit
        problems.remove(record.id)
        scope.launch {
            try {
                val updated = api.change(token, record.id, change)
                val index = records.indexOfFirst { it.id == record.id }
                // A record that no longer belongs to this view stays in place with its new state until the next refresh.
                if (index >= 0) { if (updated == null) records.removeAt(index) else records[index] = updated }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val status = (e as? AccountRequestFailed)?.status
                if (status == HttpStatusCode.Unauthorized) onExpired() else problems[record.id] = changeFailureMessage(status, recorded = true)
            } finally {
                changing.remove(record.id)
            }
        }
    }

    LaunchedEffect(api, token, view, refreshKey) {
        loading = true
        loaded = false
        message = null
        records.clear()
        problems.clear()
        cursor = null
        try {
            val page = api.opportunities(token, view)
            records.addAll(page.items.distinctBy { it.id })
            cursor = page.nextCursor
            loaded = true
        } catch (e: Exception) {
            report(e)
        } finally {
            loading = false
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Jobs you decided on and applications you track by hand. The app never sends an application.",
                    style = MaterialTheme.typography.bodySmall,
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OpportunityView.entries.forEach { option ->
                        FilterChip(selected = view == option, onClick = { onView(option) }, label = { Text(opportunityViewLabel(option)) })
                    }
                }
                OutlinedButton(enabled = !loading, onClick = { refreshKey++ }) { Text("Refresh") }
            }
        }
        message?.let { text -> item(key = "message") { Text(text) } }
        if (loading && records.isEmpty()) item(key = "loading") { Text("Loading your jobs…") }
        if (loaded && !loading && records.isEmpty()) item(key = "empty") { Text(emptyOpportunities(view)) }
        items(records, key = { it.id }) { record ->
            OpportunityCard(api, token, record, record.id !in changing, problems[record.id], onExpired) { change(record, it) }
        }
        val next = cursor
        if (next != null) item(key = "more") {
            Button(enabled = !loading, onClick = {
                loading = true
                message = null
                scope.launch {
                    try {
                        val page = api.opportunities(token, view, next)
                        // Ignore a page that belongs to a view the user has left meanwhile.
                        if (cursor == next) {
                            val known = records.mapTo(HashSet()) { it.id }
                            records.addAll(page.items.filter { known.add(it.id) })
                            cursor = page.nextCursor
                        }
                    } catch (e: Exception) {
                        report(e)
                    } finally {
                        loading = false
                    }
                }
            }) { Text(if (loading) "Loading…" else "Load more") }
        }
    }
}

@Composable
private fun OpportunityCard(
    api: OpportunitiesApi,
    token: String,
    record: Opportunity,
    enabled: Boolean,
    problem: String?,
    onExpired: () -> Unit,
    onChange: (OpportunityChange) -> Unit,
) {
    var historyOpen by remember { mutableStateOf(false) }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(record.title, style = MaterialTheme.typography.titleMedium)
            Text(record.companyName, style = MaterialTheme.typography.bodyMedium)
            Text(listingLine(record.listing), style = MaterialTheme.typography.bodySmall)
            TrackingControls(
                decision = record.decision,
                applicationStatus = record.applicationStatus,
                listingLive = record.listing != null,
                enabled = enabled,
                onChange = onChange,
            )
            problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            Text(
                "Published ${shortTimestamp(record.publishedAt)} · last change ${shortTimestamp(record.updatedAt)}",
                style = MaterialTheme.typography.labelSmall,
            )
            SourceActions(record.listing?.applicationUrl, record.source)
            TextButton(onClick = { historyOpen = !historyOpen }) { Text(if (historyOpen) "Hide history" else "Show history") }
            if (historyOpen) OpportunityHistoryLines(api, token, record, onExpired)
        }
    }
}

/** Loads the dated history when opened and again after each change. */
@Composable
private fun OpportunityHistoryLines(api: OpportunitiesApi, token: String, record: Opportunity, onExpired: () -> Unit) {
    var events by remember(record.id) { mutableStateOf<List<OpportunityEvent>?>(null) }
    var failed by remember(record.id) { mutableStateOf(false) }
    LaunchedEffect(api, token, record.id, record.updatedAt) {
        failed = false
        try {
            events = api.history(token, record.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if ((e as? AccountRequestFailed)?.status == HttpStatusCode.Unauthorized) onExpired() else failed = true
        }
    }
    if (failed) Text("Could not load the history. Hide it and show it again to retry.", style = MaterialTheme.typography.bodySmall)
    else if (events == null) Text("Loading history…", style = MaterialTheme.typography.bodySmall)
    events?.forEach { Text(historyLine(it), style = MaterialTheme.typography.bodySmall) }
}
