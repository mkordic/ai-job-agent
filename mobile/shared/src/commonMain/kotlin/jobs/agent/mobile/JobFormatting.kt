package jobs.agent.mobile

import io.ktor.http.HttpStatusCode
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.io.IOException

/** Opens only absolute HTTPS links supplied by the backend; anything else stays inert. */
internal fun isOpenableLink(url: String): Boolean =
    url.startsWith("https://") && url.length > "https://".length && url.none { it.isWhitespace() || it.isISOControl() }

internal fun salaryLine(salary: Salary?): String {
    if (salary == null) return "Salary not disclosed"
    val (min, max) = salary.min to salary.max
    val per = periodLabel(salary.period)
    val currency = salary.currency
    return when {
        min != null && max != null && min == max -> "$currency ${formatAmount(min)} $per"
        min != null && max != null -> "$currency ${formatAmount(min)}–${formatAmount(max)} $per"
        min != null -> "From $currency ${formatAmount(min)} $per"
        max != null -> "Up to $currency ${formatAmount(max)} $per"
        else -> "Salary not disclosed"
    }
}

internal fun periodLabel(period: String): String = when (period) {
    "hourly" -> "per hour"
    "weekly" -> "per week"
    "fortnightly" -> "per fortnight"
    "monthly" -> "per month"
    "annual" -> "per year"
    else -> "per $period"
}

internal fun formatAmount(value: Double): String {
    val cents = (abs(value) * 100).roundToLong()
    val grouped = (cents / 100).toString().reversed().chunked(3).joinToString(",").reversed()
    val fraction = (cents % 100).toInt()
    val sign = if (value < 0 && cents != 0L) "-" else ""
    return sign + grouped + if (fraction == 0) "" else "." + fraction.toString().padStart(2, '0')
}

internal fun employmentLine(employmentType: String?, seniority: List<String>): String? =
    listOfNotNull(employmentType?.takeIf { it.isNotBlank() }, seniority.takeIf { it.isNotEmpty() }?.joinToString(", "))
        .takeIf { it.isNotEmpty() }?.joinToString(" · ")

/** Longer country lists are collapsed on the card, because remote listings can name about 200 countries. */
private const val MAX_COUNTRIES_IN_LINE = 5

internal fun isLongCountryList(restrictions: List<String>): Boolean = restrictions.size > MAX_COUNTRIES_IN_LINE

/**
 * Names a few countries and counts many. The backend checks the user's country against the list and adds a location reason
 * unless it is there, so the line claims a match only without such a reason.
 */
internal fun locationLine(restrictions: List<String>, reasons: List<FilterReason>): String = when {
    restrictions.isEmpty() -> "No location restriction listed"
    !isLongCountryList(restrictions) -> "Location: " + restrictions.joinToString(", ")
    reasons.any { it.code == "location_unknown" || it.code == "location_not_eligible" } -> "Location: ${restrictions.size} countries"
    else -> "Location: ${restrictions.size} countries, including yours"
}

internal fun reasonLine(reason: FilterReason): String =
    (if (reason.blocking) "Filtered: " else "Note: ") + reason.detail

internal fun shortTimestamp(iso: String): String =
    iso.take(16).replace('T', ' ') + if (iso.endsWith("Z")) " UTC" else ""

internal fun runStatusLine(run: DiscoveryRun): String =
    "Last run: " + runState(run.status, run.trigger, run.requestedAt, run.finishedAt)

internal fun runStatusLine(run: MatchingRun): String =
    "Last AI ranking: " + runState(run.status, run.trigger, run.requestedAt, run.finishedAt)

private fun runState(status: String, trigger: String, requestedAt: String, finishedAt: String?): String {
    val state = when (status) {
        "queued" -> "Queued"
        "running" -> "Running"
        "succeeded" -> "Finished"
        "failed" -> "Failed"
        else -> status
    }
    val cause = when (trigger) {
        "on_demand" -> "on demand"
        "scheduled" -> "scheduled"
        "after_discovery" -> "after discovery"
        else -> trigger
    }
    val finished = finishedAt?.let { " · finished ${shortTimestamp(it)}" }.orEmpty()
    return "$state ($cause) · requested ${shortTimestamp(requestedAt)}$finished"
}

internal fun summaryLine(summary: DiscoverySummary): String =
    "Fetched ${summary.fetched} · new ${summary.newJobs} · inbox ${summary.inbox} · filtered ${summary.filtered}"

internal fun matchingSummaryLine(summary: MatchingSummary): String = buildString {
    append("Assessed ${summary.assessed} · could not assess ${summary.notAssessable} · waiting ${summary.remaining}")
    append(" · cost ${formatUsd(summary.costUsd)}")
    if (summary.budgetExhausted) append(" · monthly AI limit reached")
}

/** US dollars with cents. Amounts below one cent stay visible instead of rounding to zero. */
internal fun formatUsd(value: Double): String = when {
    value > 0 && value < 0.005 -> "<\$0.01"
    else -> {
        val cents = (value * 100).roundToLong()
        "$" + formatAmount(cents / 100.0).let { if ('.' in it) it else "$it.00" }
    }
}

