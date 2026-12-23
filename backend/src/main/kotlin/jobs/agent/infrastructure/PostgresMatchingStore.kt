package jobs.agent.infrastructure

import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import jobs.agent.ai.AiSettings
import jobs.agent.ai.AiSettingsStore
import jobs.agent.ai.Charge
import jobs.agent.ai.Costs
import jobs.agent.ai.MonthlyUsage
import jobs.agent.ai.Reservation
import jobs.agent.ai.SpendLedger
import jobs.agent.ai.TokenUsage
import jobs.agent.discovery.CriterionResult
import jobs.agent.discovery.FilterReason
import jobs.agent.discovery.Salary
import jobs.agent.discovery.SalaryDto
import jobs.agent.discovery.SalaryPeriod
import jobs.agent.matching.Criterion
import jobs.agent.matching.MatchCandidate
import jobs.agent.matching.MatchRecord
import jobs.agent.matching.MatchStore
import jobs.agent.matching.MatchingProfile
import jobs.agent.matching.MatchingProfileStore
import jobs.agent.matching.PostingFacts
import jobs.agent.matching.SalaryExpectation
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

class PostgresMatchingStore(private val database: DataSource) : MatchingProfileStore, AiSettingsStore, SpendLedger, MatchStore {

    override fun matchingProfile(userId: UUID): MatchingProfile = database.connection.use { db ->
        db.prepareStatement("SELECT criteria::text, salary_minimum, salary_currency, salary_period FROM matching_profile WHERE user_id = ?").use {
            it.setObject(1, userId)
            it.executeQuery().use { rows ->
                if (!rows.next()) return@use MatchingProfile.EMPTY
                val minimum = rows.getBigDecimal(2)
                MatchingProfile(
                    Json.decodeFromString(criteriaSerializer, rows.getString(1)),
                    minimum?.let { SalaryExpectation(it.toDouble(), rows.getString(3), rows.getString(4)) },
                )
            }
        }
    }

    override fun replace(userId: UUID, profile: MatchingProfile): MatchingProfile {
        database.connection.use { db ->
            db.prepareStatement("""
                INSERT INTO matching_profile (user_id, criteria, salary_minimum, salary_currency, salary_period) VALUES (?, ?::jsonb, ?, ?, ?)
                ON CONFLICT (user_id) DO UPDATE SET criteria = EXCLUDED.criteria, salary_minimum = EXCLUDED.salary_minimum,
                    salary_currency = EXCLUDED.salary_currency, salary_period = EXCLUDED.salary_period, updated_at = now()
            """.trimIndent()).use {
                val salary = profile.salaryExpectation
                it.setObject(1, userId)
                it.setString(2, Json.encodeToString(criteriaSerializer, profile.criteria))
                it.setBigDecimal(3, salary?.amount)
                it.setString(4, salary?.currency)
                it.setString(5, salary?.period)
                it.executeUpdate()
            }
        }
        return matchingProfile(userId)
    }

    override fun settings(userId: UUID): AiSettings = database.connection.use { db ->
        db.prepareStatement("SELECT provider, model, monthly_limit_micros FROM ai_settings WHERE user_id = ?").use {
            it.setObject(1, userId)
            it.executeQuery().use { rows ->
                if (!rows.next()) AiSettings.DEFAULT
                else AiSettings(rows.getString(1), rows.getString(2), rows.getLong(3).takeUnless { rows.wasNull() })
            }
        }
    }

    override fun replace(userId: UUID, settings: AiSettings) {
        database.connection.use { db ->
            db.prepareStatement("""
                INSERT INTO ai_settings (user_id, provider, model, monthly_limit_micros) VALUES (?, ?, ?, ?)
                ON CONFLICT (user_id) DO UPDATE SET provider = EXCLUDED.provider, model = EXCLUDED.model,
                    monthly_limit_micros = EXCLUDED.monthly_limit_micros, updated_at = now()
            """.trimIndent()).use {
                it.setObject(1, userId)
                it.setString(2, settings.provider)
                it.setString(3, settings.model)
                if (settings.monthlyLimitMicros == null) it.setNull(4, Types.BIGINT) else it.setLong(4, settings.monthlyLimitMicros)
                it.executeUpdate()
            }
        }
    }

