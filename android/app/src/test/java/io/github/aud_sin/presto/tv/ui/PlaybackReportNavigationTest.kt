package io.github.aud_sin.presto.tv.ui

import io.github.aud_sin.presto.tv.ReportProblem
import io.github.aud_sin.presto.tv.playback.history.PlaybackHistoryRecord
import io.github.aud_sin.presto.tv.playback.history.PlaybackReport
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportJson
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportOutcome
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportSave
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportStore
import io.github.aud_sin.presto.tv.playback.history.reportFixture
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaybackReportNavigationTest {
    @get:Rule val storage = TemporaryFolder()

    @Test fun opensTheCommittedIdentityAndReturnsToItsHistoryAction() = runBlocking {
        val store = PlaybackReportStore(storage.root)
        val source = reportFixture()
        val other = reportFixture(outcome = PlaybackReportOutcome.FAILED)
        val id = store.commit(source)
        store.commit(other)
        val history = HistoryBrowsing().apply { select(HistoryCategory.PLAYBACK); playback.selectedId = id }
        val list = history.playback.list
        val navigation = PlaybackReportNavigation(store)
        navigation.resume()

        assertEquals(PlaybackReportOpen.OPENED, navigation.open(id))
        val opened = checkNotNull(navigation.visibleReport)
        assertEquals(id, navigation.recordId)
        assertEquals(source.id, opened.id)
        assertEquals(source.content, opened.content)
        assertEquals(source.outcome, opened.outcome)
        assertEquals(source.terminalUtcMs, opened.terminalUtcMs)
        assertEquals(source.facts, opened.facts)
        assertEquals(source.network, opened.network)
        assertEquals(source.events, opened.events)
        assertEquals(PlaybackReportOpen.CANCELLED, navigation.open("${other.id}.json"))

        navigation.leave()
        navigation.leave()
        assertNull(navigation.visibleReport)
        assertNull(navigation.recordId)
        assertEquals(id to PlaybackHistoryAction.VIEW_REPORT, playbackReportReturnTarget(navigation.takeReturnToSource()!!, store.history()))
        assertNull(navigation.takeReturnToSource())
        assertEquals(HistoryCategory.PLAYBACK, history.category)
        assertEquals(id, history.playback.selectedId)
        assertSame(list, history.playback.list)
        assertEquals(2, store.history().size)
    }

    @Test fun missingInvalidAndUnreadableRecordsCannotOpenASubstitute() = runBlocking {
        val unreadable = "${UUID.randomUUID()}.json"
        val store = PlaybackReportStore(storage.root, readText = { file ->
            if (file.fileName.toString() == unreadable) throw IOException("Unreadable fixture.")
            Files.readAllBytes(file).decodeToString(throwOnInvalidSequence = true)
        })
        val report = reportFixture()
        val good = store.commit(report)
        val bytes = PlaybackReportJson.encode(report)
        val missing = "${UUID.randomUUID()}.json"
        val mismatched = "${UUID.randomUUID()}.json"
        val damaged = "${UUID.randomUUID()}.json"
        val unsupported = "${UUID.randomUUID()}.json"
        storedFile(mismatched).writeText(bytes)
        storedFile(damaged).writeText("{invalid")
        storedFile(unsupported).writeText(bytes.replace("\"schema\":1", "\"schema\":3"))
        storedFile(unreadable).writeText(bytes)
        val navigation = PlaybackReportNavigation(store)
        navigation.resume()

        for (id in listOf(missing, mismatched, damaged, unsupported, unreadable, "../$good", good.uppercase())) {
            assertEquals(id, PlaybackReportOpen.UNAVAILABLE, navigation.open(id))
            assertNull(navigation.visibleReport)
        }
        assertEquals(PlaybackReportOpen.CANCELLED, navigation.open(good) { false })
        assertEquals(5, store.history().size)
        val invalid = store.history().single { it.id == unsupported }
        assertEquals(ReportProblem.UNSUPPORTED, invalid.problem)
        assertTrue(store.delete(invalid))
        assertEquals(PlaybackReportOpen.OPENED, navigation.open(good))
    }

    @Test fun deletionOnlyInvalidatesTheAffectedReportAndRetiresItsReference() = runBlocking {
        val store = PlaybackReportStore(storage.root)
        val source = store.commit(reportFixture())
        val other = store.commit(reportFixture())
        val fallback = store.commit(reportFixture())
        val navigation = PlaybackReportNavigation(store)
        navigation.resume()
        assertEquals(PlaybackReportOpen.OPENED, navigation.open(source))
        val opened = navigation.visibleReport

        assertTrue(store.delete(store.history().single { it.id == other }))
        navigation.retireRemovedRecord()
        assertSame(opened, navigation.visibleReport)
        assertNull(navigation.returnToSource)

        assertTrue(store.delete(store.history().single { it.id == source }))
        assertNull(navigation.visibleReport)
        navigation.retireRemovedRecord()
        assertNull(navigation.recordId)
        assertEquals(fallback to fallback, playbackReportReturnTarget(navigation.takeReturnToSource()!!, store.history()))
        assertEquals(PlaybackReportOpen.UNAVAILABLE, navigation.open(source))
    }

    @Test fun partialClearRetainsSurvivingRecordAndFullClearReturnsToTheCategory() = runBlocking {
        val source = reportFixture()
        val id = "${source.id}.json"
        var canRemove = false
        val store = PlaybackReportStore(storage.root, deleteFile = { path ->
            if (!canRemove && path.fileName.toString() == id) throw IOException("Fixture remains accessible.")
            Files.deleteIfExists(path)
        })
        store.commit(source)
        val other = store.commit(reportFixture())
        val navigation = PlaybackReportNavigation(store)
        navigation.resume()
        assertEquals(PlaybackReportOpen.OPENED, navigation.open(id))

        assertFalse(store.clear())
        assertEquals(setOf(other), store.removedRecords.value)
        navigation.retireRemovedRecord()
        assertEquals(source.id, navigation.visibleReport?.id)

        canRemove = true
        assertTrue(store.clear())
        navigation.retireRemovedRecord()
        assertNull(navigation.visibleReport)
        assertEquals(null to HistoryCategory.PLAYBACK, playbackReportReturnTarget(navigation.takeReturnToSource()!!, store.history()))
    }

    @Test fun homeRequiresAReadOfTheSurvivingRecordAndNewNavigationStartsClosed() = runBlocking {
        var reads = 0
        val store = PlaybackReportStore(storage.root, readText = {
            reads++
            Files.readAllBytes(it).decodeToString(throwOnInvalidSequence = true)
        })
        val source = store.commit(reportFixture())
        val navigation = PlaybackReportNavigation(store)
        navigation.resume()
        assertEquals(PlaybackReportOpen.OPENED, navigation.open(source))
        assertEquals(1, reads)
        navigation.pause()
        assertNull(navigation.visibleReport)
        assertEquals(source, navigation.recordId)
        navigation.resume()
        assertEquals(source, navigation.recordId)
        assertNotNull(navigation.visibleReport)
        assertEquals(2, reads)
        assertEquals(Destination.BENCHMARK, navigation.destinationForStateSave(Destination.HISTORY))

        val recreated = PlaybackReportNavigation(store)
        recreated.resume()
        assertNull(recreated.recordId)
        assertNull(recreated.returnToSource)
        assertEquals(Destination.HISTORY, recreated.destinationForStateSave(Destination.HISTORY))
        assertNotNull(store.readCommitted(source))

        navigation.pause()
        storedFile(source).writeText("{invalid")
        navigation.resume()
        assertNull(navigation.recordId)
        assertNull(navigation.visibleReport)
        assertEquals(source, navigation.takeReturnToSource())
        assertEquals(null to HistoryCategory.PLAYBACK,
            playbackReportReturnTarget(source, listOf(PlaybackHistoryRecord(source, null, ReportProblem.CORRUPT))))
    }

    @Test fun leavingDuringForegroundRevalidationDoesNotReopenTheReport() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finishRead = CountDownLatch(1)
        var revalidating = false
        val store = PlaybackReportStore(storage.root, readText = {
            if (revalidating) {
                entered.complete(Unit)
                check(finishRead.await(5, TimeUnit.SECONDS))
            }
            Files.readAllBytes(it).decodeToString(throwOnInvalidSequence = true)
        })
        val id = store.commit(reportFixture())
        val navigation = PlaybackReportNavigation(store)
        navigation.resume()
        assertEquals(PlaybackReportOpen.OPENED, navigation.open(id))
        navigation.pause()
        revalidating = true
        val resumed = launch { navigation.resume() }
        entered.await()
        try { navigation.leave() } finally { finishRead.countDown() }
        resumed.join()
        assertNull(navigation.recordId)
        assertNull(navigation.visibleReport)
        assertEquals(id, navigation.takeReturnToSource())
    }

    private fun PlaybackReportStore.commit(report: PlaybackReport): String {
        assertEquals(PlaybackReportSave.SAVED, prepare(report).save())
        return "${report.id}.json"
    }

    private fun storedFile(id: String) = File(storage.root, "playback-reports/$id")
}