internal fun matchHeadline(match: MatchResult): String = when (match.status) {
    "assessed" -> "AI match ${match.score ?: 0}/100"
    "not_assessable" -> "AI could not assess this job"
    else -> "AI assessment: ${match.status}"
}

/** Met and not met always carry a verified quote. Unknown means the posting did not confirm it either way. */
internal fun criterionLine(result: CriterionResult): String {
    val verdict = when (result.verdict) {
        "met" -> "Met"
        "not_met" -> "Not met"
        else -> "Unknown"
    }
    val importance = if (result.importance == Criterion.MUST_HAVE) "must-have" else "nice to have"
    val support = result.evidence?.let { " — \u201C$it\u201D" } ?: " — not confirmed by the posting"
    return "$verdict: ${result.text} ($importance)$support"
}

/** Compensation the AI read from the posting text. The quote it came from is shown next to it. */
internal fun extractedSalaryLine(salary: Salary): String = salaryLine(salary) + " (read from the posting text)"

internal fun assessmentFootnote(match: MatchResult): String =
    "Assessed by ${match.model} · ${shortTimestamp(match.assessedAt)}" +
        if (match.inputTruncated) " · long description was shortened" else ""

internal fun keyStatusLine(key: AiKeyState): String {
    val ending = key.hint?.let { " ending in \u2026$it" }.orEmpty()
    return when (key.status) {
        "missing" -> "No API key stored."
        "active" -> "Key$ending is stored encrypted on the server."
        "rejected" -> "Anthropic rejected the key$ending. Store a new key."
        "unreadable" -> "The stored key can no longer be read on the server. Store it again."
        else -> "Key status: ${key.status}"
    }
}

internal fun usageLine(settings: AiSettings): String {
    val usage = settings.usage
    val calls = if (usage.calls == 1) "1 call" else "${usage.calls} calls"
    val reserved = if (usage.reservedUsd > 0) ", ${formatUsd(usage.reservedUsd)} reserved for calls in progress" else ""
    val limit = settings.monthlyLimitUsd
    val left = if (limit == null) ". AI is off until you set a monthly limit."
        else ". ${formatUsd(usage.remainingUsd ?: 0.0)} of ${formatUsd(limit)} left."
    return "Since ${usage.periodStart}: ${formatUsd(usage.spentUsd)} spent in $calls$reserved$left"
}

internal fun modelLine(model: AiModel): String =
    "${model.id} · \$${formatAmount(model.inputUsdPerMillionTokens)} input / " +
        "\$${formatAmount(model.outputUsdPerMillionTokens)} output per million tokens"

internal fun notReadyMessage(code: String): String = when (code) {
    "matching_profile_empty" -> "Add matching criteria or a salary expectation in the Matching tab first."
    "ai_not_configured" -> "Set a monthly AI limit in the Matching tab first."
    "key_missing" -> "Store your Anthropic API key in the Matching tab first."
    "key_rejected" -> "Anthropic rejected your API key. Store a new key in the Matching tab."
    "key_unreadable" -> "Your stored key can no longer be read. Store it again in the Matching tab."
    else -> "AI ranking cannot start yet ($code)."
}

internal fun signInFailureMessage(status: HttpStatusCode): String = when (status) {
    HttpStatusCode.Unauthorized -> "Google credential was rejected."
    HttpStatusCode.Forbidden -> "This Google account is not invited to this server. Ask its owner to add your address."
    else -> "Sign-in is unavailable. Check the backend configuration and try again."
}

/** Why the latest ranking failed, or null when it did not fail. */
internal fun runFailureMessage(run: MatchingRun): String? {
    if (run.status != "failed") return null
    return when (val code = run.failure) {
        "provider_rejected" -> "Anthropic refused the request. Check the spend limit and billing in your Anthropic console."
        "provider_unavailable" -> "Anthropic could not be reached after several attempts. Try again later."
        "matching_profile_empty", "ai_not_configured", "key_missing", "key_rejected", "key_unreadable" -> notReadyMessage(code)
        else -> "AI ranking stopped because of an error on the server. Try again later."
    }
}

/** A monthly AI limit as typed by the user. */
internal sealed interface LimitInput {
    /** Blank input. AI calls stay disabled. */
    data object Off : LimitInput
    data class Usd(val value: Double) : LimitInput
}

/** Blank turns AI off. Otherwise 0.01 to 1000 USD with at most two decimals. Anything else is null. */
internal fun parseMonthlyLimit(text: String): LimitInput? {
    val trimmed = text.trim().removePrefix("$").trim()
    if (trimmed.isEmpty()) return LimitInput.Off
    if (!Regex("""\d{1,4}([.,]\d{1,2})?""").matches(trimmed)) return null
    val value = trimmed.replace(',', '.').toDoubleOrNull() ?: return null
    return if (value >= 0.01 && value <= 1000.0) LimitInput.Usd(value) else null
}

