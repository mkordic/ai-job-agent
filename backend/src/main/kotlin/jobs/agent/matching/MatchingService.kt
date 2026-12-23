package jobs.agent.matching

import java.security.MessageDigest
import java.time.Clock
import java.util.UUID
import jobs.agent.ai.AiCatalog
import jobs.agent.ai.AiFailure
import jobs.agent.ai.AiProvider
import jobs.agent.ai.AiSettingsStore
import jobs.agent.ai.ApiKeyVault
import jobs.agent.ai.Charge
import jobs.agent.ai.Costs
import jobs.agent.ai.KeyStatus
import jobs.agent.ai.Reservation
import jobs.agent.ai.SpendLedger
import jobs.agent.ai.StopKind
import jobs.agent.ai.StructuredReply
import jobs.agent.ai.StructuredRequest
import jobs.agent.discovery.FilterReason
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

data class MatchCandidate(val jobId: UUID, val contentHash: ByteArray, val posting: PostingFacts)

enum class MatchStatus(val wire: String) { Assessed("assessed"), NotAssessable("not_assessable") }

data class MatchRecord(
    val jobId: UUID,
    val contentHash: ByteArray,
    val status: MatchStatus,
    val score: Int?,
    val blocked: Boolean,
    val verdicts: List<CriterionVerdict>,
    val salary: ExtractedSalary?,
    val reasons: List<FilterReason>,
    val inputTruncated: Boolean,
    val model: String,
    val spendId: Long?,
)

/** Per-user assessments. Every operation is scoped to one user. */
interface MatchStore {
    /**
     * Unblocked, unexpired inbox jobs without an assessment for their current content and [contextKey], newest first.
     * Dismissed jobs are left out, so the user's AI budget is not spent on them.
     */
    fun candidates(userId: UUID, contextKey: ByteArray, limit: Int): List<MatchCandidate>
    fun pending(userId: UUID, contextKey: ByteArray): Int
    fun record(userId: UUID, contextKey: ByteArray, record: MatchRecord)

