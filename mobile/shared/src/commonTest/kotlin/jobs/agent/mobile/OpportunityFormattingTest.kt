package jobs.agent.mobile

import io.ktor.http.HttpStatusCode
import kotlin.test.*

class OpportunityFormattingTest {
    @Test
    fun historyNamesEachChangeAndItsDate() {
        fun line(kind: String, value: String) = historyLine(OpportunityEvent(kind, value, "2026-12-23T14:06:31.123456Z"))
        assertEquals("2026-12-23 14:06 UTC · Saved", line("decision", "saved"))
        assertEquals("2026-12-23 14:06 UTC · Decision undone", line("decision", "none"))
        assertEquals("2026-12-23 14:06 UTC · Application: Interview", line("application_status", "interview"))
        assertEquals("2026-12-23 14:06 UTC · Application status undone", line("application_status", "none"))
        assertEquals("2026-12-23 14:06 UTC · Application: ghosted", line("application_status", "ghosted"), "Unknown values stay visible")
    }

    @Test
    fun everyWireValueHasALabel() {
        assertEquals(listOf("No decision", "Saved", "Shortlisted", "Dismissed"), Decision.entries.map { decisionLabel(it.wire) })
        assertEquals(listOf("Not applied", "Applied", "Interview", "Offer", "Rejected", "Withdrawn"),
            ApplicationStatus.entries.map { applicationStatusLabel(it.wire) })
    }

    @Test
    fun listingStateIsExplained() {
        assertEquals("This listing expired or was removed. Your record stays here.", listingLine(null))
        assertEquals("Listing is open.", listingLine(LiveListing("https://himalayas.app/x")))
        assertEquals("Listing is open until 2027-01-03 00:00 UTC.", listingLine(LiveListing("https://himalayas.app/x", "2027-01-03T00:00:00Z")))
    }

    @Test
    fun onlyLosingAnApplicationOrAClosedListingNeedsConfirmation() {
        val undoDecision = OpportunityChange(decision = "none")
        val undoStatus = OpportunityChange(applicationStatus = "none")
        assertFalse(removalNeedsConfirmation("saved", "none", listingLive = true, undoDecision), "The job can be saved again from the inbox")
        assertTrue(removalNeedsConfirmation("saved", "none", listingLive = false, undoDecision))
        assertTrue(removalNeedsConfirmation("none", "applied", listingLive = true, undoStatus))
        assertFalse(removalNeedsConfirmation("saved", "applied", listingLive = false, undoStatus), "The saved record stays")
        assertFalse(removalNeedsConfirmation("saved", "applied", listingLive = false, undoDecision))
        assertFalse(removalNeedsConfirmation("dismissed", "none", listingLive = false, OpportunityChange(decision = "saved")))
        assertTrue("cannot be added again" in removalWarning(listingLive = false))
        assertFalse("cannot be added again" in removalWarning(listingLive = true))
    }

    @Test
    fun changeFailuresSayWhatToDo() {
        assertEquals("This record no longer exists. Tap Refresh.", changeFailureMessage(AccountRequestFailed(HttpStatusCode.NotFound), recorded = true))
        assertEquals("This listing is no longer available, so it cannot be recorded. Tap Refresh.",
            changeFailureMessage(AccountRequestFailed(HttpStatusCode.NotFound), recorded = false))
        assertEquals("Could not save this change. Try again.",
            changeFailureMessage(AccountRequestFailed(HttpStatusCode.InternalServerError), recorded = true))
        assertEquals("No answer from the server. Check the connection and try again.",
            changeFailureMessage(kotlinx.io.IOException("disconnected"), recorded = false))
    }
}
