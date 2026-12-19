package io.github.aud_sin.presto.tv.ui

import io.github.aud_sin.presto.tv.HistoryRecord
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.ReportProblem
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryNavigationTest {
    private val records = listOf("one", "two", "three").map { HistoryRecord(File(it), null, ReportProblem.CORRUPT) }

    @Test fun deletingTheSelectionMovesToItsNeighbourOrTheEmptyAction() {
        assertEquals("three", historySelection("two", records, listOf(records.first(), records.last())))
        assertEquals("two", historySelection("three", records, records.take(2)))
        assertEquals("one", historySelection("one", records, records.take(2)))
        assertNull(historySelection("one", records, emptyList()))
    }

    @Test fun removalConfirmationsIdentifyTheActionAndDefaultToCancel() {
        for (action in HistoryRemoval.entries) assertEquals(R.string.bench_cancel_action, action.safeAction)
        assertEquals(R.string.history_clear_title, HistoryRemoval.ALL.title)
        assertTrue(HistoryRemoval.RECORD.message != HistoryRemoval.ALL.message)
    }

    @Test fun fullResultsReturnToTheRecordAndRestoreTheInvokingAction() {
        val history = HistoryNavigation()
        val focus = TvPageFocus()
        val requests = mutableListOf<String>()
        focus.register("record") { requests.add("record") }
        focus.record("record")
        var selected = historySelection("two", emptyList(), records)
        history.results()
        history.technical()
        history.back()
        assertEquals(BenchmarkPageId.DETAILS, history.page)
        history.back()
        assertEquals(BenchmarkPageId.RESULTS, history.page)
        history.back()
        assertNull(history.page)
        selected = historySelection(selected, records, records)
        assertEquals("two", selected)
        focus.register("view") { requests.add("view") }
        assertTrue(focus.restoreControl("view"))
        assertEquals(listOf("view"), requests)
    }
}
