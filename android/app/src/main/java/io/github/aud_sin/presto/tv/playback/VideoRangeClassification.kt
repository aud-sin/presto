package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.measurement.HlsVariantDeclaration
import io.github.aud_sin.presto.tv.playback.history.ReportSource
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange.*

internal enum class VideoTransfer { SDR, PQ, HLG }

internal data class VideoColourEvidence(
    val mimeType: String? = null,
    val codecs: String? = null,
    val bt2020: Boolean? = null,
    val transfer: VideoTransfer? = null,
    val lumaBitDepth: Int? = null,
    val chromaBitDepth: Int? = null,
    val staticHdrMetadata: Boolean = false,
)

internal data class VideoRangeDeclaration(
    val codecs: List<String> = emptyList(),
    val supplementalCodecs: List<String> = emptyList(),
    val videoRange: String? = null,
)

internal fun HlsVariantDeclaration.videoRangeEvidence() =
    VideoRangeDeclaration(codecs.value.orEmpty(), supplementalCodecs.value.orEmpty(), videoRange.value)

internal data class VideoRangeClassification(val range: SetupVideoRange, val profile: Int? = null,
    val conflict: Boolean = false)

internal data class ObservedVideoRange(
    val classification: VideoRangeClassification,
    val source: ReportSource,
    val association: Long? = null,
)

private val dolbyCodec = Regex("(?:dvhe|dvh1|dvav|dva1|dav1)\\.(0[0-9]|10)\\.(?:0[1-9]|1[0-3])", RegexOption.IGNORE_CASE)
private val hevcCodec = Regex("(?:hvc1|hev1)\\.[ABC]?[0-9]+\\.[0-9a-f]+\\.[LH][0-9]+(?:\\.[0-9a-f]{2}){0,6}",
    RegexOption.IGNORE_CASE)

private fun dolbyProfiles(codecs: List<String>) = codecs.mapNotNull {
    dolbyCodec.matchEntire(it)?.groupValues?.get(1)?.toInt()
}.distinct()

internal fun classifyVideoRange(input: VideoColourEvidence): VideoRangeClassification {
    val profiles = dolbyProfiles(input.codecs.orEmpty().split(',').map(String::trim))
    val range = when {
        input.mimeType.equals("video/dolby-vision", true) || profiles.isNotEmpty() -> DOLBY_VISION
        input.transfer == VideoTransfer.PQ && input.bt2020 == true &&
            (input.lumaBitDepth == 10 || input.chromaBitDepth == 10) &&
            listOfNotNull(input.lumaBitDepth, input.chromaBitDepth).all { it == 10 } &&
            input.staticHdrMetadata -> HDR10
        input.transfer == VideoTransfer.PQ -> PQ
        input.transfer == VideoTransfer.HLG -> HLG
        input.transfer == VideoTransfer.SDR -> SDR
        else -> UNKNOWN
    }
    return VideoRangeClassification(range, profiles.singleOrNull())
}

internal fun classifyVideoRange(declaration: VideoRangeDeclaration): VideoRangeClassification {
    val supplemental = declaration.supplementalCodecs.map { it.substringBefore('/') }
    val profiles = dolbyProfiles(declaration.codecs + supplemental)
    if (profiles.isNotEmpty()) return VideoRangeClassification(DOLBY_VISION, profiles.singleOrNull())
    val hdr10Plus = declaration.supplementalCodecs.any {
        val parts = it.split('/')
        hevcCodec.matches(parts.first()) && "cdm4" in parts.drop(1)
    }
    val range = when {
        hdr10Plus && declaration.videoRange in listOf(null, "PQ") -> HDR10_PLUS
        hdr10Plus -> return VideoRangeClassification(UNKNOWN, conflict = true)
        declaration.videoRange == "PQ" -> PQ
        declaration.videoRange == "HLG" -> HLG
        declaration.videoRange == "SDR" -> SDR
        else -> UNKNOWN
    }
    return VideoRangeClassification(range)
}

internal val SetupVideoRange.displayName: String get() = when (this) {
    DOLBY_VISION -> "Dolby Vision"
    HDR10_PLUS -> "HDR10+"
    HDR10 -> "HDR10"
    HLG -> "HLG"
    PQ -> "PQ"
    SDR -> "SDR"
    UNKNOWN -> "Unknown"
}

/** Both observations must already refer to the same native choice or consumed sample. */
internal fun selectVideoRange(first: ObservedVideoRange?, second: ObservedVideoRange?): ObservedVideoRange? {
    if (first == null) return second
    if (second == null) return first
    val a = first.classification
    val b = second.classification
    if (a.conflict || b.conflict) return null
    if (a.range == UNKNOWN) return second
    if (b.range == UNKNOWN) return first
    if (a.range == b.range) {
        if (a.profile != null && b.profile != null && a.profile != b.profile)
            return first.copy(classification = VideoRangeClassification(a.range))
        return if (a.profile == null && b.profile != null) second else first
    }
    if (a.range == DOLBY_VISION && b.range in setOf(PQ, HLG, HDR10)) return first
    if (b.range == DOLBY_VISION && a.range in setOf(PQ, HLG, HDR10)) return second
    if (a.range == HDR10_PLUS && b.range in setOf(PQ, HDR10)) return first
    if (b.range == HDR10_PLUS && a.range in setOf(PQ, HDR10)) return second
    if (a.range == HDR10 && b.range == PQ) return first
    if (b.range == HDR10 && a.range == PQ) return second
    return null
}
