package jobs.agent.infrastructure

import java.sql.Connection
import java.sql.ResultSet
import java.sql.Timestamp
import java.util.UUID
import javax.sql.DataSource
import jobs.agent.opportunities.ApplicationStatus
import jobs.agent.opportunities.ChangeResult
import jobs.agent.opportunities.Decision
import jobs.agent.opportunities.ListingAccess
import jobs.agent.opportunities.OpportunityKey
import jobs.agent.opportunities.OpportunityRecord
import jobs.agent.opportunities.OpportunityStore
import jobs.agent.opportunities.OpportunityView
import jobs.agent.opportunities.RecordedEvent
import jobs.agent.opportunities.Tracking
import jobs.agent.opportunities.TrackingChange
import jobs.agent.opportunities.TrackingEvent

class PostgresOpportunityStore(private val database: DataSource) : OpportunityStore {

    override fun track(userId: UUID, jobId: UUID, change: TrackingChange): ChangeResult {
        val initial = Tracking.EMPTY.changedBy(change)
        require(!initial.isEmpty) { "A new record needs a decision or a status" }
        return database.connection.use { db ->
            db.transaction {
                // One statement creates the record or locks the existing one, so concurrent requests share one record.
                // The inbox entry proves that this user's own discovery found the posting.
                val stored = db.prepareStatement("""
                    INSERT INTO opportunity (user_id, source, source_job_id, source_url, title, company_name, published_at,
                        decision, application_status)
                    SELECT e.user_id, j.source, j.source_job_id, j.source_url, j.title, j.company_name, j.published_at, ?, ?
                    FROM inbox_entry e JOIN job_posting j ON j.id = e.job_id
                    WHERE e.user_id = ? AND e.job_id = ?
                    ON CONFLICT (user_id, source, source_job_id) DO UPDATE SET updated_at = opportunity.updated_at
                    RETURNING id, decision, application_status, (xmax = 0) AS inserted
                """.trimIndent()).use {
                    it.setString(1, initial.decision.wire)
                    it.setString(2, initial.status.wire)
                    it.setObject(3, userId)
                    it.setObject(4, jobId)
                    it.executeQuery().use { rows ->
                        if (rows.next()) Triple(rows.getObject("id", UUID::class.java), rows.tracking(), rows.getBoolean("inserted")) else null
                    }
                }
                if (stored == null) ChangeResult.NotFound
                else {
                    val (id, current, inserted) = stored
                    if (inserted) {
                        db.append(id, initial.eventsSince(Tracking.EMPTY))
                        ChangeResult.Stored(db.record(userId, id), created = true)
                    } else db.applyChange(userId, id, current, change)
                }
            }
        }
    }

    override fun change(userId: UUID, id: UUID, change: TrackingChange): ChangeResult = database.connection.use { db ->
        db.transaction {
            val current = db.prepareStatement("SELECT decision, application_status FROM opportunity WHERE user_id = ? AND id = ? FOR UPDATE").use {
                it.setObject(1, userId)
                it.setObject(2, id)
                it.executeQuery().use { rows -> if (rows.next()) rows.tracking() else null }
            }
            if (current == null) ChangeResult.NotFound else db.applyChange(userId, id, current, change)
        }
    }

    override fun page(userId: UUID, view: OpportunityView, after: OpportunityKey?, limit: Int): List<OpportunityRecord> {
        val condition = when (view) {
            OpportunityView.Saved -> "o.decision = 'saved'"
            OpportunityView.Shortlisted -> "o.decision = 'shortlisted'"
            OpportunityView.Dismissed -> "o.decision = 'dismissed'"
            OpportunityView.Applications -> "o.application_status <> 'none'"
        }
        val keyset = if (after == null) "" else "AND (o.updated_at, o.id) < (?, ?)"
        return database.connection.use { db ->
            db.prepareStatement("$SELECT WHERE o.user_id = ? AND $condition $keyset ORDER BY o.updated_at DESC, o.id DESC LIMIT ?").use {
                var i = 0
                it.setObject(++i, userId)
                if (after != null) {
                    it.setTimestamp(++i, Timestamp.from(after.updatedAt))
                    it.setObject(++i, after.id)
                }
                it.setInt(++i, limit)
                it.executeQuery().use { rows -> rows.collect { toRecord() } }
            }
        }
    }

