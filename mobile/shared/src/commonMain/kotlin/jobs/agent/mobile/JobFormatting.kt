package jobs.agent.mobile

import kotlin.math.abs
import kotlin.math.roundToLong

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

internal fun locationLine(restrictions: List<String>): String =
    if (restrictions.isEmpty()) "No location restriction listed" else "Location: " + restrictions.joinToString(", ")

internal fun reasonLine(reason: FilterReason): String =
    (if (reason.blocking) "Filtered: " else "Note: ") + reason.detail

internal fun shortTimestamp(iso: String): String =
    iso.take(16).replace('T', ' ') + if (iso.endsWith("Z")) " UTC" else ""

internal fun runStatusLine(run: DiscoveryRun): String {
    val status = when (run.status) {
        "queued" -> "Queued"
        "running" -> "Running"
        "succeeded" -> "Finished"
        "failed" -> "Failed"
        else -> run.status
    }
    val trigger = when (run.trigger) {
        "on_demand" -> "on demand"
        "scheduled" -> "scheduled"
        else -> run.trigger
    }
    val finished = run.finishedAt?.let { " · finished ${shortTimestamp(it)}" }.orEmpty()
    return "Last run: $status ($trigger) · requested ${shortTimestamp(run.requestedAt)}$finished"
}

internal fun summaryLine(summary: DiscoverySummary): String =
    "Fetched ${summary.fetched} · new ${summary.newJobs} · inbox ${summary.inbox} · filtered ${summary.filtered}"
