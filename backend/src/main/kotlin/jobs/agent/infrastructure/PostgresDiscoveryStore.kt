package jobs.agent.infrastructure

import java.sql.ResultSet
import java.sql.Timestamp
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import javax.sql.DataSource
import jobs.agent.discovery.DiscoveryCursors
import jobs.agent.discovery.DiscoveryRuns
import jobs.agent.discovery.DiscoverySchedule
import jobs.agent.discovery.DuplicateRef
import jobs.agent.discovery.Evaluation
import jobs.agent.discovery.CriterionResult
import jobs.agent.discovery.FilterReason
import jobs.agent.discovery.InboxCandidate
import jobs.agent.discovery.InboxCounts
import jobs.agent.discovery.InboxItem
import jobs.agent.discovery.InboxSort
import jobs.agent.discovery.JobCatalog
import jobs.agent.discovery.JobFacts
import jobs.agent.discovery.JobInbox
import jobs.agent.discovery.JobOpportunity
import jobs.agent.discovery.PageKey
import jobs.agent.discovery.ProfileFacts
import jobs.agent.discovery.QueryCursor
import jobs.agent.discovery.Salary
import jobs.agent.discovery.SalaryDto
import jobs.agent.discovery.SalaryPeriod
import jobs.agent.discovery.SearchPreferences
import jobs.agent.discovery.SearchPreferencesStore
import jobs.agent.discovery.SourceJob
import jobs.agent.discovery.StoredJob
import jobs.agent.discovery.StoredMatch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class PostgresDiscoveryStore(private val database: DataSource) :
    SearchPreferencesStore, ProfileFacts, JobCatalog, DiscoveryCursors, JobInbox, DiscoverySchedule {

    override fun preferences(userId: UUID): SearchPreferences = database.connection.use { db ->
        db.prepareStatement("SELECT search_terms, excluded_terms FROM search_preferences WHERE user_id = ?").use {
            it.setObject(1, userId)
            it.executeQuery().use { rows ->
                if (rows.next()) SearchPreferences(rows.strings("search_terms"), rows.strings("excluded_terms"))
                else SearchPreferences.EMPTY
            }
        }
    }

    override fun replace(userId: UUID, preferences: SearchPreferences): SearchPreferences = database.connection.use { db ->
        db.prepareStatement("""
            INSERT INTO search_preferences (user_id, search_terms, excluded_terms) VALUES (?, ?, ?)
            ON CONFLICT (user_id) DO UPDATE SET search_terms = EXCLUDED.search_terms,
                excluded_terms = EXCLUDED.excluded_terms, updated_at = now()
        """.trimIndent()).use {
            it.setObject(1, userId)
            it.setArray(2, db.createArrayOf("text", preferences.searchTerms.toTypedArray()))
            it.setArray(3, db.createArrayOf("text", preferences.excludedTerms.toTypedArray()))
            it.executeUpdate()
        }
        preferences
    }

    override fun countryCode(userId: UUID): String? = database.connection.use { db ->
        db.prepareStatement("SELECT country_code FROM app_user WHERE id = ?").use {
            it.setObject(1, userId)
            it.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
        }
    }

    override fun upsert(job: SourceJob): StoredJob = database.connection.use { db ->
        db.transaction {
            val id = db.prepareStatement("""
                INSERT INTO job_posting (source, source_job_id, source_url, application_url, title, company_name, excerpt,
                    description, employment_type, seniority, categories, location_restrictions, timezone_restrictions,
                    salary_min, salary_max, salary_currency, salary_period, salary_provenance, published_at, expires_at,
                    content_hash, dedup_key)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (source, source_job_id) DO UPDATE SET source_url = EXCLUDED.source_url,
                    application_url = EXCLUDED.application_url, title = EXCLUDED.title, company_name = EXCLUDED.company_name,
                    excerpt = EXCLUDED.excerpt, description = EXCLUDED.description, employment_type = EXCLUDED.employment_type,
                    seniority = EXCLUDED.seniority, categories = EXCLUDED.categories,
                    location_restrictions = EXCLUDED.location_restrictions, timezone_restrictions = EXCLUDED.timezone_restrictions,
                    salary_min = EXCLUDED.salary_min, salary_max = EXCLUDED.salary_max, salary_currency = EXCLUDED.salary_currency,
                    salary_period = EXCLUDED.salary_period, salary_provenance = EXCLUDED.salary_provenance,
                    published_at = EXCLUDED.published_at, expires_at = EXCLUDED.expires_at, content_hash = EXCLUDED.content_hash,
                    dedup_key = EXCLUDED.dedup_key, last_seen_at = now()
                RETURNING id
            """.trimIndent()).use { stmt ->
                var i = 0
                stmt.setString(++i, job.source)
                stmt.setString(++i, job.sourceJobId)
                stmt.setString(++i, job.sourceUrl)
                stmt.setString(++i, job.applicationUrl)
                stmt.setString(++i, job.title)
                stmt.setString(++i, job.companyName)
                stmt.setString(++i, job.excerpt)
                stmt.setString(++i, job.description)
                stmt.setString(++i, job.employmentType)
                stmt.setArray(++i, db.createArrayOf("text", job.seniority.toTypedArray()))
                stmt.setArray(++i, db.createArrayOf("text", job.categories.toTypedArray()))
                stmt.setArray(++i, db.createArrayOf("text", job.locationRestrictions.toTypedArray()))
                stmt.setArray(++i, db.createArrayOf("float8", job.timezoneRestrictions.toTypedArray()))
                stmt.setBigDecimal(++i, job.salary?.min)
                stmt.setBigDecimal(++i, job.salary?.max)
                stmt.setString(++i, job.salary?.currency)
                stmt.setString(++i, job.salary?.period?.wire)
                stmt.setString(++i, job.salary?.provenance)
                stmt.setTimestamp(++i, Timestamp.from(job.publishedAt))
                if (job.expiresAt == null) stmt.setNull(++i, Types.TIMESTAMP_WITH_TIMEZONE)
                else stmt.setTimestamp(++i, Timestamp.from(job.expiresAt))
                stmt.setBytes(++i, job.contentHash())
                stmt.setString(++i, job.dedupKey)
                stmt.executeQuery().use { rows -> rows.next(); rows.getObject(1, UUID::class.java) }
            }
            // The earliest active posting with the same company and title stays canonical.
            val duplicateOf = db.prepareStatement("""
                UPDATE job_posting j SET duplicate_of = (
                    SELECT c.id FROM job_posting c
                    WHERE c.dedup_key = j.dedup_key AND c.id <> j.id AND c.duplicate_of IS NULL
                      AND (c.expires_at IS NULL OR c.expires_at > now())
                      AND (c.first_seen_at, c.id) < (j.first_seen_at, j.id)
                    ORDER BY c.first_seen_at, c.id LIMIT 1)
                WHERE j.id = ? RETURNING duplicate_of
            """.trimIndent()).use { stmt ->
                stmt.setObject(1, id)
                stmt.executeQuery().use { rows -> rows.next(); rows.getObject(1, UUID::class.java) }
            }
            StoredJob(id, duplicateOf)
        }
    }

    override fun purgeExpired(): Int = database.connection.use { db ->
        db.prepareStatement("DELETE FROM job_posting WHERE expires_at <= now()").use { it.executeUpdate() }
    }

    override fun cursor(userId: UUID, source: String, queryKey: String): QueryCursor? = database.connection.use { db ->
        db.prepareStatement("""
            SELECT newest_published_at, last_fetched_at FROM discovery_cursor WHERE user_id = ? AND source = ? AND query_key = ?
        """.trimIndent()).use {
            it.setObject(1, userId)
            it.setString(2, source)
            it.setString(3, queryKey)
            it.executeQuery().use { rows ->
                if (rows.next()) QueryCursor(rows.getTimestamp(1)?.toInstant(), rows.getTimestamp(2).toInstant()) else null
            }
        }
    }

    override fun save(userId: UUID, source: String, queryKey: String, newestPublishedAt: Instant?, fetchedAt: Instant) {
        database.connection.use { db ->
            db.prepareStatement("""
                INSERT INTO discovery_cursor (user_id, source, query_key, newest_published_at, last_fetched_at) VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (user_id, source, query_key) DO UPDATE SET
                    newest_published_at = greatest(discovery_cursor.newest_published_at, EXCLUDED.newest_published_at),
                    last_fetched_at = EXCLUDED.last_fetched_at
            """.trimIndent()).use {
                it.setObject(1, userId)
                it.setString(2, source)
                it.setString(3, queryKey)
                if (newestPublishedAt == null) it.setNull(4, Types.TIMESTAMP_WITH_TIMEZONE)
                else it.setTimestamp(4, Timestamp.from(newestPublishedAt))
                it.setTimestamp(5, Timestamp.from(fetchedAt))
                it.executeUpdate()
            }
        }
    }

    override fun candidates(userId: UUID, jobIds: Collection<UUID>): List<InboxCandidate> = database.connection.use { db ->
        db.prepareStatement("$CANDIDATE_SELECT WHERE j.id = ANY(?)").use {
            it.setArray(1, db.createArrayOf("uuid", jobIds.toTypedArray()))
            it.executeQuery().use { rows -> rows.collect { toCandidate() } }
        }
    }

    override fun stale(userId: UUID, contextKey: ByteArray, limit: Int): List<InboxCandidate> = database.connection.use { db ->
        db.prepareStatement("""
            $CANDIDATE_SELECT JOIN inbox_entry e ON e.job_id = j.id
            WHERE e.user_id = ? AND e.evaluation_hash <> $EVALUATION_HASH_OF_JOB
            ORDER BY j.id LIMIT ?
        """.trimIndent()).use {
            it.setObject(1, userId)
            it.setBytes(2, contextKey)
            it.setInt(3, limit)
            it.executeQuery().use { rows -> rows.collect { toCandidate() } }
        }
    }

    override fun record(userId: UUID, contextKey: ByteArray, evaluations: List<Evaluation>): Int {
        if (evaluations.isEmpty()) return 0
        val hex = HexFormat.of()
        return database.connection.use { db ->
            db.transaction {
                // One statement per batch. Rows whose posting was purged meanwhile drop out of the join.
                evaluations.chunked(RECORD_BATCH).sumOf { batch ->
                    db.prepareStatement("""
                        INSERT INTO inbox_entry (user_id, job_id, blocked, reasons, evaluation_hash)
                        SELECT ?, j.id, v.blocked, v.reasons::jsonb, $EVALUATION_HASH_OF_VALUES
                        FROM unnest(?::uuid[], ?::boolean[], ?::text[], ?::text[], ?::text[])
                            AS v(job_id, blocked, reasons, content_hash, duplicate_of)
                        JOIN job_posting j ON j.id = v.job_id
                        ON CONFLICT (user_id, job_id) DO UPDATE SET blocked = EXCLUDED.blocked, reasons = EXCLUDED.reasons,
                            evaluation_hash = EXCLUDED.evaluation_hash, evaluated_at = now()
                        RETURNING (xmax = 0) AS inserted
                    """.trimIndent()).use { stmt ->
                        stmt.setObject(1, userId)
                        stmt.setBytes(2, contextKey)
                        stmt.setArray(3, db.createArrayOf("uuid", batch.map { it.candidate.jobId }.toTypedArray()))
                        stmt.setArray(4, db.createArrayOf("boolean", batch.map { it.blocked }.toTypedArray()))
                        stmt.setArray(5, db.createArrayOf("text", batch.map { Json.encodeToString(reasonsSerializer, it.reasons) }.toTypedArray()))
                        stmt.setArray(6, db.createArrayOf("text", batch.map { hex.formatHex(it.candidate.contentHash) }.toTypedArray()))
                        stmt.setArray(7, db.createArrayOf("text", batch.map { it.candidate.duplicateOf?.toString().orEmpty() }.toTypedArray()))
                        stmt.executeQuery().use { rows -> var inserted = 0; while (rows.next()) if (rows.getBoolean(1)) inserted++; inserted }
                    }
                }
            }
        }
    }

    override fun page(
        userId: UUID, blocked: Boolean, sort: InboxSort, after: PageKey?, limit: Int, matchContext: ByteArray?,
    ): List<InboxItem> = database.connection.use { db ->
        val keyset = when {
            after == null -> ""
            sort == InboxSort.Rank -> "WHERE (x.rank, x.published_at, x.id) < (?, ?, ?)"
            else -> "WHERE (x.published_at, x.id) < (?, ?)"
        }
        val order = if (sort == InboxSort.Rank) "x.rank DESC, x.published_at DESC, x.id DESC" else "x.published_at DESC, x.id DESC"
        db.prepareStatement("""
            SELECT * FROM (
                SELECT j.id, j.source, j.source_url, j.application_url, j.title, j.company_name, j.excerpt, j.employment_type,
                    j.seniority, j.salary_min, j.salary_max, j.salary_currency, j.salary_period, j.salary_provenance,
                    j.location_restrictions, j.published_at, j.expires_at, e.reasons::text AS reasons,
                    m.status AS match_status, m.score AS match_score, m.blocked AS match_blocked, m.criteria::text AS match_criteria,
                    m.salary::text AS match_salary, m.reasons::text AS match_reasons, m.input_truncated AS match_truncated,
                    m.model AS match_model, m.assessed_at AS match_assessed_at,
                    o.id AS opportunity_id, o.decision AS opportunity_decision, o.application_status AS opportunity_status,
                    CASE WHEN m.status = 'assessed' THEN m.score::int ELSE ${StoredMatch.UNRANKED} END AS rank
                FROM inbox_entry e JOIN job_posting j ON j.id = e.job_id
                LEFT JOIN job_match m ON ${currentMatch(matchContext)}
                $OPPORTUNITY_JOIN
                WHERE e.user_id = ? AND $NOT_DISMISSED AND (e.blocked OR coalesce(m.blocked, false)) = ?
                    AND (j.expires_at IS NULL OR j.expires_at > now())
            ) x $keyset
            ORDER BY $order LIMIT ?
        """.trimIndent()).use { stmt ->
            var i = 0
            if (matchContext != null) stmt.setBytes(++i, matchContext)
            stmt.setObject(++i, userId)
            stmt.setBoolean(++i, blocked)
            if (after != null) {
                if (sort == InboxSort.Rank) stmt.setInt(++i, requireNotNull(after.rank))
                stmt.setTimestamp(++i, Timestamp.from(after.publishedAt))
                stmt.setObject(++i, after.jobId)
            }
            stmt.setInt(++i, limit)
            stmt.executeQuery().use { rows ->
                rows.collect {
                    val currency = getString("salary_currency")
                    val period = SalaryPeriod.fromWire(getString("salary_period"))
                    InboxItem(
                        jobId = getObject("id", UUID::class.java),
                        source = getString("source"),
                        sourceUrl = getString("source_url"),
                        applicationUrl = getString("application_url"),
                        title = getString("title"),
                        companyName = getString("company_name"),
                        excerpt = getString("excerpt"),
                        employmentType = getString("employment_type"),
                        seniority = strings("seniority"),
                        salary = if (currency != null && period != null) {
                            Salary(getBigDecimal("salary_min"), getBigDecimal("salary_max"), currency, period, getString("salary_provenance"))
                        } else null,
                        locationRestrictions = strings("location_restrictions"),
                        publishedAt = getTimestamp("published_at").toInstant(),
                        expiresAt = getTimestamp("expires_at")?.toInstant(),
                        reasons = Json.decodeFromString(reasonsSerializer, getString("reasons")),
                        match = getString("match_status")?.let { status ->
                            StoredMatch(
                                status = status,
                                score = getInt("match_score").takeUnless { wasNull() },
                                blocked = getBoolean("match_blocked"),
                                criteria = Json.decodeFromString(criteriaSerializer, getString("match_criteria")),
                                salary = getString("match_salary")?.let { Json.decodeFromString(SalaryDto.serializer(), it) },
                                reasons = Json.decodeFromString(reasonsSerializer, getString("match_reasons")),
                                inputTruncated = getBoolean("match_truncated"),
                                model = getString("match_model"),
                                assessedAt = getTimestamp("match_assessed_at").toInstant(),
                            )
                        },
                        opportunity = getString("opportunity_id")?.let {
                            JobOpportunity(it, getString("opportunity_decision"), getString("opportunity_status"))
                        },
                    )
                }
            }
        }
    }

    override fun counts(userId: UUID, matchContext: ByteArray?): InboxCounts = database.connection.use { db ->
        db.prepareStatement("""
            SELECT count(*) FILTER (WHERE NOT (e.blocked OR coalesce(m.blocked, false))),
                count(*) FILTER (WHERE e.blocked OR coalesce(m.blocked, false))
            FROM inbox_entry e JOIN job_posting j ON j.id = e.job_id
            LEFT JOIN job_match m ON ${currentMatch(matchContext)}
            $OPPORTUNITY_JOIN
            WHERE e.user_id = ? AND $NOT_DISMISSED AND (j.expires_at IS NULL OR j.expires_at > now())
        """.trimIndent()).use {
            var i = 0
            if (matchContext != null) it.setBytes(++i, matchContext)
            it.setObject(++i, userId)
            it.executeQuery().use { rows -> rows.next(); InboxCounts(rows.getInt(1), rows.getInt(2)) }
        }
    }

    override fun enqueueDue(interval: Duration): Int = database.connection.use { db ->
        db.prepareStatement("""
            INSERT INTO task (kind, user_id, payload, priority, idempotency_key, max_attempts)
            SELECT ?, p.user_id, ?::jsonb, ?, ? || p.user_id::text, ?
            FROM search_preferences p
            WHERE cardinality(p.search_terms) > 0 AND NOT EXISTS (
                SELECT 1 FROM task t WHERE t.kind = ? AND t.user_id = p.user_id
                  AND (t.status IN ('pending', 'running') OR t.created_at > now() - ? * interval '1 millisecond'))
            ON CONFLICT (idempotency_key) WHERE status IN ('pending', 'running') DO NOTHING
        """.trimIndent()).use {
            it.setString(1, DiscoveryRuns.KIND)
            it.setString(2, JsonObject(mapOf(DiscoveryRuns.TRIGGER to JsonPrimitive(DiscoveryRuns.SCHEDULED))).toString())
            it.setInt(3, DiscoveryRuns.SCHEDULED_PRIORITY)
            it.setString(4, DiscoveryRuns.KIND + ":")
            it.setInt(5, DiscoveryRuns.MAX_ATTEMPTS)
            it.setString(6, DiscoveryRuns.KIND)
            it.setLong(7, interval.toMillis())
            it.executeUpdate()
        }
    }

    private fun ResultSet.toCandidate(): InboxCandidate {
        val duplicateOf = getObject("duplicate_of", UUID::class.java)
        val duplicateTitle = getString("duplicate_title")
        return InboxCandidate(
            jobId = getObject("id", UUID::class.java),
            contentHash = getBytes("content_hash"),
            duplicateOf = duplicateOf,
            facts = JobFacts(
                title = getString("title"),
                companyName = getString("company_name"),
                categories = strings("categories"),
                description = getString("description"),
                locationRestrictions = strings("location_restrictions"),
                salaryDisclosed = getString("salary_currency") != null,
                duplicateOf = if (duplicateOf != null && duplicateTitle != null) DuplicateRef(duplicateTitle, getString("duplicate_company")) else null,
            ),
        )
    }

    private companion object {
        val reasonsSerializer = ListSerializer(FilterReason.serializer())
        val criteriaSerializer = ListSerializer(CriterionResult.serializer())

        /** Join condition for an assessment of the job's current content in the user's current matching context. */
        fun currentMatch(matchContext: ByteArray?) = if (matchContext == null) "false"
            else "m.user_id = e.user_id AND m.job_id = e.job_id AND m.evaluation_hash = sha256(j.content_hash || ?::bytea)"

        /** The user's own record for the posting of inbox entry e. The source identity survives a removed and relisted posting. */
        const val OPPORTUNITY_JOIN =
            "LEFT JOIN opportunity o ON o.user_id = e.user_id AND o.source = j.source AND o.source_job_id = j.source_job_id"
        const val NOT_DISMISSED = "o.decision IS DISTINCT FROM 'dismissed'"

        const val CANDIDATE_SELECT = """
            SELECT j.id, j.content_hash, j.duplicate_of, j.title, j.company_name, j.categories, j.description,
                j.location_restrictions, j.salary_currency, d.title AS duplicate_title, d.company_name AS duplicate_company
            FROM job_posting j LEFT JOIN job_posting d ON d.id = j.duplicate_of
        """

        // Both expressions define the same digest: job content, duplicate link and the user's evaluation context.
        const val EVALUATION_HASH_OF_JOB = "sha256(j.content_hash || convert_to(coalesce(j.duplicate_of::text, ''), 'UTF8') || ?::bytea)"
        const val EVALUATION_HASH_OF_VALUES = "sha256(decode(v.content_hash, 'hex') || convert_to(v.duplicate_of, 'UTF8') || ?::bytea)"
        const val RECORD_BATCH = 1_000
    }
}