    override fun history(userId: UUID, id: UUID, limit: Int): List<RecordedEvent>? = database.connection.use { db ->
        // Every record has at least the entry that created it, so an empty result means the user has no such record.
        db.prepareStatement("""
            SELECT h.kind, h.value, h.recorded_at FROM opportunity_event h JOIN opportunity o ON o.id = h.opportunity_id
            WHERE o.user_id = ? AND o.id = ? ORDER BY h.id DESC LIMIT ?
        """.trimIndent()).use {
            it.setObject(1, userId)
            it.setObject(2, id)
            it.setInt(3, limit)
            it.executeQuery().use { rows ->
                rows.collect { RecordedEvent(TrackingEvent(getString("kind"), getString("value")), getTimestamp("recorded_at").toInstant()) }
            }.takeIf { events -> events.isNotEmpty() }
        }
    }

    /** Changes a record that this transaction has locked. */
    private fun Connection.applyChange(userId: UUID, id: UUID, current: Tracking, change: TrackingChange): ChangeResult {
        val next = current.changedBy(change)
        if (next.isEmpty) {
            prepareStatement("DELETE FROM opportunity WHERE user_id = ? AND id = ?").use {
                it.setObject(1, userId)
                it.setObject(2, id)
                it.executeUpdate()
            }
            return ChangeResult.Removed
        }
        if (next != current) {
            prepareStatement("UPDATE opportunity SET decision = ?, application_status = ?, updated_at = now() WHERE user_id = ? AND id = ?").use {
                it.setString(1, next.decision.wire)
                it.setString(2, next.status.wire)
                it.setObject(3, userId)
                it.setObject(4, id)
                it.executeUpdate()
            }
            append(id, next.eventsSince(current))
        }
        return ChangeResult.Stored(record(userId, id), created = false)
    }

    private fun Connection.append(id: UUID, events: List<TrackingEvent>) {
        prepareStatement("INSERT INTO opportunity_event (opportunity_id, kind, value) VALUES (?, ?, ?)").use {
            for (event in events) {
                it.setObject(1, id)
                it.setString(2, event.kind)
                it.setString(3, event.value)
                it.executeUpdate()
            }
        }
    }

    private fun Connection.record(userId: UUID, id: UUID): OpportunityRecord =
        prepareStatement("$SELECT WHERE o.user_id = ? AND o.id = ?").use {
            it.setObject(1, userId)
            it.setObject(2, id)
            it.executeQuery().use { rows ->
                check(rows.next()) { "The locked record disappeared" }
                rows.toRecord()
            }
        }

    private fun ResultSet.tracking() = Tracking(
        requireNotNull(Decision.fromWire(getString("decision"))),
        requireNotNull(ApplicationStatus.fromWire(getString("application_status"))),
    )

    private fun ResultSet.toRecord() = OpportunityRecord(
        id = getObject("id", UUID::class.java),
        source = getString("source"),
        sourceUrl = getString("source_url"),
        title = getString("title"),
        companyName = getString("company_name"),
        publishedAt = getTimestamp("published_at").toInstant(),
        tracking = tracking(),
        createdAt = getTimestamp("created_at").toInstant(),
        updatedAt = getTimestamp("updated_at").toInstant(),
        listing = getString("application_url")?.let { ListingAccess(it, getTimestamp("expires_at")?.toInstant()) },
    )

    private companion object {
        /** The posting is joined only while it is live. Its application link is never copied into the record. */
        const val SELECT = """
            SELECT o.id, o.source, o.source_url, o.title, o.company_name, o.published_at, o.decision, o.application_status,
                o.created_at, o.updated_at, j.application_url, j.expires_at
            FROM opportunity o LEFT JOIN job_posting j ON j.source = o.source AND j.source_job_id = o.source_job_id
                AND (j.expires_at IS NULL OR j.expires_at > now())
        """
    }
}