    companion object {
        /** Same digest as SQL sha256(content_hash || context_key). */
        fun evaluationHash(contentHash: ByteArray, contextKey: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").apply { update(contentHash); update(contextKey) }.digest()
    }
}

@Serializable
data class MatchingSummary(val assessed: Int, val notAssessable: Int, val remaining: Int, val budgetExhausted: Boolean, val costUsd: Double)

/** A run cannot start. [code] is the Problem code of the HTTP contract. */
class MatchingNotReady(val code: String) : Exception(code)

/**
 * Assesses inbox jobs against the user's criteria with the user's own key.
 * Each call reserves its maximum cost first, so the monthly limit holds even when calls fail or the process stops.
 */
class MatchingService(
    private val profiles: MatchingProfileStore,
    private val settings: AiSettingsStore,
    private val keys: ApiKeyVault,
    private val ledger: SpendLedger,
    private val matches: MatchStore,
    providers: List<AiProvider>,
    private val clock: Clock = Clock.systemUTC(),
    private val maxPerRun: Int = MAX_PER_RUN,
    /** Applies changed exclusions before candidates are chosen, so that no call is spent on a filtered job. */
    private val refreshInbox: (UUID) -> Unit = {},
) {
    private val providers = providers.associateBy { it.id }
    private val log = LoggerFactory.getLogger(MatchingService::class.java)

    /** Null when a run can start, otherwise the reason. */
    fun readiness(userId: UUID): String? {
        if (profiles.matchingProfile(userId).isEmpty) return NOT_READY_PROFILE
        val current = settings.settings(userId)
        if (current.monthlyLimitMicros == null || AiCatalog.model(current.provider, current.model) == null) return NOT_READY_AI
        return when (keys.state(userId, current.provider).status) {
            KeyStatus.Active -> null
            KeyStatus.Missing -> "key_missing"
            KeyStatus.Rejected -> "key_rejected"
            KeyStatus.Unreadable -> "key_unreadable"
        }
    }

    suspend fun run(userId: UUID): MatchingSummary {
        withContext(Dispatchers.IO) { readiness(userId) }?.let { throw MatchingNotReady(it) }
        val profile = withContext(Dispatchers.IO) { profiles.matchingProfile(userId) }
        val current = withContext(Dispatchers.IO) { settings.settings(userId) }
        val model = AiCatalog.model(current.provider, current.model) ?: throw MatchingNotReady(NOT_READY_AI)
        val provider = providers[current.provider] ?: throw MatchingNotReady(NOT_READY_AI)
        val key = withContext(Dispatchers.IO) { keys.reveal(userId, current.provider) } ?: throw MatchingNotReady("key_unreadable")
        val context = profile.contextKey()
        val shared = MatchPrompt.criteriaBlock(profile.criteria)
        val candidates = withContext(Dispatchers.IO) {
            refreshInbox(userId)
            matches.candidates(userId, context, maxPerRun)
        }

        var assessed = 0
        var notAssessable = 0
        var costMicros = 0L
        var exhausted = false
        provider.open(key.value).use { session ->
            for (candidate in candidates) {
                // Removing the key or changing the criteria takes effect before the next call, not after the run.
                if (!withContext(Dispatchers.IO) { stillCurrent(userId, current.provider, key.version, context) }) {
                    log.atInfo().log("Matching run stopped because the key or the criteria changed")
                    break
                }
                val prepared = MatchPrompt.prepare(candidate.posting)
                val request = StructuredRequest(
                    model = model.id,
                    instructions = MatchPrompt.instructions,
                    sharedContext = shared,
                    subject = MatchPrompt.subject(prepared),
                    schema = MatchPrompt.schema,
                    maxOutputTokens = MatchPrompt.MAX_OUTPUT_TOKENS,
                )
                val bound = request.inputTokenBound()
                if (bound > model.maxInputTokens) {
                    withContext(Dispatchers.IO) { matches.record(userId, context, notAssessable(candidate, prepared.truncated, model.id, null)) }
                    notAssessable++
                    continue
                }
                val charge = Charge(provider.id, model.id, PURPOSE, candidate.jobId)
                val maxCost = Costs.maxCost(model.price, bound, request.maxOutputTokens.toLong())
                val reservation = withContext(Dispatchers.IO) { ledger.reserve(userId, charge, maxCost, clock.instant()) }
                if (reservation == null) {
                    exhausted = true
                    break
                }
                val reply = call(userId, provider.id, key.version, reservation) { session.complete(request) }
                // Fallbacks are not enabled, so the requested model served the call. Prefer its catalog price if it differs.
                val price = AiCatalog.model(provider.id, reply.model)?.price ?: model.price
                val actual = Costs.actualCost(price, reply.usage)
                if (actual > reservation.amountMicros) {
                    log.atWarn().addKeyValue("reservedMicros", reservation.amountMicros).addKeyValue("costMicros", actual).log("AI cost exceeded its reservation")
                }
                withContext(Dispatchers.IO + NonCancellable) { ledger.settle(reservation, reply.usage, actual, reply.stop.name.lowercase()) }
                costMicros += actual
                val record = assess(candidate, profile, prepared, reply, reservation.id)
                withContext(Dispatchers.IO) { matches.record(userId, context, record) }
                if (record.status == MatchStatus.Assessed) assessed++ else notAssessable++
            }
        }
        val remaining = withContext(Dispatchers.IO) { matches.pending(userId, context) }
        log.atInfo().addKeyValue("assessed", assessed).addKeyValue("notAssessable", notAssessable)
            .addKeyValue("remaining", remaining).addKeyValue("budgetExhausted", exhausted).addKeyValue("costMicros", costMicros)
            .log("Matching run finished")
        return MatchingSummary(assessed, notAssessable, remaining, exhausted, Costs.usd(costMicros))
    }

    /** The run continues only while the key it opened and the criteria it assesses are still the user's current ones. */
    private fun stillCurrent(userId: UUID, provider: String, keyVersion: String, context: ByteArray): Boolean =
        keys.isCurrent(userId, provider, keyVersion) && profiles.matchingProfile(userId).contextKey().contentEquals(context)

    /** Ends the reservation according to whether the provider may have billed the failed call. */
    private suspend fun call(
        userId: UUID, provider: String, keyVersion: String, reservation: Reservation, block: suspend () -> StructuredReply,
    ): StructuredReply {
        try {
            return block()
        } catch (e: AiFailure) {
            withContext(Dispatchers.IO + NonCancellable) {
                if (e is AiFailure.OutcomeUnknown) ledger.settle(reservation, null, reservation.amountMicros, OUTCOME_UNKNOWN)
                else ledger.release(reservation, e::class.simpleName.orEmpty().lowercase())
                if (e is AiFailure.CredentialRejected) keys.markRejected(userId, provider, keyVersion)
            }
            throw e
        } catch (e: Throwable) {
            // Cancellation or an unexpected error after the request may have been sent. Charge the maximum.
            withContext(Dispatchers.IO + NonCancellable) { ledger.settle(reservation, null, reservation.amountMicros, OUTCOME_UNKNOWN) }
            throw e
        }
    }

    private fun assess(candidate: MatchCandidate, profile: MatchingProfile, prepared: PreparedPosting, reply: StructuredReply, spendId: Long): MatchRecord {
        val assessment = reply.text?.takeIf { reply.stop == StopKind.Completed }
            ?.let { MatchValidator.validate(it, profile.criteria, prepared.quotable) }
        if (assessment == null) {
            log.atWarn().addKeyValue("stop", reply.stop).addKeyValue("job", candidate.jobId).log("Assessment not usable")
            return notAssessable(candidate, prepared.truncated, reply.model, spendId)
        }
        val listed = candidate.posting.salary
        val extracted = assessment.salary.takeIf { listed == null }
        val outcome = MatchScoring.score(assessment.verdicts, profile.salaryExpectation, listed ?: extracted?.salary)
        return MatchRecord(
            jobId = candidate.jobId,
            contentHash = candidate.contentHash,
            status = MatchStatus.Assessed,
            score = outcome.score,
            blocked = outcome.blocked,
            verdicts = assessment.verdicts,
            salary = extracted,
            reasons = outcome.reasons,
            inputTruncated = prepared.truncated,
            model = reply.model,
            spendId = spendId,
        )
    }

    private fun notAssessable(candidate: MatchCandidate, truncated: Boolean, model: String, spendId: Long?) = MatchRecord(
        candidate.jobId, candidate.contentHash, MatchStatus.NotAssessable, null, false, emptyList(), null, emptyList(), truncated, model, spendId,
    )

    companion object {
        const val MAX_PER_RUN = 20
        const val PURPOSE = "job_match"
        const val OUTCOME_UNKNOWN = "unknown"
        const val NOT_READY_PROFILE = "matching_profile_empty"
        const val NOT_READY_AI = "ai_not_configured"
    }
}
