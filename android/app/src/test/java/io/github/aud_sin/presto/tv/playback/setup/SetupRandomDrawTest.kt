package io.github.aud_sin.presto.tv.playback.setup

import io.github.aud_sin.presto.tv.measurement.BundledPreviewCatalogue
import io.github.aud_sin.presto.tv.measurement.CataloguePreview
import io.github.aud_sin.presto.tv.measurement.PendingPreviewCatalogueWrite
import io.github.aud_sin.presto.tv.measurement.PreviewAvailability
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueRepository
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueStorage
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueView
import io.github.aud_sin.presto.tv.measurement.PreviewMediaAssets
import io.github.aud_sin.presto.tv.measurement.PreviewMetadata
import io.github.aud_sin.presto.tv.measurement.PreviewRefreshResult
import io.github.aud_sin.presto.tv.measurement.PreviewRefreshStatus
import io.github.aud_sin.presto.tv.measurement.Programme
import io.github.aud_sin.presto.tv.measurement.ProgrammeCatalogue
import io.github.aud_sin.presto.tv.measurement.PublicPreviewDiscovery
import io.github.aud_sin.presto.tv.network.StopKind
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupRandomDrawTest {
    private val catalogue = ProgrammeCatalogue.load {
        File(checkNotNull(System.getProperty("presto.programmeCatalogue"))).readText()
    }
    private val master = "https://play-edge.itunes.apple.com/fixture/master.m3u8".toHttpUrl()
    private val declarations = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=96000,CODECS="avc1.42C01E,mp4a.40.2",RESOLUTION=640x288
        video.m3u8
    """.trimIndent()

    @Test
    fun drawsAtMostThreeProgrammesAndSixPreviewsWithoutReplacement() {
        val existing = catalogue.programmes.first().id
        val draw = SetupRandomDraw(catalogue, existing, { 0 }, Random(5))
        val programmes = mutableSetOf<String>()
        val previews = mutableSetOf<String>()
        repeat(3) {
            val programme = requireNotNull(draw.nextProgramme())
            assertTrue(catalogue.isActive(programme.programme.id))
            assertTrue(programmes.add(programme.programme.id))
            assertTrue(programme.programme.id != existing)
            assertTrue(draw.receiveCatalogue(programme, result(programme.programme, PreviewRefreshStatus.COMPLETE)))
            repeat(2) {
                val candidate = requireNotNull(draw.nextPreview())
                assertTrue(previews.add(candidate.metadata.id))
                assertNull(draw.nextProgramme())
                assertNull(draw.nextPreview())
                draw.discardPreview(candidate)
            }
            assertNull(draw.nextPreview())
        }
        assertNull(draw.nextProgramme())
        assertEquals(0L, draw.remainingMs())
    }

    @Test
    fun partialAndStaleCatalogueResultsCannotSupplyAPreviewDraw() {
        val draw = SetupRandomDraw(catalogue, null, { 0 }, Random(8))
        val first = requireNotNull(draw.nextProgramme())
        val partial = result(first.programme, PreviewRefreshStatus.PARTIAL)
        assertFalse(partial.assets.isEmpty())
        assertTrue(draw.receiveCatalogue(first, partial))
        assertNull(draw.nextPreview())
        val second = requireNotNull(draw.nextProgramme())
        assertFalse(draw.receiveCatalogue(first, result(first.programme, PreviewRefreshStatus.COMPLETE)))
        assertFalse(draw.receiveCatalogue(second, result(second.programme, PreviewRefreshStatus.FAILED)))
        assertNull(draw.nextProgramme())
    }

    @Test
    fun passiveMasterReceiptUsesTheExactAssetAndOneDeadlineForTheWholeOperation() {
        var time = 100L
        val draw = SetupRandomDraw(catalogue, null, { time }, Random(3))
        val programme = requireNotNull(draw.nextProgramme())
        time = 29_999
        assertTrue(draw.receiveCatalogue(programme, result(programme.programme, PreviewRefreshStatus.COMPLETE)))
        val preview = requireNotNull(draw.nextPreview())
        assertEquals(101L, draw.remainingMs())
        val unrelated = master.newBuilder().addPathSegment("other.m3u8").build()
        assertNull(draw.receiveMaster(preview, unrelated, declarations, unrelated))
        assertNull(draw.receiveMaster(preview, master, declarations, unrelated))
        val received = requireNotNull(draw.receiveMaster(preview, master, declarations, master))
        assertEquals(master.resolve("video.m3u8"), received.variants.single().uri.effectiveUri)
        time = 30_100
        assertNull(draw.receiveMaster(preview, master, declarations, master))
        assertEquals(StopKind.DEADLINE, draw.control.stopped?.kind)
    }

    @Test
    fun revalidationKeepsCatalogueWorkAndRejectsAnOutstandingPreparation() {
        val draw = SetupRandomDraw(catalogue, null, { 0 }, Random(12))
        val programme = requireNotNull(draw.nextProgramme())
        draw.invalidatePreparation()
        assertNull(draw.control.stopped)
        assertTrue(draw.receiveCatalogue(programme, result(programme.programme, PreviewRefreshStatus.COMPLETE)))
        val preview = requireNotNull(draw.nextPreview())
        draw.invalidatePreparation()
        assertEquals(StopKind.CANCELLED, draw.control.stopped?.kind)
        assertNull(draw.receiveMaster(preview, master, declarations, master))
    }

    @Test
    fun sharedLocalCatalogueDoesNotSupplyRuntimeAssetsOrCompleteRandomEvidence() = runBlocking {
        val bundled = BundledPreviewCatalogue.load(catalogue) {
            File(checkNotNull(System.getProperty("presto.previewCatalogue"))).readText()
        }
        val storage = object : PreviewCatalogueStorage {
            override fun read(): String? = null
            override fun stage(text: String): PendingPreviewCatalogueWrite = error("Local reception opened a write.")
        }
        val repository = PreviewCatalogueRepository(catalogue, bundled, storage,
            PublicPreviewDiscovery { _, _ -> error("Local reception opened a network request.") }, this)
        val draw = SetupRandomDraw(catalogue, null, { 0 }, Random(11))
        val programme = requireNotNull(draw.nextProgramme())
        val local = repository.local(programme.programme.id)
        assertTrue(local.selectable.isNotEmpty())
        assertTrue(local.selectable.all { it.availability == PreviewAvailability.UNCHECKED })
        assertFalse(draw.receiveCatalogue(programme, PreviewRefreshResult(PreviewRefreshStatus.FRESH_LOCAL, local)))
        assertNull(draw.nextPreview())
    }

    private fun result(programme: Programme, status: PreviewRefreshStatus): PreviewRefreshResult {
        val rows = (1..3).map { index ->
            val info = PreviewMetadata("${programme.id}.preview.$index", programme.id,
                "Fixture preview $index", null, null, null, null)
            CataloguePreview(info, PreviewAvailability.AVAILABLE)
        }
        val assets = rows.associate { it.metadata.id to PreviewMediaAssets(listOf(master)) }
        return PreviewRefreshResult(status, PreviewCatalogueView(programme.id, rows, null), assets)
    }
}
