package io.github.aud_sin.presto.tv.playback.history

import io.github.aud_sin.presto.tv.ReportProblem
import io.github.aud_sin.presto.tv.playback.MediaTrackComposition
import org.json.JSONObject
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaybackReportStoreTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun committedRecordsArePrivateIndependentIdempotentAndSortedByTerminalTime() {
        val root = files.newFolder()
        val store = PlaybackReportStore(root)
        val late = reportFixture(UUID(0, 2), 20)
        val equal = reportFixture(UUID(0, 1), 20)
        val unknown = reportFixture(time = null)
        assertEquals(PlaybackReportSave.SAVED, store.prepare(unknown).save())
        assertEquals(PlaybackReportSave.SAVED, store.prepare(late).save())
        assertEquals(PlaybackReportSave.SAVED, store.prepare(equal).save())
        assertEquals(PlaybackReportSave.ALREADY_SAVED, store.prepare(late).save())
        assertEquals(PlaybackReportSave.FAILED, store.prepare(reportFixture(late.id, 30)).save())
        assertEquals(listOf(equal.id, late.id, unknown.id),
            PlaybackReportStore(root).history().map { it.report?.id })
        assertEquals(3, root.resolve("playback-reports").listFiles()?.size)
        val other = listOf("benchmark-reports", "artwork", "geoip").map { root.resolve(it).apply { writeText("independent") } }
        assertTrue(store.clear())
        assertTrue(store.history().isEmpty())
        assertTrue(other.all { it.readText() == "independent" })
    }

    @Test fun reopensLegacyVideoAndCombinedBodyReportsInTheSameStore() {
        val root = files.newFolder()
        val fixture = reportFixture()
        val bitrate = ReportFact(ReportState.EXACT, ReportValue.Decimal(2_000_000.0), ReportSource.LOGICAL_MEDIA, 1)
        val legacy = PlaybackReport.receive(fixture.id, fixture.content, 10, fixture.outcome,
            mapOf(ReportField.VIDEO_BITRATE_BPS to bitrate), null, emptyList(), emptyList())
        val mixed = PlaybackReport.receive(UUID.randomUUID(), fixture.content, 20, fixture.outcome,
            mapOf(ReportField.VIDEO_AUDIO_BITRATE_BPS to bitrate), null, emptyList(), emptyList(),
            setOf(MediaTrackComposition.VIDEO_AUDIO, MediaTrackComposition.VIDEO_AUDIO_TEXT))
        val legacyJson = JSONObject(PlaybackReportJson.encode(legacy))
        assertEquals(1, legacyJson.getInt("schema"))
        assertFalse(legacyJson.has("video_bitrate_tracks"))
        assertFalse(legacyJson.getJSONObject("facts").has("VIDEO_AUDIO_BITRATE_BPS"))
        val store = PlaybackReportStore(root)
        assertEquals(PlaybackReportSave.SAVED, store.prepare(legacy).save())
        assertEquals(PlaybackReportSave.SAVED, store.prepare(mixed).save())
        val (newRecord, oldRecord) = PlaybackReportStore(root).history().map { checkNotNull(it.report) }
        assertEquals(ReportField.VIDEO_BITRATE_BPS, oldRecord.videoBitrateField)
        assertEquals(bitrate, oldRecord.facts.getValue(oldRecord.videoBitrateField))
        assertTrue(oldRecord.videoBitrateTracks.isEmpty())
        assertEquals(ReportField.VIDEO_AUDIO_BITRATE_BPS, newRecord.videoBitrateField)
        assertEquals(bitrate, newRecord.facts.getValue(newRecord.videoBitrateField))
        assertEquals(ReportFact.Unknown, newRecord.facts.getValue(ReportField.VIDEO_BITRATE_BPS))
        assertEquals(mixed.videoBitrateTracks, newRecord.videoBitrateTracks)
    }

    @Test fun failedAtomicCommitLeavesNoRecordAndRetryRetainsOutcomeAndTerminalTime() {
        var fail = true
        val root = files.newFolder()
        val store = PlaybackReportStore(root)
        val report = reportFixture(outcome = PlaybackReportOutcome.INTERRUPTED)
        val submission = store.prepare(report) {
            if (fail) throw IOException("Injected atomic commit failure.")
        }
        assertEquals(PlaybackReportSave.FAILED, submission.save())
        assertEquals(emptyList<String>(), root.resolve("playback-reports").list()?.toList())
        assertTrue(store.history().isEmpty())
        assertEquals(PlaybackReportOutcome.INTERRUPTED, report.outcome)
        fail = false
        assertEquals(PlaybackReportSave.SAVED, submission.save())
        assertEquals(report.id, PlaybackReportStore(root).readCommitted("${report.id}.json")?.id)
        assertEquals(report.outcome, store.history().single().report?.outcome)
        assertEquals(report.terminalUtcMs, store.history().single().report?.terminalUtcMs)
    }

    @Test fun invalidRecordKindsAreIsolatedAndDeletableWithoutOverwriting() {
        val root = files.newFolder()
        val unreadable = reportFixture()
        val unreadableName = "${unreadable.id}.json"
        val store = PlaybackReportStore(root, readText = {
            if (it.fileName.toString() == unreadableName) throw IOException("Injected read failure.")
            Files.readAllBytes(it).decodeToString()
        })
        val valid = reportFixture()
        assertEquals(PlaybackReportSave.SAVED, store.prepare(valid).save())
        assertEquals(PlaybackReportSave.SAVED, store.prepare(unreadable).save())
        val directory = root.resolve("playback-reports")
        directory.resolve("unknown.json").writeText("""{"schema":3}""")
        directory.resolve("invalid.json").writeText("""{"schema":1""")
        directory.resolve(".report-orphan.new").writeText(PlaybackReportJson.encode(reportFixture()))
        val records = store.history().associateBy { it.id }
        assertEquals(4, records.size)
        assertEquals(ReportProblem.UNREADABLE, records.getValue(unreadableName).problem)
        assertEquals(ReportProblem.UNSUPPORTED, records.getValue("unknown.json").problem)
        assertEquals(ReportProblem.CORRUPT, records.getValue("invalid.json").problem)
        assertTrue(records.values.filter { it.problem != null }.all { store.delete(it) })
        assertEquals(valid.id, store.history().single().report?.id)
        assertTrue(store.clear())
        assertFalse(directory.resolve(".report-orphan.new").exists())
    }

    @Test fun clearFencesPendingAndRetryButAllowsLaterIndependentSeals() {
        var fail = true
        val store = PlaybackReportStore(files.newFolder(), atomicMove = { from, to ->
            if (fail) throw IOException("Injected atomic commit failure.")
            Files.move(from, to, ATOMIC_MOVE)
        })
        val pending = store.prepare(reportFixture())
        val failedBeforeClear = store.prepare(reportFixture())
        assertEquals(PlaybackReportSave.FAILED, failedBeforeClear.save())
        assertTrue(store.clear())
        fail = false
        assertEquals(PlaybackReportSave.FENCED, pending.save())
        assertEquals(PlaybackReportSave.FENCED, failedBeforeClear.save())
        val later = reportFixture()
        assertEquals(PlaybackReportSave.SAVED, store.prepare(later).save())
        assertEquals(later.id, store.history().single().report?.id)
    }

    @Test fun concurrentDuplicateAndDeletionLeaveOnlyOtherSessions() {
        val root = files.newFolder()
        val report = reportFixture()
        val reachedCommit = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val gatedName = "${report.id}.json"
        val store = PlaybackReportStore(root, atomicMove = { from, to ->
            if (to.fileName.toString() == gatedName) {
                reachedCommit.countDown()
                check(proceed.await(5, SECONDS))
            }
            Files.move(from, to, ATOMIC_MOVE)
        })
        val other = reportFixture()
        assertEquals(PlaybackReportSave.SAVED, store.prepare(other).save())
        val submission = store.prepare(report)
        val workers = Executors.newFixedThreadPool(3)
        try {
            val save = workers.submit<PlaybackReportSave> { submission.save() }
            assertTrue(reachedCommit.await(5, SECONDS))
            val duplicate = workers.submit<PlaybackReportSave> { submission.save() }
            val delete = workers.submit<Boolean> { store.delete(PlaybackHistoryRecord(gatedName, report)) }
            proceed.countDown()
            assertEquals(PlaybackReportSave.SAVED, save.get(5, SECONDS))
            assertTrue(delete.get(5, SECONDS))
            assertTrue(duplicate.get(5, SECONDS) in setOf(PlaybackReportSave.ALREADY_SAVED, PlaybackReportSave.FENCED))
            assertEquals(PlaybackReportSave.FENCED, submission.save())
            assertEquals(other.id, store.history().single().report?.id)
        } finally {
            proceed.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun deletionFailureRemainsVisibleInStorage() {
        val store = PlaybackReportStore(files.newFolder(), deleteFile = { throw IOException("Injected delete failure.") })
        val pending = store.prepare(reportFixture())
        assertEquals(PlaybackReportSave.SAVED, pending.save())
        val record = store.history().single()
        assertFalse(store.delete(record))
        assertFalse(store.clear())
        assertEquals(record.id, store.history().single().id)
        assertEquals(PlaybackReportSave.FENCED, pending.save())
    }
}