internal fun limitText(limit: Double?): String = limit?.let { formatAmount(it).replace(",", "") }.orEmpty()

/** Accepts 80000, 80,000, 80.000, 80 000 and up to two decimals. Returns null for anything else or outside 1 to 100 million. */
internal fun parseAmount(text: String): Double? {
    val compact = text.trim().filterNot { it == ' ' || it == '\u00A0' || it == '\'' || it == '_' }
    val plain = when {
        Regex("""\d{1,3}(,\d{3})+(\.\d{1,2})?""").matches(compact) -> compact.replace(",", "")
        Regex("""\d{1,3}(\.\d{3})+(,\d{1,2})?""").matches(compact) -> compact.replace(".", "").replace(',', '.')
        Regex("""\d+([.,]\d{1,2})?""").matches(compact) -> compact.replace(',', '.')
        else -> return null
    }
    return plain.toDoubleOrNull()?.takeIf { it >= 1.0 && it <= 100_000_000.0 }
}

/** Distinct, trimmed, non-blank criteria in input order. The backend rejects duplicates that differ only in case. */
internal fun cleanCriteria(rows: List<Criterion>): List<Criterion> {
    val seen = HashSet<String>()
    return rows.map { it.copy(text = it.text.trim()) }.filter { it.text.isNotEmpty() && seen.add(it.text.lowercase()) }
}

internal fun decisionLabel(decision: String): String = when (decision) {
    "none" -> "No decision"
    "saved" -> "Saved"
    "shortlisted" -> "Shortlisted"
    "dismissed" -> "Dismissed"
    else -> decision
}

internal fun decisionAction(decision: Decision): String = when (decision) {
    Decision.None -> "Undo"
    Decision.Saved -> "Save"
    Decision.Shortlisted -> "Shortlist"
    Decision.Dismissed -> "Dismiss"
}

internal fun applicationStatusLabel(status: String): String = when (status) {
    "none" -> "Not applied"
    "applied" -> "Applied"
    "interview" -> "Interview"
    "offer" -> "Offer"
    "rejected" -> "Rejected"
    "withdrawn" -> "Withdrawn"
    else -> status
}

internal fun historyLine(event: OpportunityEvent): String {
    val change = when {
        event.kind == "decision" && event.value == "none" -> "Decision undone"
        event.kind == "decision" -> decisionLabel(event.value)
        event.kind == "application_status" && event.value == "none" -> "Application status undone"
        event.kind == "application_status" -> "Application: ${applicationStatusLabel(event.value)}"
        else -> "${event.kind}: ${event.value}"
    }
    return "${shortTimestamp(event.recordedAt)} · $change"
}

internal fun listingLine(listing: LiveListing?): String = when {
    listing == null -> "This listing expired or was removed. Your record stays here."
    listing.expiresAt == null -> "Listing is open."
    else -> "Listing is open until ${shortTimestamp(listing.expiresAt)}."
}

internal fun opportunityViewLabel(view: OpportunityView): String = when (view) {
    OpportunityView.Saved -> "Saved"
    OpportunityView.Shortlisted -> "Shortlisted"
    OpportunityView.Applications -> "Applications"
    OpportunityView.Dismissed -> "Dismissed"
}

internal fun emptyOpportunities(view: OpportunityView): String = when (view) {
    OpportunityView.Saved -> "No saved jobs. Tap Save on a job in your inbox."
    OpportunityView.Shortlisted -> "No shortlisted jobs. Tap Shortlist on the jobs you want to pursue first."
    OpportunityView.Applications -> "No applications yet. After you apply on the source, set the status on the job yourself."
    OpportunityView.Dismissed -> "No dismissed jobs. Jobs you dismiss leave the inbox and can be restored here."
}

/**
 * The backend deletes a record once neither a decision nor a status is left. Ask first when that loses an application
 * history or a job that can no longer be added again.
 */
internal fun removalNeedsConfirmation(
    decision: String, applicationStatus: String, listingLive: Boolean, change: OpportunityChange,
): Boolean {
    val none = Decision.None.wire
    val leavesNothing = (change.decision ?: decision) == none && (change.applicationStatus ?: applicationStatus) == none
    return leavesNothing && (applicationStatus != none || !listingLive)
}

internal fun removalWarning(listingLive: Boolean): String = "This deletes your record of the job and its history." +
    if (listingLive) "" else " The listing is gone from the source, so the job cannot be added again."

/** [recorded] is false when the failed change would have created the record. */
internal fun changeFailureMessage(error: Exception, recorded: Boolean): String {
    val status = (error as? AccountRequestFailed)?.status
    return when {
        // Connection failures and timeouts of every client engine.
        error is IOException -> "No answer from the server. Check the connection and try again."
        status == HttpStatusCode.NotFound && recorded -> "This record no longer exists. Tap Refresh."
        status == HttpStatusCode.NotFound -> "This listing is no longer available, so it cannot be recorded. Tap Refresh."
        else -> "Could not save this change. Try again."
    }
}
