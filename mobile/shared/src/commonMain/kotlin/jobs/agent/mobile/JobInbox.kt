package jobs.agent.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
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
    token: String,
    view: JobView,
    sort: JobSort,
    onExpired: () -> Unit,
    modifier: Modifier = Modifier,
    header: @Composable (refresh: () -> Unit) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val jobs = remember { mutableStateListOf<JobCard>() }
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

    LaunchedEffect(api, token, view, sort, refreshKey) {
        loading = true
        message = null
        try {
            val page = api.jobs(token, view, sort)
            jobs.clear()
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
        items(jobs, key = { it.id }) { JobCardView(it) }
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

@Composable
private fun JobCardView(job: JobCard) {
    val links = LocalUriHandler.current
    fun open(url: String) {
        if (!isOpenableLink(url)) return
        try {
            links.openUri(url)
        } catch (_: Exception) {
            // No browser available. The link stays visible on the card.
        }
    }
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
            Text(locationLine(job.locationRestrictions), style = MaterialTheme.typography.bodySmall)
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = isOpenableLink(job.applicationUrl), onClick = { open(job.applicationUrl) }) {
                    Text("Apply on source")
                }
                if (isOpenableLink(job.source.url)) {
                    TextButton(onClick = { open(job.source.url) }) { Text("Source: ${job.source.name}") }
                }
            }
            if (!isOpenableLink(job.source.url)) Text("Source: ${job.source.name}", style = MaterialTheme.typography.labelMedium)
        }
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
