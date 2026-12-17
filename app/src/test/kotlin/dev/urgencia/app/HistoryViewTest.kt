package dev.urgencia.app

import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** How the history of a run is written and how a prefix of it is cut (E3). */
class HistoryViewTest {
    private fun row(receipt: Long, at: String) = StoredEvent(
        receipt, "EV-$receipt", true, "PAC-1", EventKind.ARRIVAL, Instant.parse(at), null, null, Outcome.ACCEPTED, null,
        "EV-$receipt", receipt, "none", "waiting_triage", null,
    )

    @Test
    fun instantsAreWrittenInSantiagoTimeWithTheOffsetOfTheirDate() {
        assertEquals("2026-12-16T10:00:00-03:00", HistoryView.wire(Instant.parse("2026-12-16T13:00:00Z")))
        assertEquals("2026-07-01T08:00:00-04:00", HistoryView.wire(Instant.parse("2026-07-01T12:00:00Z")))
        assertEquals("2026-12-16T10:00:00.5-03:00", HistoryView.wire(Instant.parse("2026-12-16T13:00:00.5Z")))
    }

    @Test
    fun anOffsetWithSecondsFallsBackToUtc() {
        assertEquals("1800-01-01T00:00:00Z", HistoryView.wire(Instant.parse("1800-01-01T00:00:00Z")))
    }

    @Test
    fun theCutEndsAtTheFirstEventDatedAfterTheCutoffAndIncludesTheCutoffItself() {
        val events = listOf(
            row(1, "2026-12-16T14:00:00Z"),
            row(2, "2026-12-16T15:00:00Z"),
            row(3, "2026-12-16T15:00:01Z"),
            row(4, "2026-12-16T14:30:00Z"),
        )

        val cut = HistoryView.cut(events, Instant.parse("2026-12-16T15:00:00Z"))

        assertEquals(listOf(1L, 2L), cut.map { it.receipt })
        assertEquals(emptyList<StoredEvent>(), HistoryView.cut(events, Instant.parse("2026-12-16T13:59:59Z")))
        assertEquals(4, HistoryView.cut(events, Instant.parse("2026-12-17T00:00:00Z")).size)
    }

    @Test
    fun theDocumentCarriesTheRunItsRevisionAndBothClocks() {
        val state = RunState("run-1", 3, Instant.parse("2026-12-16T13:00:00Z"), Instant.parse("2026-12-17T12:00:00.250Z"), 3, 1)

        val document = HistoryView.document(state, listOf(row(1, "2026-12-16T13:00:00Z")))

        assertEquals("run-1", document["runId"])
        assertEquals(3, document["revision"])
        assertEquals("2026-12-17T12:00:00.250Z", document["serverTime"])
        assertEquals("2026-12-16T10:00:00-03:00", document["simulatedAt"])
        assertEquals(1, (document["transitions"] as List<*>).size)
        assertEquals(emptyList<Any>(), document["items"])
    }
}
