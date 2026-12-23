package jobs.agent.opportunities

import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.UUID
import jobs.agent.discovery.ConnectorRegistry
import jobs.agent.discovery.InvalidCursor
import jobs.agent.discovery.SourceAttribution
import kotlinx.serialization.Serializable

/** What the user wants to do with a job. */
enum class Decision(val wire: String) {
    None("none"), Saved("saved"), Shortlisted("shortlisted"), Dismissed("dismissed");

    companion object {
        fun fromWire(value: String): Decision? = entries.firstOrNull { it.wire == value }
    }
}

/** Set by the user by hand. The service never applies and never changes it on its own. */
enum class ApplicationStatus(val wire: String) {
    None("none"), Applied("applied"), Interview("interview"), Offer("offer"), Rejected("rejected"), Withdrawn("withdrawn");

    companion object {
        fun fromWire(value: String): ApplicationStatus? = entries.firstOrNull { it.wire == value }
    }
}

/** One dated history entry: which of the two values changed, and to what. */
data class TrackingEvent(val kind: String, val value: String) {
    companion object {
        const val DECISION = "decision"
        const val APPLICATION_STATUS = "application_status"
    }
}

/** A requested change. Null keeps the current value; None undoes it. */
data class TrackingChange(val decision: Decision?, val status: ApplicationStatus?)

/** The two independent values of a record. A record without either has nothing left to track. */
data class Tracking(val decision: Decision, val status: ApplicationStatus) {
    val isEmpty: Boolean get() = decision == Decision.None && status == ApplicationStatus.None

    fun changedBy(change: TrackingChange) = Tracking(change.decision ?: decision, change.status ?: status)

    /** History entries for the values that differ from [before]. */
    fun eventsSince(before: Tracking): List<TrackingEvent> = buildList {
        if (decision != before.decision) add(TrackingEvent(TrackingEvent.DECISION, decision.wire))
        if (status != before.status) add(TrackingEvent(TrackingEvent.APPLICATION_STATUS, status.wire))
    }

    companion object {
        val EMPTY = Tracking(Decision.None, ApplicationStatus.None)
    }
}

/** What is left of the source while its posting is still in the catalog. */
data class ListingAccess(val applicationUrl: String, val expiresAt: Instant?)

data class OpportunityRecord(
    val id: UUID,
    val source: String,
    val sourceUrl: String,
    val title: String,
    val companyName: String,
    val publishedAt: Instant,
    val tracking: Tracking,
    val createdAt: Instant,
    val updatedAt: Instant,
    /** Null once the posting expired or was removed. */
    val listing: ListingAccess?,
)

data class RecordedEvent(val event: TrackingEvent, val recordedAt: Instant)

enum class OpportunityView { Saved, Shortlisted, Applications, Dismissed }

data class OpportunityKey(val updatedAt: Instant, val id: UUID)

sealed interface ChangeResult {
    data class Stored(val record: OpportunityRecord, val created: Boolean) : ChangeResult
    /** Nothing was left to track, so the record and its history were deleted. */
    data object Removed : ChangeResult
    /** The user has no such record, or the job was never discovered for this user. */
    data object NotFound : ChangeResult
}

/** Per-user decisions and applications. Every operation is scoped to one user. */
interface OpportunityStore {
    /** Creates or changes the user's record for a posting found by this user's discovery. [change] must set a value. */
    fun track(userId: UUID, jobId: UUID, change: TrackingChange): ChangeResult
    fun change(userId: UUID, id: UUID, change: TrackingChange): ChangeResult
    /** Last changed first. */
    fun page(userId: UUID, view: OpportunityView, after: OpportunityKey?, limit: Int): List<OpportunityRecord>
    /** Newest first, or null when the user has no such record. */
    fun history(userId: UUID, id: UUID, limit: Int): List<RecordedEvent>?
}

@Serializable
data class NewOpportunity(val jobId: String, val decision: String? = null, val applicationStatus: String? = null)

@Serializable
data class OpportunityChange(val decision: String? = null, val applicationStatus: String? = null)

@Serializable
data class OpportunityPage(val items: List<OpportunityDto>, val nextCursor: String?)

