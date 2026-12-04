package jobs.agent.matching

import java.math.BigDecimal
import java.math.RoundingMode
import jobs.agent.discovery.FilterReason
import jobs.agent.discovery.Salary
import jobs.agent.discovery.SalaryPeriod

data class MatchOutcome(val score: Int, val blocked: Boolean, val reasons: List<FilterReason>)

/** Deterministic score and reasons computed from validated verdicts. The model never sets the score. */
object MatchScoring {
    const val MUST_HAVE_WEIGHT = 3
    const val NICE_TO_HAVE_WEIGHT = 1
    const val SALARY_WEIGHT = 2

    fun score(verdicts: List<CriterionVerdict>, expectation: SalaryExpectation?, salary: Salary?): MatchOutcome {
        val reasons = mutableListOf<FilterReason>()
        var earned = 0
        var possible = 0
        for (v in verdicts) {
            val mustHave = v.criterion.importance == Criterion.MUST_HAVE
            val weight = if (mustHave) MUST_HAVE_WEIGHT else NICE_TO_HAVE_WEIGHT
            possible += weight
            if (v.verdict == Verdict.Met) earned += weight
            if (mustHave && v.verdict == Verdict.NotMet) {
                reasons += FilterReason(FilterReason.MUST_HAVE_NOT_MET, true, "\"${v.criterion.text}\" is not met. The posting says: \"${v.evidence}\"")
            }
        }
        if (expectation != null) {
            possible += SALARY_WEIGHT
            when (val comparison = compare(salary, expectation)) {
                null -> Unit
                else -> if (comparison.offered >= comparison.expected) {
                    earned += SALARY_WEIGHT
                } else {
                    reasons += FilterReason(
                        FilterReason.SALARY_BELOW_EXPECTATION, false,
                        "At most ${comparison.offered.toPlainString()} ${expectation.currency} per year, below the expected " +
                            "${comparison.expected.toPlainString()} ${expectation.currency} per year.",
                    )
                }
            }
        }
        val score = if (possible == 0) 0 else Math.round(100.0 * earned / possible).toInt()
        return MatchOutcome(score, reasons.any { it.blocking }, reasons)
    }

    data class Comparison(val offered: BigDecimal, val expected: BigDecimal)

    /** Annual amounts in the expectation's currency, or null when unknown. Currencies are never converted. */
    fun compare(salary: Salary?, expectation: SalaryExpectation): Comparison? {
        if (salary == null || salary.currency != expectation.currency) return null
        val offered = (salary.max ?: salary.min ?: return null).multiply(annualFactor(salary.period))
        val expected = expectation.amount.multiply(annualFactor(expectation.periodValue))
        return Comparison(offered.setScale(0, RoundingMode.HALF_UP), expected.setScale(0, RoundingMode.HALF_UP))
    }

    /** Full-time assumptions: 2080 hours, 52 weeks, 26 fortnights or 12 months per year. */
    fun annualFactor(period: SalaryPeriod): BigDecimal = BigDecimal.valueOf(
        when (period) {
            SalaryPeriod.Hourly -> 2080
            SalaryPeriod.Weekly -> 52
            SalaryPeriod.Fortnightly -> 26
            SalaryPeriod.Monthly -> 12
            SalaryPeriod.Annual -> 1
        },
    )
}
