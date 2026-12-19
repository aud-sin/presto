package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.playback.history.ReportSource
import io.github.aud_sin.presto.tv.measurement.HlsManifest
import io.github.aud_sin.presto.tv.measurement.HlsVariantDeclaration

/** Detached facts from one typed Stage 6R observation. Identity and epoch are local to its Attempt. */
internal data class EffectiveMediaMember(val video: Boolean, val epoch: Long, val rendition: Long, val origin: Int,
    val atMs: Long, val declaration: Int?, val averageBps: Long?, val peakBps: Long?, val track: String?, val language: String?,
    val detailsAtMs: Long = atMs, val previousRendition: Long? = null, val nativeVideoQuality: VideoQuality? = null,
    val videoDeclaration: VideoRangeDeclaration? = null, val consumedVideoColour: VideoColourEvidence? = null) {
    fun sameWindow(other: EffectiveMediaMember?) = other != null && video == other.video && epoch == other.epoch &&
        rendition == other.rendition && origin == other.origin && atMs == other.atMs
}

internal fun EffectiveMediaMember.observedVideoRange(): ObservedVideoRange? = selectVideoRange(
    consumedVideoColour?.let { ObservedVideoRange(classifyVideoRange(it), ReportSource.LOGICAL_MEDIA, rendition) },
    videoDeclaration?.let { ObservedVideoRange(classifyVideoRange(it), ReportSource.ORIGINAL_DECLARATION, rendition) })

/** A collapsed native variant may refer to several original rows with different Audio groups. */
internal fun EffectiveMediaMember.withVideoDeclaration(manifest: HlsManifest, variants: List<HlsVariantDeclaration>,
    audioOrdinal: Int?, atMs: Long): EffectiveMediaMember {
    val audio = manifest.audio.singleOrNull { it.ordinal == audioOrdinal }
    val matched = variants.singleOrNull() ?: audio?.let {
        val associated = manifest.variantsFor(it)
        variants.singleOrNull { row -> row in associated }
    }
    return copy(declaration = matched?.ordinal, averageBps = matched?.averageBandwidth?.value.reportBandwidth(),
        peakBps = matched?.bandwidth?.value.reportBandwidth(), detailsAtMs = atMs,
        videoDeclaration = matched?.videoRangeEvidence())
}

internal fun ULong?.reportBandwidth(): Long? = this?.takeIf { it <= Long.MAX_VALUE.toULong() }?.toLong()

private val safeName = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N} .,()'_-]{0,79}")

internal fun String?.safeTrackName(): String? = this?.takeIf(safeName::matches)

internal fun EffectiveMediaMember.trackReportLabel(): String? = listOfNotNull(track.safeTrackName(),
    declaration?.takeIf { it >= 0 }?.let { "#$it" }).joinToString(" ").ifEmpty { null }

internal data class PlaybackMediaReadout(val member: EffectiveMediaMember? = null, val bitrate: PlaybackMediaBitrateValue? = null) {
    val bitrateMbps get() = bitrate?.mbps
}

/** One receiver per existing media role. Live validity and the last qualified historical view have separate lifetimes. */
internal class PlaybackMediaDiagnostics(private val role: PlaybackLoadRole) {
    private data class Historical(val atMs: Long, val value: PlaybackMediaReadout)
    private var epoch = 0L
    val boundary get() = epoch
    private var invalidThrough = 0L
    private var sampler: PlaybackMediaBitrate? = null
    private val history = mutableListOf<Historical>()
    var current = PlaybackMediaReadout()
        private set

    fun receive(boundary: Long, member: EffectiveMediaMember?): Pair<EffectiveMediaMember, EffectiveMediaMember>? {
        if (boundary < epoch || boundary <= invalidThrough) return null
        val previous = current.member
        if (member != null && previous != null && member.detailsAtMs < previous.detailsAtMs) return null
        epoch = boundary
        if (previous == member) return null
        val predecessor = previous?.takeIf { member?.epoch == it.epoch } ?: history.lastOrNull()?.value?.member?.takeIf {
            member != null && member.previousRendition == it.rendition &&
                member.atMs >= it.detailsAtMs && it.epoch > invalidThrough
        }
        val changed = predecessor != null && member != null && predecessor.rendition != member.rendition
        val sameWindow = previous?.sameWindow(member) == true
        current = PlaybackMediaReadout(member, current.bitrate.takeIf { sameWindow })
        if (!sameWindow) sampler = null
        if (member != null && (!sameWindow || member.declaration != null)) history.add(Historical(member.detailsAtMs, current))
        return if (changed) checkNotNull(predecessor) to checkNotNull(member) else null
    }

    fun invalidate() {
        invalidThrough = epoch
        current = PlaybackMediaReadout()
        sampler = null
    }

    fun segment(member: EffectiveMediaMember, segment: AssociatedOrdinaryMediaSegment,
        transfer: PlaybackTransferObservation, receivedAtMs: Long) {
        if (!member.sameWindow(current.member) || member.epoch <= invalidThrough || receivedAtMs < member.atMs) return
        val window = sampler ?: PlaybackMediaBitrate(segment.scope, role).also {
            it.effectiveRendition(member.rendition, member.atMs)
            sampler = it
        }
        window.complete(segment.scope, null, transfer, segment)
        val value = window.value()
        if (value != current.bitrate) {
            current = current.copy(bitrate = value)
            val historicalMember = history.lastOrNull()?.value?.member?.takeIf {
                it.sameWindow(current.member) && current.member?.declaration == null
            } ?: current.member
            history.add(Historical(receivedAtMs, current.copy(member = historicalMember)))
        }
    }

    fun lastAt(cutOffMs: Long): PlaybackMediaReadout = history.lastOrNull { it.atMs <= cutOffMs }?.value ?: PlaybackMediaReadout()

    fun retire() {
        invalidate()
        history.clear()
    }
}
