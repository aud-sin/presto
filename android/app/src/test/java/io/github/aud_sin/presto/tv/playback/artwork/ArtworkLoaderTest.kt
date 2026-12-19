package io.github.aud_sin.presto.tv.playback.artwork

import io.github.aud_sin.presto.tv.measurement.ArtworkMetadata
import io.github.aud_sin.presto.tv.measurement.ArtworkRepresentation
import io.github.aud_sin.presto.tv.measurement.ArtworkSource
import java.io.IOException
import java.time.Instant
import java.util.concurrent.Executor
import kotlin.random.Random
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Headers.Companion.headersOf
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkLoaderTest {
    private val primary = candidate("preview.initial")
    private val secondary = candidate("preview.other")
    private val hero = primary.request(ArtworkRepresentation.HERO, 960)

    @Test fun consumerWithdrawalKeepsSharedWorkAndClearsOnlyItsOwnImage() {
        val workers = ControlledWorkers()
        var calls = 0
        val loader = ArtworkLoader(workers, { 0L }) { _, control ->
            assertFalse(control.requested)
            calls++
            ArtworkResponse("decoded", 100, null)
        }
        val admission = loader.open()
        val first = requireNotNull(admission.demand(hero, ArtworkPriority.BACKGROUND))
        val other = requireNotNull(admission.demand(hero, ArtworkPriority.VISIBLE))
        first.close()
        assertEquals(1, loader.cessation().workers)
        assertEquals(1, loader.cessation().demandCount)
        assertEquals(0, loader.cessation().cancellationRequested)
        workers.step()
        assertEquals(1, calls)
        assertSame(ArtworkResult.Withdrawn, first.result.value)
        assertEquals(ArtworkResult.Ready("decoded"), other.result.value)
        other.close()
        assertSame(ArtworkResult.Withdrawn, other.result.value)
        assertEquals(0, loader.cessation().reusableBytes)
    }

    @Test fun actualWorkerExitIsRequiredAndObsoleteSuccessCannotReachTheNextAdmission() {
        val workers = ControlledWorkers()
        val discarded = mutableListOf<String>()
        lateinit var loader: ArtworkLoader<String>
        lateinit var admission: ArtworkLoader<String>.Admission
        lateinit var next: ArtworkLoader<String>.Lease
        var cancelled = false
        var calls = 0
        loader = ArtworkLoader(workers, { 0L }, discarded::add) { request, control ->
            assertEquals(hero, request)
            calls++
            if (calls == 1) {
                control.attach { cancelled = true }
                admission.close()
                assertTrue(cancelled)
                val stopping = loader.cessation()
                assertTrue(stopping.admissionClosed)
                assertEquals(0, stopping.demandCount)
                assertEquals(1, stopping.cancellationRequested)
                assertFalse(stopping.workStopped)
                assertFalse(stopping.resourcesReleased)
                assertNull(admission.demand(hero, ArtworkPriority.BACKGROUND))
                admission = loader.open()
                next = requireNotNull(admission.demand(hero, ArtworkPriority.BACKGROUND))
                assertEquals(1, admission.cessation().otherWorkers)
                assertEquals(0, admission.cessation().owned.workers)
                assertEquals(1, loader.cessation().queuedCount)
                assertSame(ArtworkResult.Pending, next.result.value)
                control.detach()
                ArtworkResponse("obsolete", 100, 1000)
            } else ArtworkResponse("current", 100, null)
        }
        admission = loader.open()
        val old = requireNotNull(admission.demand(hero, ArtworkPriority.BACKGROUND))
        workers.step()
        assertEquals(listOf("obsolete"), discarded)
        assertSame(ArtworkResult.Withdrawn, old.result.value)
        assertSame(ArtworkResult.Pending, next.result.value)
        workers.step()
        assertEquals(ArtworkResult.Ready("current"), next.result.value)
        admission.close()
        assertTrue(loader.cessation().resourcesReleased)
    }

    @Test fun scopedWithdrawalRetainsFreshCacheAndResumeOnlyReceivesNewDemand() = runBlocking {
        val workers = ControlledWorkers()
        val starts = mutableListOf<ArtworkRequest>()
        val loader = ArtworkLoader(workers, { 0L }) { request, _ ->
            starts += request
            ArtworkResponse("decoded", 1024, 10)
        }
        val admission = loader.open()
        val cached = requireNotNull(admission.demand(hero, ArtworkPriority.BACKGROUND))
        workers.step()
        val thumbnail = secondary.request(ArtworkRepresentation.THUMBNAIL, 640)
        val pending = requireNotNull(admission.demand(thumbnail, ArtworkPriority.VISIBLE))

        admission.suspendDemand()
        val stopping = admission.cessation()
        assertTrue(stopping.owned.admissionClosed)
        assertEquals(1, stopping.owned.cancellationRequested)
        assertFalse(stopping.activeResourcesReleased)
        assertSame(ArtworkResult.Withdrawn, cached.result.value)
        assertSame(ArtworkResult.Withdrawn, pending.result.value)
        assertNull(admission.demand(thumbnail, ArtworkPriority.VISIBLE))
        val retirement = async(start = CoroutineStart.UNDISPATCHED) { admission.awaitWithdrawnWorkers() }
        assertFalse(retirement.isCompleted)
        workers.step()
        retirement.await()
        assertTrue(admission.cessation().activeResourcesReleased)
        assertFalse(admission.cessation().owned.resourcesReleased)
        assertEquals(1024, admission.cessation().owned.reusableBytes)

        admission.resumeDemand()
        assertFalse(admission.cessation().owned.admissionClosed)
        assertFalse(admission.cessation().admissionRevision === stopping.admissionRevision)
        assertEquals(0, admission.cessation().owned.demandCount)
        assertEquals(ArtworkResult.Ready("decoded"), admission.demand(hero, ArtworkPriority.BACKGROUND)?.result?.value)
        assertEquals(listOf(hero), starts)
        admission.close()
        assertTrue(admission.cessation().owned.resourcesReleased)
        assertTrue(loader.cessation().resourcesReleased)
    }

    @Test fun admissionWaitsForConnectionPoolRetirementOffTheOwnerThread() = runBlocking {
        val owner = Thread.currentThread()
        var retired = false
        val loader = ArtworkLoader<String>(ControlledWorkers(), { 0L }, retireConnections = {
            assertNotSame(owner, Thread.currentThread())
            retired = true
        }) { _, _ -> error("No request is needed to retire an idle pool.") }
        val admission = loader.open(suspended = true)
        admission.awaitWithdrawnWorkers()
        assertTrue(retired)
    }

    @Test fun rapidOffOnRejectsSuccessAndFailureFromThePreviousGeneration() {
        for (successful in listOf(false, true)) {
            val workers = ControlledWorkers()
            val discarded = mutableListOf<String>()
            lateinit var admission: ArtworkLoader<String>.Admission
            lateinit var replacement: ArtworkLoader<String>.Lease
            var calls = 0
            val loader = ArtworkLoader(workers, { 0L }, discarded::add) { request, control ->
                assertEquals(hero, request)
                if (++calls == 1) {
                    val previous = admission.demandGeneration.value
                    var cancelCalled = false
                    control.attach { cancelCalled = true }
                    admission.suspendDemand()
                    assertTrue(cancelCalled)
                    val stopping = admission.cessation().owned
                    assertTrue(stopping.admissionClosed)
                    assertEquals(1, stopping.cancellationRequested)
                    assertFalse(stopping.workStopped)
                    admission.resumeDemand()
                    assertNotSame(previous, admission.demandGeneration.value)
                    assertEquals(0, admission.cessation().owned.demandCount)
                    replacement = requireNotNull(admission.demand(hero, ArtworkPriority.BACKGROUND))
                    assertSame(ArtworkResult.Pending, replacement.result.value)
                    control.detach()
                    if (successful) ArtworkResponse("obsolete", 100, 1000) else null
                } else ArtworkResponse("current", 100, null)
            }
            admission = loader.open()
            val original = requireNotNull(admission.demand(hero, ArtworkPriority.BACKGROUND))
            workers.step()
            assertEquals(if (successful) listOf("obsolete") else emptyList<String>(), discarded)
            assertSame(ArtworkResult.Withdrawn, original.result.value)
            assertSame(ArtworkResult.Pending, replacement.result.value)
            assertEquals(0, loader.cessation().reusableBytes)
            workers.step()
            assertEquals(ArtworkResult.Ready("current"), replacement.result.value)
            admission.close()
            assertTrue(loader.cessation().resourcesReleased)
        }
    }

    @Test fun pendingWorkFollowsViewportPriorityAndLastConsumerStopsAnUnneededWorker() {
        val workers = ControlledWorkers()
        val starts = mutableListOf<ArtworkRequest>()
        val loader = ArtworkLoader(workers, { 0L }) { request, _ ->
            starts += request
            ArtworkResponse("decoded", 1, null)
        }
        val admission = loader.open()
        val thumb = primary.request(ArtworkRepresentation.THUMBNAIL, 640)
        val visible = secondary.request(ArtworkRepresentation.THUMBNAIL, 640)
        val nearby = candidate("preview.next").request(ArtworkRepresentation.THUMBNAIL, 640)
        val last = requireNotNull(admission.demand(hero, ArtworkPriority.BACKGROUND))
        admission.demand(thumb, ArtworkPriority.VISIBLE)
        admission.demand(nearby, ArtworkPriority.NEARBY)
        admission.demand(visible, ArtworkPriority.VISIBLE)
        last.close()
        assertEquals(2, loader.cessation().workers)
        assertEquals(1, loader.cessation().cancellationRequested)
        assertEquals(2, loader.cessation().queuedCount)
        repeat(4) { workers.step() }
        assertEquals(listOf(thumb, visible, nearby), starts)
        assertTrue(loader.cessation().workStopped)
    }

    @Test fun decodedReuseRequiresCurrentFreshnessAndTheSameRepresentation() {
        val workers = ControlledWorkers()
        var time = 0L
        var calls = 0
        val loader = ArtworkLoader(workers, { time }) { _, _ -> ArtworkResponse(++calls, 1024, 10) }
        val admission = loader.open()
        val first = requireNotNull(admission.demand(hero, ArtworkPriority.BACKGROUND))
        workers.step()
        first.close()
        val reused = requireNotNull(admission.demand(hero, ArtworkPriority.BACKGROUND))
        assertEquals(ArtworkResult.Ready(1), reused.result.value)
        val different = requireNotNull(admission.demand(
            primary.request(ArtworkRepresentation.THUMBNAIL, 640), ArtworkPriority.VISIBLE))
        assertSame(ArtworkResult.Pending, different.result.value)
        workers.step()
        assertEquals(ArtworkResult.Ready(2), different.result.value)
        time = 10
        val expired = requireNotNull(admission.demand(hero, ArtworkPriority.BACKGROUND))
        assertSame(ArtworkResult.Pending, expired.result.value)
        assertEquals(0, loader.cessation().reusableBytes)
        workers.step()
        assertEquals(ArtworkResult.Ready(3), expired.result.value)
        admission.close()
        assertTrue(loader.cessation().resourcesReleased)
    }

    @Test fun headerPolicyHonoursAgeAndDeclinesUnqualifiedReuse() {
        val date = "Thu, 03 Dec 2026 12:00:00 GMT"
        val time = Instant.parse("2026-12-03T12:00:02Z").toEpochMilli()
        fun freshness(directive: String, vararg extra: String) =
            artworkFreshnessMs(headersOf("Date", date, "Cache-Control", directive, *extra), time, 500)
        assertEquals(7_500L, freshness("max-age=11, must-revalidate", "Age", "3"))
        assertEquals(900_000L, freshness("max-age=86400"))
        assertEquals(900_000L, freshness("max-age=86400", "Age", "3600"))
        assertEquals(599_500L, freshness("max-age=4200", "Age", "3600"))
        for (directive in listOf("max-age=20, no-store", "max-age=20, no-cache", "max-age=1", "public",
            "max-age=10, max-age=12")) assertNull(freshness(directive))
        assertNull(freshness("max-age=20", "Pragma", "no-cache"))
        assertNull(freshness("max-age=20", "Vary", "Accept"))
        assertNull(freshness("max-age=20", "Age", "-3"))
        assertNull(artworkFreshnessMs(headersOf("Cache-Control", "max-age=20"), time, 500))
    }

    @Test fun bodyLimitsApplyToAdvertisedAndStreamedBytesAndCancellation() {
        val limit = 5 * 1024 * 1024
        val active = ArtworkCancellation()
        assertEquals(3, readArtworkBody(Buffer().writeUtf8("abc"), 3, active)?.size)
        assertNull(readArtworkBody(Buffer().writeUtf8("abc"), 4, active))
        val source = Buffer().writeUtf8("abc")
        assertNull(readArtworkBody(source, limit + 1L, active))
        assertEquals(3L, source.size)
        assertThrows(IOException::class.java) {
            readArtworkBody(Buffer().write(ByteArray(limit + 1)), -1, active)
        }
        active.request()
        assertNull(readArtworkBody(source, -1, active))
        assertEquals(3L, source.size)
    }

    @Test fun backgroundIdentitySurvivesSuspensionAndHasOneDistinctFallback() {
        val sameImage = ArtworkCandidate(ArtworkIdentity("programme", "duplicate.preview"), primary.reference)
        val options = listOf(primary, sameImage, secondary)
        val visited = mutableSetOf<ArtworkCandidate>()
        for (seed in 1..30) {
            val visit = VisitBackground.choose(options, Random(seed))
            val selected = requireNotNull(visit.current)
            visited += selected
            assertSame(visit, visit.failed(selected, emptyList()))
            val alternative = visit.failed(selected, options)
            val fallback = requireNotNull(alternative.current)
            assertFalse(fallback.reference == selected.reference)
            assertSame(alternative, alternative.failed(selected, options))
            assertNull(alternative.failed(fallback, options).current)
        }
        assertEquals(options.toSet(), visited)
        assertEquals(secondary, VisitBackground.choose(listOf(secondary), Random(1)).current)
        assertNull(VisitBackground.choose(emptyList(), Random(1)).current)
        assertEquals(mapOf(4 to ArtworkPriority.VISIBLE, 5 to ArtworkPriority.VISIBLE,
            3 to ArtworkPriority.NEARBY, 6 to ArtworkPriority.NEARBY), artworkViewport(20, listOf(4, 5), 1))
        assertTrue(artworkViewport(20, emptyList(), 1).isEmpty())
    }

    private fun candidate(id: String) = ArtworkCandidate(ArtworkIdentity("programme", id),
        ArtworkMetadata.Usable.parse("https://is1-ssl.mzstatic.com/image/thumb/${id.replace('.', '-')}/{w}x{h}.{f}",
            ArtworkSource.SHELF_BACKGROUND) as ArtworkMetadata.Usable)

    private class ControlledWorkers : Executor {
        private val queue = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { queue.addLast(command) }
        fun step() { queue.removeFirst().run() }
    }
}
