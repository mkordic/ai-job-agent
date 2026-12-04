package jobs.agent.ai

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/** Token counts reported by the provider for one call. */
data class TokenUsage(val input: Long, val output: Long, val cacheRead: Long, val cacheWrite: Long) {
    init {
        require(input >= 0 && output >= 0 && cacheRead >= 0 && cacheWrite >= 0)
    }
}

/** Money is held as whole micro-USD. Costs round up so that the ledger never understates spend. */
object Costs {
    const val MICROS_PER_USD = 1_000_000L

    /** Upper bound for one call: every input token at the cache write price plus every allowed output token. */
    fun maxCost(price: ModelPrice, inputTokenBound: Long, maxOutputTokens: Long): Long = nanosToMicros(
        Math.addExact(Math.multiplyExact(inputTokenBound, price.cacheWrite), Math.multiplyExact(maxOutputTokens, price.output)),
    )

    fun actualCost(price: ModelPrice, usage: TokenUsage): Long = nanosToMicros(
        listOf(
            Math.multiplyExact(usage.input, price.input),
            Math.multiplyExact(usage.cacheWrite, price.cacheWrite),
            Math.multiplyExact(usage.cacheRead, price.cacheRead),
            Math.multiplyExact(usage.output, price.output),
        ).reduce(Math::addExact),
    )

    fun nanosToMicros(nanos: Long): Long = Math.ceilDiv(nanos, 1_000L)

    fun usd(micros: Long): Double = micros.toDouble() / MICROS_PER_USD

    /** Accepts positive amounts with at most two decimal places. */
    fun microsFromUsd(usd: Double): Long? {
        if (!usd.isFinite() || usd <= 0.0) return null
        val cents = Math.round(usd * 100)
        if (kotlin.math.abs(usd * 100 - cents) > 1e-6) return null
        return cents * 10_000L
    }

    fun periodStart(now: Instant): LocalDate = LocalDate.ofInstant(now, ZoneOffset.UTC).withDayOfMonth(1)
}

/** What a call is for. Stored with each ledger entry. */
data class Charge(val provider: String, val model: String, val purpose: String, val jobId: UUID?)

data class Reservation(val id: Long, val amountMicros: Long)

data class MonthlyUsage(val periodStart: LocalDate, val spentMicros: Long, val reservedMicros: Long, val calls: Int)

/**
 * Explicit per-user monthly spend limits for BYOK calls (ADR-006).
 * A call may start only after [reserve] succeeds, and every reservation ends in [settle] or [release].
 */
interface SpendLedger {
    /**
     * Atomically reserves [amountMicros] when this month's settled and reserved spend plus the amount stays within
     * the user's limit. Returns null when the user has no limit or the limit would be exceeded.
     */
    fun reserve(userId: UUID, charge: Charge, amountMicros: Long, now: Instant): Reservation?
    /** Records the cost computed from reported usage. A null [usage] means the outcome is unknown. */
    fun settle(reservation: Reservation, usage: TokenUsage?, costMicros: Long, outcome: String)
    /** Ends a reservation for a call the provider did not bill, such as a rejected request. */
    fun release(reservation: Reservation, outcome: String)
    fun usage(userId: UUID, now: Instant): MonthlyUsage
    /** Charges reservations left open longer than [age], for example after a crash, at their reserved maximum. */
    fun expireReservations(age: Duration): Int
}
