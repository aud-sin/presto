package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.cdn.CdnProvider
import io.github.aud_sin.presto.tv.cdn.EvidenceConfidence
import io.github.aud_sin.presto.tv.cdn.MappedPop
import io.github.aud_sin.presto.tv.geoip.GeoIpEstimate
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.family
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange
import java.util.Locale

internal data class PlaybackTimelineValues(
    val durationMs: Long?,
    val playedMs: Long?,
    val markerMs: Long?,
    val bufferedThroughMs: Long?,
) {
    fun elapsed() = markerMs.timeLabel(durationMs)
    fun remaining(): String {
        val remaining = if (durationMs != null && markerMs != null) durationMs - markerMs else null
        return (if (remaining != null && remaining >= 1_000) "−" else "") + remaining.timeLabel(durationMs)
    }
}

internal fun PlaybackState.timelineValues(): PlaybackTimelineValues {
    val duration = engine.durationMs?.takeIf { engine.media != null && it > 0 }
        ?: return PlaybackTimelineValues(null, null, null, null)
    val position = engine.positionMs?.coerceIn(0, duration)
    val played = previewOriginMs?.coerceIn(0, duration) ?: position
    val buffer = engine.bufferedPositionMs?.takeIf {
        previewPositionMs == null && position != null && it >= position
    }?.coerceAtMost(duration)
    return PlaybackTimelineValues(duration, played, previewPositionMs?.coerceIn(0, duration) ?: position, buffer)
}

private fun Long?.timeLabel(durationMs: Long?): String {
    if (durationMs == null || this == null) return "--:--"
    val seconds = this / 1_000
    return if (durationMs >= 3_600_000) String.format(Locale.UK, "%02d:%02d:%02d", seconds / 3_600, seconds / 60 % 60, seconds % 60)
    else String.format(Locale.UK, "%02d:%02d", seconds / 60, seconds % 60)
}

internal data class PlaybackTimeLayout(val groupLeft: Int, val showRemaining: Boolean)

internal fun playbackTimeLayout(width: Int, playhead: Float?, elapsed: Int, left: Int, right: Int,
    remaining: Int, gap: Int): PlaybackTimeLayout {
    val groupWidth = left + elapsed + right
    val wanted = playhead?.let { (it - left - elapsed / 2f).toInt() } ?: 0
    val start = wanted.coerceIn(0, (width - groupWidth).coerceAtLeast(0))
    return PlaybackTimeLayout(start, width - remaining - start - groupWidth >= gap)
}

internal val PlaybackState.bufferedDurationMs get() =
    engine.totalBufferedDurationMs?.takeIf { engine.media != null && it >= 0 }

internal data class PlaybackBufferSample(val positionRevision: Long, val milliseconds: Long?) {
    fun current(state: PlaybackState): Long? =
        milliseconds.takeIf { positionRevision == state.positionRevision && state.bufferedDurationMs != null }
}

internal data class PlaybackNetworkReadout(
    val dns: PlaybackDeliveryDns?,
    val provider: CdnProvider?,
    val family: Int,
    val peer: String?,
    val native: MappedPop? = null,
    private val observation: PlaybackCdnObservation? = null,
    private val estimate: GeoIpEstimate? = null,
) {
    val validityChanges get() = observation?.validityChanges

    fun location() = PlaybackCdnLocation(native,
        estimate?.takeIf { observation?.estimate() == it }?.geography)
}

internal fun PlaybackDelivery.networkReadout(observation: PlaybackCdnObservation? = null): PlaybackNetworkReadout {
    val provider = attribution.provider.takeIf {
        attribution.confidence in setOf(EvidenceConfidence.LOW, EvidenceConfidence.MEDIUM, EvidenceConfidence.HIGH)
    }
    return PlaybackNetworkReadout(dns, provider, peer.family, peer.hostAddress, nativePop?.geography,
        observation, observation?.estimate())
}

internal fun RendererInput.resolutionClass(): String? = videoQuality()?.resolutionClass

internal fun RendererInput.videoCodec(): String? = when (mimeType) {
    "video/avc" -> "AVC"
    "video/hevc" -> "HEVC"
    "video/av01" -> "AV1"
    "video/x-vnd.on2.vp9" -> "VP9"
    "video/dolby-vision" -> "Dolby Vision"
    else -> null
}

/** Localise the canonical video label in a field or a stored quality transition endpoint. */
internal fun String.localisedVideoLabel(dolbyVisionName: String): String {
    val canonical = SetupVideoRange.DOLBY_VISION.displayName
    return when {
        this == canonical -> dolbyVisionName
        endsWith(" · $canonical") -> removeSuffix(canonical) + dolbyVisionName
        else -> this
    }
}

internal fun RendererInput.audioCodec(): String? = audioCodecName(mimeType)

internal fun audioCodecName(mimeType: String?): String? = when (mimeType) {
    "audio/mp4a-latm" -> "AAC"
    "audio/ac3" -> "AC-3"
    "audio/eac3" -> "E-AC-3"
    "audio/eac3-joc" -> "E-AC-3 JOC"
    "audio/ac4" -> "AC-4"
    "audio/opus" -> "Opus"
    "audio/flac" -> "FLAC"
    "audio/mpeg" -> "MP3"
    "audio/raw" -> "PCM"
    else -> null
}

internal fun PlaybackDeliveryDns.appliesTo(configuration: DnsSelection): Boolean =
    profile == configuration.id && status == DnsStatus.RESOLVED &&
        if (configuration == CurrentNetworkDns) protocol == null
        else verifiedBinding == true && protocol != null && resolverFamily in setOf(4, 6)
