package io.github.aud_sin.presto.tv.ui

import io.github.aud_sin.presto.tv.ReportProblem
import io.github.aud_sin.presto.tv.playback.history.PlaybackHistoryRecord
import io.github.aud_sin.presto.tv.playback.history.reportFixture
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class PlaybackHistoryNavigationTest {
    @Test fun categorySelectionAndDownKeepIndependentProcessState() {
        val browse = HistoryBrowsing()
        assertEquals(HistoryCategory.BENCHMARK, browse.category)
        browse.benchmark.selectedId = "benchmark"
        browse.requestListFocus()
        assertTrue(browse.benchmark.enterList)
        assertFalse(browse.playback.enterList)
        browse.select(HistoryCategory.PLAYBACK)
        assertFalse(browse.benchmark.enterList)
        assertNull(browse.playback.selectedId)
        browse.playback.selectedId = "playback"
        browse.requestListFocus()
        assertTrue(browse.playback.enterList)
        assertEquals("benchmark", browse.benchmark.selectedId)
        assertNotSame(browse.benchmark.list, browse.playback.list)
        browse.select(HistoryCategory.BENCHMARK)
        assertEquals("playback", browse.playback.selectedId)
        assertFalse(browse.playback.enterList)
        assertNull(HistoryBrowsing().benchmark.selectedId)
    }

    @Test fun mobileRecordSelectionOpensOnlyTheRequestedDetailAndBackKeepsTheListSelection() {
        val browsing = HistoryBrowsing()
        browsing.benchmark.selectRecord("benchmark", mobile = true)
        assertEquals("benchmark", browsing.mobileDetailId)
        assertEquals("benchmark", browsing.benchmark.selectedId)
        browsing.benchmark.closeMobileDetail()
        assertNull(browsing.mobileDetailId)
        assertEquals("benchmark", browsing.benchmark.selectedId)

        browsing.select(HistoryCategory.PLAYBACK)
        browsing.playback.selectRecord("playback", mobile = true)
        assertEquals("playback", browsing.mobileDetailId)
        browsing.playback.retainMobileDetail(listOf("playback", "another"))
        assertEquals("playback", browsing.mobileDetailId)
        browsing.playback.retainMobileDetail(listOf("another"))
        assertNull(browsing.mobileDetailId)
        assertEquals("benchmark", browsing.benchmark.selectedId)
    }

    @Test fun televisionRecordSelectionStaysInTheListAndSummaryLayout() {
        val browsing = HistoryBrowsing()
        browsing.benchmark.selectRecord("first", mobile = false)
        assertEquals("first", browsing.benchmark.selectedId)
        assertNull(browsing.mobileDetailId)
        browsing.select(HistoryCategory.PLAYBACK)
        browsing.playback.selectRecord("second", mobile = false)
        assertEquals("second", browsing.playback.selectedId)
        assertNull(browsing.mobileDetailId)
    }

    @Test fun groupsByLocalTerminalDayAndSelectsValidFallbackAfterDelete() {
        val valid = PlaybackHistoryRecord("newer", reportFixture(time = Instant.parse("2026-12-12T23:30:00Z").toEpochMilli()))
        val unknown = PlaybackHistoryRecord("unknown", reportFixture(time = null))
        val damaged = PlaybackHistoryRecord("damaged", null, ReportProblem.CORRUPT)
        val rows = listOf(valid, unknown, damaged)
        val grouped = playbackHistoryGroups(rows, ZoneId.of("Asia/Shanghai"))
        assertEquals(listOf(valid), grouped[LocalDate.of(2026, 12, 13)])
        assertEquals(listOf(unknown, damaged), grouped[null])
        assertEquals("unknown", playbackHistorySelection("newer", rows, rows.drop(1)))
        assertEquals("unknown", playbackHistorySelection("damaged", rows, rows.dropLast(1)))
        assertEquals("damaged", playbackHistorySelection("damaged", rows, rows.drop(1)))
        assertNull(playbackHistorySelection("newer", rows, emptyList()))
    }
}
