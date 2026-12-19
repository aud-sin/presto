package io.github.aud_sin.presto.tv.playback

import java.util.Locale

/** Identity within an independently associated playlist timeline. No request URI is needed for sampling. */
internal data class LogicalMediaSegment(val timeline: Long, val sequence: Long, val discontinuity: Long)

/**
 * Facts from a qualified actual Load-to-segment association. The extent is the full object or
 * full declared byte range, and the duration is the exact media duration at native microsecond precision.
 */
internal data class AssociatedOrdinaryMediaSegment(
    val scope: PlaybackEvidenceScope,
    val loadId: Long,
    val rendition: Long,
    val identity: LogicalMediaSegment,
    val extent: LongRange,
    val durationUs: Long,
    val composition: MediaTrackComposition,
)

internal enum class MediaBitrateBasis { VIDEO_SEGMENT_BODY, VIDEO_AUDIO_SEGMENT_BODY, AUDIO_SEGMENT_BODY }

internal enum class MediaTrackComposition(val role: PlaybackLoadRole, val basis: MediaBitrateBasis) {
    VIDEO(PlaybackLoadRole.VIDEO, MediaBitrateBasis.VIDEO_SEGMENT_BODY),
    VIDEO_TEXT(PlaybackLoadRole.VIDEO, MediaBitrateBasis.VIDEO_SEGMENT_BODY),
    VIDEO_AUDIO(PlaybackLoadRole.VIDEO, MediaBitrateBasis.VIDEO_AUDIO_SEGMENT_BODY),
    VIDEO_AUDIO_TEXT(PlaybackLoadRole.VIDEO, MediaBitrateBasis.VIDEO_AUDIO_SEGMENT_BODY),
    AUDIO(PlaybackLoadRole.AUDIO, MediaBitrateBasis.AUDIO_SEGMENT_BODY),
}

internal data class PlaybackMediaBitrateValue(val mbps: Double, val compositions: Set<MediaTrackComposition>) {
    val basis = compositions.first().basis

    fun format(locale: Locale): String = String.format(locale, "%.1f", mbps)
}

/**
 * SB02/SB03 receiver for the original-read subset. Its two inputs require independent association upstream.
 */
internal class PlaybackMediaBitrate(private val scope: PlaybackEvidenceScope, private val role: PlaybackLoadRole = PlaybackLoadRole.VIDEO) {
    private data class Effective(val rendition: Long?, val sinceMs: Long)
    private data class Sample(val completedAtMs: Long, val bytes: Long, val durationUs: Long,
        val composition: MediaTrackComposition)

    private var effective: Effective? = null
    private var cutOffMs: Long? = null
    private var sealed = false
    private var terminalValue: PlaybackMediaBitrateValue? = null
    private val samples = mutableMapOf<LogicalMediaSegment, Sample>()
    private val logicalLoads = mutableMapOf<Long, LogicalMediaSegment>()
    private val conflicting = mutableSetOf<LogicalMediaSegment>()

    fun effectiveRendition(rendition: Long?, atMs: Long) {
        val current = effective
        if (sealed || atMs < 0 || afterCutOff(atMs) ||
            current != null && (atMs < current.sinceMs || current.rendition == rendition)) return
        val confirmed = rendition.takeUnless { atMs == current?.sinceMs }
        effective = Effective(confirmed, atMs)
        samples.clear()
        logicalLoads.clear()
        conflicting.clear()
    }

    fun complete(evidence: PlaybackEvidenceSnapshot, segment: AssociatedOrdinaryMediaSegment) {
        val transfer = evidence.transfers.filter { it.loadId == segment.loadId }.singleOrNull() ?: return
        complete(evidence.scope, evidence.cutOffMs, transfer, segment)
    }

    fun complete(source: PlaybackEvidenceScope, sourceCutOffMs: Long?, transfer: PlaybackTransferObservation,
        segment: AssociatedOrdinaryMediaSegment) {
        val current = effective ?: return
        if (sealed || segment.scope != scope || source != scope || transfer.loadId != segment.loadId ||
            segment.rendition != current.rendition || segment.composition.role != role || segment.durationUs <= 0 ||
            segment.extent.isEmpty() || segment.extent.first < 0 ||
            segment.extent.last == Long.MAX_VALUE || segment.identity in conflicting
        ) return
        val completedAtMs = transfer.completedAtMs ?: return
        val bytes = segment.extent.last - segment.extent.first + 1
        if (transfer.role != role || transfer.outcome != PlaybackLoadPhase.COMPLETED ||
            transfer.exchangeId == null || transfer.completeRange != segment.extent ||
            transfer.effectiveRange != segment.extent || transfer.effectiveBytes != bytes ||
            completedAtMs <= current.sinceMs || afterCutOff(completedAtMs) ||
            sourceCutOffMs?.let { completedAtMs > it } == true
        ) return
        val earlierMatch = logicalLoads.putIfAbsent(segment.loadId, segment.identity)
        if (earlierMatch != null && earlierMatch != segment.identity) {
            samples.remove(earlierMatch)
            samples.remove(segment.identity)
            conflicting.add(earlierMatch)
            conflicting.add(segment.identity)
            return
        }
        val previous = samples[segment.identity]
        when {
            previous == null -> samples[segment.identity] = Sample(completedAtMs, bytes, segment.durationUs, segment.composition)
            previous.bytes != bytes || previous.durationUs != segment.durationUs ||
                previous.composition != segment.composition -> {
                samples.remove(segment.identity)
                conflicting.add(segment.identity)
            }
            completedAtMs < previous.completedAtMs -> samples[segment.identity] = previous.copy(completedAtMs = completedAtMs)
        }
    }

    fun cutOff(atMs: Long) {
        if (sealed || cutOffMs != null) return
        cutOffMs = atMs
        samples.values.removeAll { it.completedAtMs > atMs }
    }

    fun seal() {
        if (sealed) return
        terminalValue = value()
        sealed = true
        samples.clear()
        logicalLoads.clear()
        conflicting.clear()
    }

    fun value(): PlaybackMediaBitrateValue? {
        if (sealed) return terminalValue
        if (samples.size < SAMPLE_COUNT) return null
        val ordered = samples.values.sortedByDescending { it.completedAtMs }
        if (ordered[SAMPLE_COUNT - 1].completedAtMs == ordered.getOrNull(SAMPLE_COUNT)?.completedAtMs) return null
        val latest = ordered.take(SAMPLE_COUNT)
        // Use the completion-ordered window after the latest change of measurement basis.
        val basis = latest.first().composition.basis
        if (latest.any { it.composition.basis != basis }) return null
        val bits = 8.0 * latest.sumOf { it.bytes.toDouble() }
        // Bits per microsecond are decimal megabits per second.
        return PlaybackMediaBitrateValue(bits / latest.sumOf { it.durationUs.toDouble() },
            latest.map { it.composition }.toSet())
    }

    private fun afterCutOff(atMs: Long): Boolean = cutOffMs?.let { atMs > it } == true

    private companion object {
        const val SAMPLE_COUNT = 3
    }
}
