package io.github.aud_sin.presto.tv.playback.setup

import io.github.aud_sin.presto.tv.measurement.CataloguePreview
import io.github.aud_sin.presto.tv.measurement.HlsManifest
import io.github.aud_sin.presto.tv.measurement.PreviewAvailability
import io.github.aud_sin.presto.tv.measurement.PreviewMetadata
import io.github.aud_sin.presto.tv.measurement.PreviewRefreshResult
import io.github.aud_sin.presto.tv.measurement.PreviewRefreshStatus
import io.github.aud_sin.presto.tv.measurement.Programme
import io.github.aud_sin.presto.tv.measurement.ProgrammeCatalogue
import io.github.aud_sin.presto.tv.measurement.PublicRequestFailure
import io.github.aud_sin.presto.tv.measurement.appleAsset
import io.github.aud_sin.presto.tv.measurement.parseHlsManifest
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.StopKind
import okhttp3.HttpUrl
import kotlin.random.Random

/** A verified Catalogue row and the runtime Masters supplied for it by the same Discovery. */
internal class SetupPreviewCandidate private constructor(
    val metadata: PreviewMetadata,
    val masters: List<HttpUrl>,
) {
    val identity = SetupMaterialIdentity(metadata.programmeId, metadata.id)

    companion object {
        fun receive(programmeId: String, result: PreviewRefreshResult, row: CataloguePreview): SetupPreviewCandidate? {
            if (result.status != PreviewRefreshStatus.COMPLETE && result.status != PreviewRefreshStatus.PARTIAL) return null
            val metadata = row.metadata
            if (result.catalogue.programmeId != programmeId || metadata.programmeId != programmeId ||
                row.availability != PreviewAvailability.AVAILABLE
            ) return null
            val masters = result.assets[metadata.id]?.hlsMasters.orEmpty().mapNotNull(::appleAsset).distinct()
            return if (masters.isEmpty()) null else SetupPreviewCandidate(metadata, masters)
        }
    }
}

/** Selection and passive receipt for one Random operation. The caller owns any preparation I/O. */
internal class SetupRandomDraw(
    catalogue: ProgrammeCatalogue,
    excludedProgramme: String?,
    private val elapsedMs: () -> Long,
    private val source: Random,
    private val startedAt: Long = elapsedMs(),
) {
    internal class ProgrammeDraw internal constructor(val programme: Programme)
    private val programmes = catalogue.programmes.filter { catalogue.isActive(it.id) && it.id != excludedProgramme }.toMutableList()
    private var programme: ProgrammeDraw? = null
    private var preview: SetupPreviewCandidate? = null
    private var awaitingCatalogue = false
    private var programmeAttempts = 0
    private var programmePreviewAttempts = 0
    private var previewAttempts = 0
    private var previews = mutableListOf<SetupPreviewCandidate>()
    private var finished = false
    val control = ProbeControl()

    fun nextProgramme(): ProgrammeDraw? {
        if (!isCurrent() || awaitingCatalogue || preview != null ||
            (previews.isNotEmpty() && programmePreviewAttempts < 2)
        ) return null
        if (programmeAttempts == 3 || previewAttempts == 6 || programmes.isEmpty()) {
            finish()
            return null
        }
        previews.clear()
        programmePreviewAttempts = 0
        programmeAttempts++
        awaitingCatalogue = true
        return ProgrammeDraw(programmes.removeAt(source.nextInt(programmes.size))).also { programme = it }
    }

    fun receiveCatalogue(draw: ProgrammeDraw, result: PreviewRefreshResult): Boolean {
        if (!isCurrent() || programme !== draw || !awaitingCatalogue || result.catalogue.programmeId != draw.programme.id) {
            return false
        }
        awaitingCatalogue = false
        when (result.status) {
            PreviewRefreshStatus.COMPLETE -> {
                val candidates = result.catalogue.previews.mapNotNull { row ->
                    SetupPreviewCandidate.receive(draw.programme.id, result, row)
                }
                if (candidates.distinctBy { it.metadata.id }.size != candidates.size) {
                    cancel()
                    return false
                }
                previews = candidates.toMutableList()
            }
            PreviewRefreshStatus.PARTIAL -> Unit
            PreviewRefreshStatus.FAILED -> if (result.requestFailure != PublicRequestFailure.CANDIDATE) {
                cancel()
                return false
            }
            else -> {
                cancel()
                return false
            }
        }
        return true
    }

    fun nextPreview(): SetupPreviewCandidate? {
        if (!isCurrent() || preview != null || programmePreviewAttempts == 2 || previewAttempts == 6 || previews.isEmpty()) {
            return null
        }
        programmePreviewAttempts++
        previewAttempts++
        return previews.removeAt(source.nextInt(previews.size)).also { preview = it }
    }

    /** Receives the direct response to the selected master's request within this operation. */
    fun receiveMaster(draw: SetupPreviewCandidate, master: HttpUrl, text: String, effectiveUri: HttpUrl): HlsManifest? {
        if (!isCurrent() || preview !== draw || master !in draw.masters || master != effectiveUri) return null
        val manifest = parseHlsManifest(text, effectiveUri)
        return manifest.takeIf { isCurrent() && preview === draw }
    }

    fun owns(candidate: SetupPreviewCandidate): Boolean = preview === candidate

    fun discardPreview(draw: SetupPreviewCandidate) {
        if (preview !== draw) return
        preview = null
        if (programmePreviewAttempts == 2) previews.clear()
    }

    fun cancel() = stop("The Setup material operation was cancelled.", StopKind.CANCELLED)

    fun expire() = stop("The Setup material operation expired.", StopKind.DEADLINE)

    fun invalidatePreparation() {
        // Catalogue receipt follows its own Discovery policy. The outstanding preparation is context-bound.
        if (preview != null) cancel()
    }

    fun remainingMs(): Long {
        if (finished || control.stopped != null) return 0
        return remainingMs(startedAt, elapsedMs()).also { if (it == 0L) expire() }
    }

    private fun isCurrent() = remainingMs() > 0

    private fun stop(reason: String, kind: StopKind) {
        finish()
        control.stop(reason, kind)
    }

    fun finish() {
        finished = true
        programme = null
        preview = null
        previews.clear()
        programmes.clear()
    }

    companion object {
        fun remainingMs(startedAt: Long, now: Long): Long {
            val elapsed = now - startedAt
            return if (elapsed in 0 until 30_000L) 30_000L - elapsed else 0
        }
    }
}
