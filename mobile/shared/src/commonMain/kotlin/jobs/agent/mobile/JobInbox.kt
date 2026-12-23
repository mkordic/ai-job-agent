package jobs.agent.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** One page-by-page job list. The parent must not scroll vertically; this list is lazy. */
@Composable
internal fun JobList(
    api: JobsApi,
    opportunities: OpportunitiesApi,
    token: String,
    view: JobView,
    sort: JobSort,
    onExpired: () -> Unit,
    modifier: Modifier = Modifier,
    header: @Composable (refresh: () -> Unit) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val jobs = remember { mutableStateListOf<JobCard>() }
    val changing = remember { mutableStateMapOf<String, Unit>() }
    val problems = remember { mutableStateMapOf<String, String>() }
    // What each job was before the user dismissed it here, so Undo restores a saved job as saved.
    val beforeDismissal = remember { mutableMapOf<String, String>() }
    var cursor by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }

    fun report(error: Exception) {
        if (error is CancellationException) throw error
        if ((error as? AccountRequestFailed)?.status == HttpStatusCode.Unauthorized) onExpired()
        else message = "Could not load jobs. Try again."
    }

    fun change(job: JobCard, change: OpportunityChange) {
        if (job.id in changing) return
        changing[job.id] = Unit
        problems.remove(job.id)
        val record = job.opportunity
        scope.launch {
            try {
                val updated = if (record == null) opportunities.track(token, job.id, change) else opportunities.change(token, record.id, change)
                if (change.decision == Decision.Dismissed.wire) beforeDismissal[job.id] = record?.decision ?: Decision.None.wire
                val index = jobs.indexOfFirst { it.id == job.id }
                if (index >= 0) {
                    jobs[index] = jobs[index].copy(opportunity = updated?.let { JobOpportunity(it.id, it.decision, it.applicationStatus) })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val status = (e as? AccountRequestFailed)?.status
                if (status == HttpStatusCode.Unauthorized) onExpired() else problems[job.id] = changeFailureMessage(e, recorded = record != null)
            } finally {
                changing.remove(job.id)
            }
        }
    }

    LaunchedEffect(api, token, view, sort, refreshKey) {
        loading = true
        message = null
        try {
            val page = api.jobs(token, view, sort)
            jobs.clear()
            problems.clear()
            jobs.addAll(page.items.distinctBy { it.id })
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
        item(key = "header") { header { refreshKey++ } }
        message?.let { text -> item(key = "message") { Text(text) } }
        if (loading && jobs.isEmpty()) item(key = "loading") { Text("Loading jobs…") }
        if (loaded && !loading && jobs.isEmpty()) item(key = "empty") {
            Text(when (view) {
                JobView.Inbox -> "No jobs in your inbox yet. Add search terms in Profile, then tap Find jobs now."
                JobView.Filtered -> "No filtered jobs. Jobs excluded by your preferences appear here with the reason."
            })
        }
        items(jobs, key = { it.id }) { job ->
            val enabled = job.id !in changing
            if (job.opportunity?.decision == Decision.Dismissed.wire) {
                DismissedJobRow(job, enabled, problems[job.id]) {
                    change(job, OpportunityChange(decision = beforeDismissal[job.id] ?: Decision.None.wire))
                }
            } else {
                JobCardView(job, enabled, problems[job.id]) { change(job, it) }
            }
        }
        val next = cursor
        if (next != null) item(key = "more") {
            Button(enabled = !loading, onClick = {
                loading = true
                message = null
                scope.launch {
                    try {
                        val page = api.jobs(token, view, sort, next)
                        val known = jobs.mapTo(HashSet()) { it.id }
                        jobs.addAll(page.items.filter { known.add(it.id) })
                        cursor = page.nextCursor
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

/** Replaces a card the user just dismissed. It disappears with the next refresh and stays reachable in My jobs. */
@Composable
private fun DismissedJobRow(job: JobCard, enabled: Boolean, problem: String?, onUndo: () -> Unit) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Dismissed: ${job.title}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(enabled = enabled, onClick = onUndo) { Text("Undo") }
        }
        problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun JobCardView(job: JobCard, enabled: Boolean, problem: String?, onChange: (OpportunityChange) -> Unit) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(job.title, style = MaterialTheme.typography.titleMedium)
            Text(job.companyName, style = MaterialTheme.typography.bodyMedium)
            // Listing compensation wins. AI-extracted compensation is shown only when the listing has none, with its quote.
            val extracted = job.match?.salary?.takeIf { job.salary == null }
            if (extracted == null) {
                Text(salaryLine(job.salary), style = MaterialTheme.typography.bodyMedium)
            } else {
                Text(extractedSalaryLine(extracted), style = MaterialTheme.typography.bodyMedium)
                extracted.evidence?.let { Text("\u201C$it\u201D", style = MaterialTheme.typography.bodySmall, fontStyle = FontStyle.Italic) }
            }
            employmentLine(job.employmentType, job.seniority)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            LocationDetails(job)
            if (job.excerpt.isNotBlank()) {
                Text(job.excerpt, style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
            }
            job.match?.let { MatchDetails(it) }
            job.reasons.forEach { reason ->
                Text(
                    reasonLine(reason),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (reason.blocking) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text("Published ${shortTimestamp(job.publishedAt)}", style = MaterialTheme.typography.labelSmall)
            SourceActions(job.applicationUrl, job.source)
            TrackingControls(
                decision = job.opportunity?.decision ?: Decision.None.wire,
                applicationStatus = job.opportunity?.applicationStatus ?: ApplicationStatus.None.wire,
                listingLive = true,
                enabled = enabled,
                onChange = onChange,
            )
            problem?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
    }
}

/** A long country list opens on request, so the decision buttons stay close to the title. */
@Composable
private fun LocationDetails(job: JobCard) {
    var open by remember { mutableStateOf(false) }
    Text(locationLine(job.locationRestrictions, job.reasons), style = MaterialTheme.typography.bodySmall)
    if (isLongCountryList(job.locationRestrictions)) {
        if (open) Text(job.locationRestrictions.joinToString(", "), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { open = !open }) { Text(if (open) "Hide countries" else "Show countries") }
    }
}

@Composable
private fun MatchDetails(match: MatchResult) {
    HorizontalDivider()
    Text(
        matchHeadline(match),
        style = MaterialTheme.typography.titleSmall,
        color = if (match.status == "assessed") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    )
    match.criteria.forEach { criterion ->
        val unmetMustHave = criterion.verdict == "not_met" && criterion.importance == Criterion.MUST_HAVE
        Text(
            criterionLine(criterion),
            style = MaterialTheme.typography.bodySmall,
            color = if (unmetMustHave) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Text(assessmentFootnote(match), style = MaterialTheme.typography.labelSmall)
}

/** Latest run state and on-demand discovery. Refresh is manual; there is no polling loop. */
@Composable
internal fun DiscoveryPanel(api: JobsApi, token: String, onExpired: () -> Unit, onRefresh: () -> Unit) {
    val scope = rememberCoroutineScope()
    var run by remember { mutableStateOf<DiscoveryRun?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableIntStateOf(0) }

    fun report(error: Exception, conflict: String? = null) {
        if (error is CancellationException) throw error
        val status = (error as? AccountRequestFailed)?.status
        when {
            status == HttpStatusCode.Unauthorized -> onExpired()
            status == HttpStatusCode.Conflict && conflict != null -> message = conflict
            else -> message = "Could not reach discovery. Try again."
        }
    }

    LaunchedEffect(api, token, reloadKey) {
        busy = true
        try {
            run = api.latestDiscovery(token)
            loaded = true
        } catch (e: Exception) {
            report(e)
        } finally {
            busy = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy, onClick = {
                busy = true
                message = null
                scope.launch {
                    try {
                        run = api.requestDiscovery(token)
                        loaded = true
                        message = "Discovery queued. Tap Refresh to see progress and new jobs."
                    } catch (e: Exception) {
                        report(e, conflict = "Add at least one search term in Profile, then try again.")
                    } finally {
                        busy = false
                    }
                }
            }) { Text("Find jobs now") }
            OutlinedButton(enabled = !busy, onClick = {
                message = null
                reloadKey++
                onRefresh()
            }) { Text("Refresh") }
        }
        val current = run
        when {
            current != null -> {
                Text(runStatusLine(current), style = MaterialTheme.typography.bodySmall)
                current.summary?.let { Text(summaryLine(it), style = MaterialTheme.typography.bodySmall) }
            }
            loaded -> Text("No discovery run yet.", style = MaterialTheme.typography.bodySmall)
            busy -> Text("Checking discovery status…", style = MaterialTheme.typography.bodySmall)
        }
        message?.let { Text(it) }
    }
}