    override fun reserve(userId: UUID, charge: Charge, amountMicros: Long, now: Instant): Reservation? {
        require(amountMicros > 0)
        val period = Costs.periodStart(now)
        return database.connection.use { db ->
            db.transaction {
                // The settings row lock serializes reservations of one user, so concurrent calls cannot overspend.
                val limit = db.prepareStatement("SELECT monthly_limit_micros FROM ai_settings WHERE user_id = ? FOR UPDATE").use {
                    it.setObject(1, userId)
                    it.executeQuery().use { rows -> if (rows.next()) rows.getLong(1).takeUnless { rows.wasNull() } else null }
                }
                val used = db.prepareStatement("""
                    SELECT coalesce(sum(CASE status WHEN 'reserved' THEN reserved_micros WHEN 'settled' THEN cost_micros ELSE 0 END), 0)
                    FROM ai_spend WHERE user_id = ? AND period_start = ?
                """.trimIndent()).use {
                    it.setObject(1, userId)
                    it.setObject(2, period)
                    it.executeQuery().use { rows -> rows.next(); rows.getLong(1) }
                }
                if (limit == null || Math.addExact(used, amountMicros) > limit) null
                else db.prepareStatement("""
                    INSERT INTO ai_spend (user_id, period_start, provider, model, purpose, job_id, reserved_micros)
                    VALUES (?, ?, ?, ?, ?, (SELECT id FROM job_posting WHERE id = ?), ?) RETURNING id
                """.trimIndent()).use {
                    it.setObject(1, userId)
                    it.setObject(2, period)
                    it.setString(3, charge.provider)
                    it.setString(4, charge.model)
                    it.setString(5, charge.purpose)
                    it.setObject(6, charge.jobId)
                    it.setLong(7, amountMicros)
                    it.executeQuery().use { rows -> rows.next(); Reservation(rows.getLong(1), amountMicros) }
                }
            }
        }
    }

    override fun settle(reservation: Reservation, usage: TokenUsage?, costMicros: Long, outcome: String) {
        require(costMicros >= 0)
        database.connection.use { db ->
            db.prepareStatement("""
                UPDATE ai_spend SET status = 'settled', cost_micros = ?, outcome = ?, input_tokens = ?, output_tokens = ?,
                    cache_read_tokens = ?, cache_write_tokens = ?, settled_at = now()
                WHERE id = ? AND status = 'reserved'
            """.trimIndent()).use {
                it.setLong(1, costMicros)
                it.setString(2, outcome.take(40))
                listOf(usage?.input, usage?.output, usage?.cacheRead, usage?.cacheWrite).forEachIndexed { i, value ->
                    if (value == null) it.setNull(3 + i, Types.BIGINT) else it.setLong(3 + i, value)
                }
                it.setLong(7, reservation.id)
                it.executeUpdate()
            }
        }
    }

    override fun release(reservation: Reservation, outcome: String) {
        database.connection.use { db ->
            db.prepareStatement("UPDATE ai_spend SET status = 'released', outcome = ?, settled_at = now() WHERE id = ? AND status = 'reserved'").use {
                it.setString(1, outcome.take(40))
                it.setLong(2, reservation.id)
                it.executeUpdate()
            }
        }
    }

    override fun usage(userId: UUID, now: Instant): MonthlyUsage {
        val period = Costs.periodStart(now)
        return database.connection.use { db ->
            db.prepareStatement("""
                SELECT coalesce(sum(cost_micros) FILTER (WHERE status = 'settled'), 0),
                    coalesce(sum(reserved_micros) FILTER (WHERE status = 'reserved'), 0),
                    count(*) FILTER (WHERE status = 'settled')
                FROM ai_spend WHERE user_id = ? AND period_start = ?
            """.trimIndent()).use {
                it.setObject(1, userId)
                it.setObject(2, period)
                it.executeQuery().use { rows -> rows.next(); MonthlyUsage(period, rows.getLong(1), rows.getLong(2), rows.getInt(3)) }
            }
        }
    }

    override fun expireReservations(age: Duration): Int = database.connection.use { db ->
        db.prepareStatement("""
            UPDATE ai_spend SET status = 'settled', cost_micros = reserved_micros, outcome = 'abandoned', settled_at = now()
            WHERE status = 'reserved' AND created_at < now() - ? * interval '1 millisecond'
        """.trimIndent()).use {
            it.setLong(1, age.toMillis())
            it.executeUpdate()
        }
    }

