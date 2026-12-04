package jobs.agent.mobile

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val salaryPeriods = listOf(
    "annual" to "per year",
    "monthly" to "per month",
    "fortnightly" to "per fortnight",
    "weekly" to "per week",
    "hourly" to "per hour",
)

/** Self-reported criteria and salary expectation. Nothing here is inferred from the profile or CV. */
@Composable
internal fun MatchingProfileEditor(api: MatchingApi, token: String, onExpired: () -> Unit) {
    val scope = rememberCoroutineScope()
    val rows = remember { mutableStateListOf<Criterion>() }
    var salaryOn by remember { mutableStateOf(false) }
    var amountText by remember { mutableStateOf("") }
    var currency by remember { mutableStateOf("") }
    var period by remember { mutableStateOf("annual") }
    var loaded by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    fun show(profile: MatchingProfile) {
        rows.clear()
        rows.addAll(profile.criteria)
        val salary = profile.salaryExpectation
        salaryOn = salary != null
        amountText = salary?.let { formatAmount(it.minimum) }.orEmpty()
        currency = salary?.currency.orEmpty()
        period = salary?.period ?: "annual"
        loaded = true
    }

    fun report(error: Exception) {
        if (error is CancellationException) throw error
        when ((error as? AccountRequestFailed)?.status) {
            HttpStatusCode.Unauthorized -> onExpired()
            HttpStatusCode.BadRequest -> message = "Each criterion needs 3–160 characters with a letter or digit. " +
                "Use at most ${Criterion.MAX} criteria without duplicates and an ISO currency code such as EUR."
            else -> message = "Could not reach your matching criteria. Try again."
        }
    }

    fun save() {
        val expectation = if (!salaryOn) null else {
            val minimum = parseAmount(amountText)
            if (minimum == null) {
                message = "Enter a minimum salary between 1 and 100,000,000 with at most two decimals."
                return
            }
            if (currency.length != 3) {
                message = "Enter a three-letter currency code such as EUR or USD."
                return
            }
            SalaryExpectation(minimum, currency, period)
        }
        busy = true
        message = null
        scope.launch {
            try {
                show(api.replaceMatchingProfile(token, MatchingProfile(cleanCriteria(rows), expectation)))
                message = "Matching criteria saved. Earlier AI assessments no longer apply. Tap Rank with AI in Inbox to assess again."
            } catch (e: Exception) {
                report(e)
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(api, token, attempt) {
        busy = true
        message = null
        try {
            show(api.matchingProfile(token))
        } catch (e: Exception) {
            report(e)
        } finally {
            busy = false
        }
    }

    Text("AI matching criteria", style = MaterialTheme.typography.titleLarge)
    Text(
        "Describe in your own words what a job must or should offer. The AI marks a criterion met or not met only " +
            "when it can quote the posting. Everything else stays unknown. An unmet must-have moves the job to Filtered.",
        style = MaterialTheme.typography.bodySmall,
    )
    if (!loaded) {
        if (busy) Text("Loading matching criteria…")
        else Button(onClick = { attempt++ }) { Text("Reload matching criteria") }
        message?.let { Text(it) }
        return
    }
    // Click handlers act only when the row they were drawn for is still at that position, so a click that arrives
    // after another removal cannot change or remove a different criterion.
    fun replace(index: Int, drawn: Criterion, change: (Criterion) -> Criterion) {
        if (rows.getOrNull(index) === drawn) rows[index] = change(drawn)
    }
    rows.forEachIndexed { index, criterion ->
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedTextField(
                criterion.text,
                // Keystrokes can arrive before the next recomposition, so text edits only check that the row exists.
                { text -> rows.getOrNull(index)?.let { rows[index] = it.copy(text = text.take(160)) } },
                enabled = !busy,
                singleLine = true,
                label = { Text("Criterion ${index + 1}") },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = criterion.importance == Criterion.MUST_HAVE,
                    onClick = { replace(index, criterion) { it.copy(importance = Criterion.MUST_HAVE) } },
                    enabled = !busy,
                    label = { Text("Must-have") },
                )
                FilterChip(
                    selected = criterion.importance == Criterion.NICE_TO_HAVE,
                    onClick = { replace(index, criterion) { it.copy(importance = Criterion.NICE_TO_HAVE) } },
                    enabled = !busy,
                    label = { Text("Nice to have") },
                )
                TextButton(enabled = !busy, onClick = { if (rows.getOrNull(index) === criterion) rows.removeAt(index) }) { Text("Remove") }
            }
        }
    }
    OutlinedButton(enabled = !busy && rows.size < Criterion.MAX, onClick = { rows.add(Criterion("", Criterion.MUST_HAVE)) }) {
        Text(if (rows.isEmpty()) "Add a criterion, for example “Kotlin”" else "Add criterion")
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(salaryOn, { salaryOn = it }, enabled = !busy)
        Text("Minimum salary expectation")
    }
    if (salaryOn) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                amountText, { amountText = it.take(20) },
                enabled = !busy, singleLine = true,
                label = { Text("Minimum") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                currency, { value -> currency = value.uppercase().filter { it in 'A'..'Z' }.take(3) },
                enabled = !busy, singleLine = true,
                label = { Text("Currency") },
                modifier = Modifier.width(120.dp),
            )
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            salaryPeriods.forEach { (wire, label) ->
                FilterChip(selected = period == wire, onClick = { period = wire }, enabled = !busy, label = { Text(label) })
            }
        }
        Text(
            "Compared only with salaries in the same currency, after converting the period to a year. " +
                "Currencies are never converted and missing salaries are never estimated.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
    Button(enabled = !busy, onClick = ::save) { Text("Save matching criteria") }
    message?.let { Text(it) }
}

/** Provider, model, monthly limit, usage and the user's own API key. The key is write-only. */
@Composable
internal fun AiSettingsEditor(api: MatchingApi, token: String, onExpired: () -> Unit) {
    val scope = rememberCoroutineScope()
    var settings by remember { mutableStateOf<AiSettings?>(null) }
    var model by remember { mutableStateOf("") }
    var limit by remember { mutableStateOf("") }
    // Plain remember: the key must never reach saved instance state, which Android may write to disk.
    var keyText by remember { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var confirmRemoval by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    fun show(value: AiSettings) {
        settings = value
        model = value.model
        limit = limitText(value.monthlyLimitUsd)
    }

    fun report(error: Exception, badRequest: String) {
        if (error is CancellationException) throw error
        when ((error as? AccountRequestFailed)?.status) {
            HttpStatusCode.Unauthorized -> onExpired()
            HttpStatusCode.BadRequest -> message = badRequest
            HttpStatusCode.ServiceUnavailable -> message = "The server cannot store keys until its encryption key is configured."
            else -> message = "Could not reach your AI settings. Try again."
        }
    }

    fun submit(success: String, badRequest: String, call: suspend () -> AiSettings) {
        busy = true
        message = null
        scope.launch {
            try {
                show(call())
                message = success
            } catch (e: Exception) {
                report(e, badRequest)
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(api, token, attempt) {
        busy = true
        message = null
        try {
            show(api.aiSettings(token))
        } catch (e: Exception) {
            report(e, "Could not load your AI settings.")
        } finally {
            busy = false
        }
    }

    Text("AI provider and budget", style = MaterialTheme.typography.titleLarge)
    val current = settings
    if (current == null) {
        if (busy) Text("Loading AI settings…")
        else Button(onClick = { attempt++ }) { Text("Reload AI settings") }
        message?.let { Text(it) }
        return
    }
    Text(
        "Anthropic (Claude) with your own API key. Anthropic bills your account directly. Before each call the server " +
            "reserves its maximum possible cost and stops when the monthly limit would be exceeded.",
        style = MaterialTheme.typography.bodySmall,
    )

    Text("Model", style = MaterialTheme.typography.titleSmall)
    current.models.forEach { option ->
        Row(
            Modifier.fillMaxWidth().selectable(
                selected = model == option.id,
                enabled = !busy,
                role = Role.RadioButton,
                onClick = { model = option.id },
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = model == option.id, onClick = null, enabled = !busy)
            Spacer(Modifier.width(8.dp))
            Text(modelLine(option), style = MaterialTheme.typography.bodySmall)
        }
    }
    current.models.firstOrNull()?.let {
        Text("List prices as of ${it.pricesAsOf}. Your Anthropic invoice is authoritative.", style = MaterialTheme.typography.labelSmall)
    }
    OutlinedTextField(
        limit, { limit = it.take(10) },
        enabled = !busy, singleLine = true,
        label = { Text("Monthly limit in USD (blank turns AI off)") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
    Button(enabled = !busy, onClick = {
        when (val parsed = parseMonthlyLimit(limit)) {
            null -> message = "Enter 0.01 to 1000 USD with at most two decimals, or leave it blank to turn AI off."
            else -> {
                val usd = (parsed as? LimitInput.Usd)?.value
                submit(
                    success = if (usd == null) "AI is off. No AI calls will be made." else "Model and monthly limit saved.",
                    badRequest = "The server rejected this model or limit.",
                ) { api.updateAiSettings(token, AiSettingsUpdate(current.provider, model, usd)) }
            }
        }
    }) { Text("Save model and limit") }
    Text(usageLine(current), style = MaterialTheme.typography.bodySmall)

    Text("API key", style = MaterialTheme.typography.titleSmall)
    val keyProblem = current.key.status == "rejected" || current.key.status == "unreadable"
    Text(
        keyStatusLine(current.key),
        style = MaterialTheme.typography.bodySmall,
        color = if (keyProblem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
    )
    OutlinedTextField(
        keyText, { keyText = it.trim() },
        enabled = !busy, singleLine = true,
        label = { Text(if (current.key.status == "missing") "Anthropic API key (sk-ant-…)" else "Replace key (sk-ant-…)") },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(enabled = !busy && keyText.isNotEmpty(), onClick = {
            val key = AiKey(current.provider, keyText)
            submit(
                success = "Key stored. It is encrypted on the server and will not be shown again.",
                badRequest = "That does not look like an Anthropic API key. It starts with sk-ant-.",
            ) { api.storeAiKey(token, key).also { keyText = "" } }
        }) { Text("Store key") }
        if (current.key.status != "missing") {
            OutlinedButton(enabled = !busy, onClick = { confirmRemoval = true }) { Text("Remove key") }
        }
    }
    Text(
        "The server checks only the key format. Anthropic confirms the key on the first ranking call.",
        style = MaterialTheme.typography.labelSmall,
    )
    message?.let { Text(it) }

    if (confirmRemoval) {
        AlertDialog(
            onDismissRequest = { confirmRemoval = false },
            title = { Text("Remove API key?") },
            text = { Text("AI ranking stops until you store a key again. Existing assessments and spending history stay.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemoval = false
                    submit(success = "Key removed.", badRequest = "Could not remove the key.") { api.deleteAiKey(token) }
                }) { Text("Remove") }
            },
            dismissButton = { TextButton(onClick = { confirmRemoval = false }) { Text("Cancel") } },
        )
    }
}

/** Latest AI ranking run and the on-demand trigger. [reloadKey] lets the inbox refresh reload the status. */
@Composable
internal fun MatchingPanel(
    api: MatchingApi,
    token: String,
    reloadKey: Int,
    onExpired: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var run by remember { mutableStateOf<MatchingRun?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var needsSetup by remember { mutableStateOf(false) }

    fun report(error: Exception) {
        if (error is CancellationException) throw error
        if ((error as? AccountRequestFailed)?.status == HttpStatusCode.Unauthorized) onExpired()
        else message = "Could not reach AI ranking. Try again."
    }

    LaunchedEffect(api, token, reloadKey) {
        try {
            run = api.latestMatching(token)
            loaded = true
        } catch (e: Exception) {
            report(e)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy, onClick = {
                busy = true
                message = null
                needsSetup = false
                scope.launch {
                    try {
                        run = api.requestMatching(token)
                        loaded = true
                        message = "AI ranking queued. Tap Refresh to see progress and scores."
                    } catch (e: MatchingNotReady) {
                        message = notReadyMessage(e.code)
                        needsSetup = true
                    } catch (e: Exception) {
                        report(e)
                    } finally {
                        busy = false
                    }
                }
            }) { Text("Rank with AI") }
            if (needsSetup) TextButton(onClick = onOpenSettings) { Text("Open Matching") }
        }
        val current = run
        when {
            current != null -> {
                Text(runStatusLine(current), style = MaterialTheme.typography.bodySmall)
                current.summary?.let { Text(matchingSummaryLine(it), style = MaterialTheme.typography.bodySmall) }
                runFailureMessage(current)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            }
            loaded -> Text("No AI ranking yet. Jobs are ranked after each discovery once matching is set up.", style = MaterialTheme.typography.bodySmall)
        }
        message?.let { Text(it) }
    }
}

/** Inbox order. Best match needs AI assessments; unassessed jobs follow, newest first. */
@Composable
internal fun SortChips(sort: JobSort, onSort: (JobSort) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Order", style = MaterialTheme.typography.labelLarge)
        FilterChip(selected = sort == JobSort.Rank, onClick = { onSort(JobSort.Rank) }, label = { Text("Best match") })
        FilterChip(selected = sort == JobSort.Recent, onClick = { onSort(JobSort.Recent) }, label = { Text("Newest") })
    }
}