@Serializable
data class OpportunityDto(
    val id: String,
    val title: String,
    val companyName: String,
    val source: SourceAttribution,
    val publishedAt: String,
    val decision: String,
    val applicationStatus: String,
    val createdAt: String,
    val updatedAt: String,
    val listing: ListingDto?,
)

@Serializable
data class ListingDto(val applicationUrl: String, val expiresAt: String?)

@Serializable
data class OpportunityHistory(val items: List<OpportunityEventDto>)

@Serializable
data class OpportunityEventDto(val kind: String, val value: String, val recordedAt: String)

sealed interface ChangeResponse {
    data class Stored(val opportunity: OpportunityDto, val created: Boolean) : ChangeResponse
    data object Removed : ChangeResponse
    data object NotFound : ChangeResponse
    data object Invalid : ChangeResponse
}

/** Validates untrusted input and maps records to the HTTP contract. */
class OpportunityService(private val store: OpportunityStore, private val registry: ConnectorRegistry) {

    fun track(userId: UUID, request: NewOpportunity): ChangeResponse {
        val jobId = uuid(request.jobId) ?: return ChangeResponse.Invalid
        val change = parse(request.decision, request.applicationStatus) ?: return ChangeResponse.Invalid
        // Undoing needs an existing record, which the client addresses by its own id.
        if (change.decision == Decision.None || change.status == ApplicationStatus.None) return ChangeResponse.Invalid
        return respond(store.track(userId, jobId, change))
    }

    fun change(userId: UUID, id: String, request: OpportunityChange): ChangeResponse {
        val change = parse(request.decision, request.applicationStatus) ?: return ChangeResponse.Invalid
        return respond(store.change(userId, uuid(id) ?: return ChangeResponse.NotFound, change))
    }

    fun page(userId: UUID, view: OpportunityView, cursor: String?, limit: Int): OpportunityPage {
        val rows = store.page(userId, view, cursor?.let(::decodeCursor), limit + 1)
        val items = rows.take(limit)
        val next = if (rows.size > limit) items.last().let { encodeCursor(OpportunityKey(it.updatedAt, it.id)) } else null
        return OpportunityPage(items.map(::dto), next)
    }

    fun history(userId: UUID, id: String): OpportunityHistory? {
        val events = store.history(userId, uuid(id) ?: return null, MAX_HISTORY) ?: return null
        return OpportunityHistory(events.map { OpportunityEventDto(it.event.kind, it.event.value, it.recordedAt.toString()) })
    }

    /** Null when a value is unknown or nothing would be set. */
    private fun parse(decision: String?, status: String?): TrackingChange? {
        if (decision == null && status == null) return null
        return TrackingChange(
            decision = decision?.let { Decision.fromWire(it) ?: return null },
            status = status?.let { ApplicationStatus.fromWire(it) ?: return null },
        )
    }

    private fun respond(result: ChangeResult): ChangeResponse = when (result) {
        is ChangeResult.Stored -> ChangeResponse.Stored(dto(result.record), result.created)
        ChangeResult.Removed -> ChangeResponse.Removed
        ChangeResult.NotFound -> ChangeResponse.NotFound
    }

    private fun dto(record: OpportunityRecord) = OpportunityDto(
        id = record.id.toString(),
        title = record.title,
        companyName = record.companyName,
        source = SourceAttribution(registry.displayName(record.source), record.sourceUrl),
        publishedAt = record.publishedAt.toString(),
        decision = record.tracking.decision.wire,
        applicationStatus = record.tracking.status.wire,
        createdAt = record.createdAt.toString(),
        updatedAt = record.updatedAt.toString(),
        listing = record.listing?.let { ListingDto(it.applicationUrl, it.expiresAt?.toString()) },
    )

    companion object {
        const val MAX_HISTORY = 200

        private fun uuid(value: String): UUID? = try {
            UUID.fromString(value)
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun encodeCursor(key: OpportunityKey): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString("${key.updatedAt}|${key.id}".toByteArray(Charsets.UTF_8))

        private fun decodeCursor(value: String): OpportunityKey = try {
            val parts = String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8).split('|')
            require(parts.size == 2)
            OpportunityKey(Instant.parse(parts[0]), UUID.fromString(parts[1]))
        } catch (_: IllegalArgumentException) {
            throw InvalidCursor()
        } catch (_: DateTimeParseException) {
            throw InvalidCursor()
        }
    }
}