    override fun candidates(userId: UUID, contextKey: ByteArray, limit: Int): List<MatchCandidate> = database.connection.use { db ->
        db.prepareStatement("""
            SELECT j.id, j.content_hash, j.title, j.company_name, j.employment_type, j.seniority, j.location_restrictions,
                j.salary_min, j.salary_max, j.salary_currency, j.salary_period, j.salary_provenance, j.description
            $UNASSESSED
            ORDER BY j.published_at DESC, j.id DESC LIMIT ?
        """.trimIndent()).use { stmt ->
            stmt.setObject(1, userId)
            stmt.setBytes(2, contextKey)
            stmt.setInt(3, limit)
            stmt.executeQuery().use { rows ->
                rows.collect {
                    val currency = getString("salary_currency")
                    val period = SalaryPeriod.fromWire(getString("salary_period"))
                    MatchCandidate(
                        jobId = getObject("id", UUID::class.java),
                        contentHash = getBytes("content_hash"),
                        posting = PostingFacts(
                            title = getString("title"),
                            companyName = getString("company_name"),
                            employmentType = getString("employment_type"),
                            seniority = strings("seniority"),
                            locationRestrictions = strings("location_restrictions"),
                            salary = if (currency != null && period != null) {
                                Salary(getBigDecimal("salary_min"), getBigDecimal("salary_max"), currency, period, getString("salary_provenance"))
                            } else null,
                            description = getString("description"),
                        ),
                    )
                }
            }
        }
    }

    override fun pending(userId: UUID, contextKey: ByteArray): Int = database.connection.use { db ->
        db.prepareStatement("SELECT count(*) $UNASSESSED").use {
            it.setObject(1, userId)
            it.setBytes(2, contextKey)
            it.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
        }
    }

    override fun record(userId: UUID, contextKey: ByteArray, record: MatchRecord) {
        database.connection.use { db ->
            // Selecting the posting skips the write when the posting was purged during the call.
            db.prepareStatement("""
                INSERT INTO job_match (user_id, job_id, evaluation_hash, status, score, blocked, criteria, salary, reasons,
                    input_truncated, model, spend_id)
                SELECT ?, j.id, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ? FROM job_posting j WHERE j.id = ?
                ON CONFLICT (user_id, job_id) DO UPDATE SET evaluation_hash = EXCLUDED.evaluation_hash, status = EXCLUDED.status,
                    score = EXCLUDED.score, blocked = EXCLUDED.blocked, criteria = EXCLUDED.criteria, salary = EXCLUDED.salary,
                    reasons = EXCLUDED.reasons, input_truncated = EXCLUDED.input_truncated, model = EXCLUDED.model,
                    spend_id = EXCLUDED.spend_id, assessed_at = now()
            """.trimIndent()).use {
                var i = 0
                it.setObject(++i, userId)
                it.setBytes(++i, MatchStore.evaluationHash(record.contentHash, contextKey))
                it.setString(++i, record.status.wire)
                if (record.score == null) it.setNull(++i, Types.SMALLINT) else it.setInt(++i, record.score)
                it.setBoolean(++i, record.blocked)
                it.setString(++i, Json.encodeToString(resultsSerializer, record.verdicts.map { v ->
                    CriterionResult(v.criterion.text, v.criterion.importance, v.verdict.wire, v.evidence)
                }))
                it.setString(++i, record.salary?.let { extracted ->
                    val s = extracted.salary
                    Json.encodeToString(SalaryDto.serializer(), SalaryDto(s.min?.toDouble(), s.max?.toDouble(), s.currency, s.period.wire, s.provenance, extracted.evidence))
                })
                it.setString(++i, Json.encodeToString(reasonsSerializer, record.reasons))
                it.setBoolean(++i, record.inputTruncated)
                it.setString(++i, record.model)
                if (record.spendId == null) it.setNull(++i, Types.BIGINT) else it.setLong(++i, record.spendId)
                it.setObject(++i, record.jobId)
                it.executeUpdate()
            }
        }
    }

    private companion object {
        val criteriaSerializer = ListSerializer(Criterion.serializer())
        val resultsSerializer = ListSerializer(CriterionResult.serializer())
        val reasonsSerializer = ListSerializer(FilterReason.serializer())

        /** Unblocked, unexpired, undismissed inbox jobs of user ? without an assessment for their content and context key ?. */
        const val UNASSESSED = """
            FROM inbox_entry e JOIN job_posting j ON j.id = e.job_id
            WHERE e.user_id = ? AND NOT e.blocked AND (j.expires_at IS NULL OR j.expires_at > now())
              AND NOT EXISTS (SELECT 1 FROM job_match m WHERE m.user_id = e.user_id AND m.job_id = e.job_id
                  AND m.evaluation_hash = sha256(j.content_hash || ?::bytea))
              AND NOT EXISTS (SELECT 1 FROM opportunity o WHERE o.user_id = e.user_id AND o.source = j.source
                  AND o.source_job_id = j.source_job_id AND o.decision = 'dismissed')
        """
    }
}
