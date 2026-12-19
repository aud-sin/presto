package io.github.aud_sin.presto.tv.playback.setup

import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import io.github.aud_sin.presto.tv.measurement.HlsAudioDeclaration
import io.github.aud_sin.presto.tv.measurement.HlsManifest
import io.github.aud_sin.presto.tv.measurement.HlsResolution
import io.github.aud_sin.presto.tv.measurement.HlsReference
import io.github.aud_sin.presto.tv.measurement.declaresVideo
import java.math.BigDecimal

internal sealed interface SetupMediaRequest
internal sealed interface SetupVideoRequest : SetupMediaRequest
internal data object AutomaticSetupVideo : SetupVideoRequest
internal data class FixedSetupVideo(val identity: HlsLogicalIdentity) : SetupVideoRequest
internal data class ExactSetupAudio(val identity: HlsLogicalIdentity) : SetupMediaRequest

internal enum class SetupMediaValidity { INSUFFICIENT, UNKNOWN, CONFLICT, INCOMPATIBLE, AUDIO_CAPABILITY_UNESTABLISHED, SUPPORTED }

internal enum class SetupVideoRange { DOLBY_VISION, HDR10_PLUS, HDR10, HLG, PQ, SDR, UNKNOWN }

internal data class SetupVideoOption(
    val request: FixedSetupVideo,
    val resolution: HlsResolution?,
    val range: SetupVideoRange,
    val average: ULong?,
    val frameRate: BigDecimal?,
    val codec: String?,
    val stableId: String?,
)

internal data class SetupAudioOption(
    val request: ExactSetupAudio,
    val language: String?,
    val original: Boolean,
    val description: Boolean,
    val format: At2Format?,
    val layout: At2Layout?,
)

internal data class SetupMediaOptions(
    val automatic: Boolean = false,
    val video: List<SetupVideoOption> = emptyList(),
    val audio: List<SetupAudioOption> = emptyList(),
    val validity: SetupMediaValidity = SetupMediaValidity.INSUFFICIENT,
) {
    val videoCount get() = video.size + if (automatic) 1 else 0
    val canOpenVideo get() = videoCount > 1 || (videoCount > 0 && validity == SetupMediaValidity.INCOMPATIBLE)
    val canOpenAudio get() = audio.size > 1 || (audio.isNotEmpty() && validity == SetupMediaValidity.INCOMPATIBLE)

    fun contains(request: SetupMediaRequest): Boolean = when (request) {
        AutomaticSetupVideo -> automatic
        is FixedSetupVideo -> video.any { it.request == request }
        is ExactSetupAudio -> audio.any { it.request == request }
    }
}

/** The same evidenced relation drives initialisation and both requested-configuration projections. */
internal class SetupCompatibility(
    private val pairs: List<PlaybackCompatibilityPair>,
    private val complete: Boolean = true,
    private val manifest: HlsManifest? = null,
    private val isCurrent: () -> Boolean = { true },
    private val technical: Map<HlsAudioDeclaration, SetupAudioMetadata> = emptyMap(),
) {
    val hasTechnicalEvidence get() = technical.isNotEmpty()
    val current get() = isCurrent()

    fun initialAudio(video: SetupVideoRequest = AutomaticSetupVideo) =
        exactAt2(pairs, complete && isCurrent(), (video as? FixedSetupVideo)?.identity)

    fun exactSelection(material: SetupMaterialEvidence, video: SetupVideoRequest, audio: ExactSetupAudio): ExactMediaSelection? {
        if (!complete || material.declarations !== manifest || !isCurrent()) return null
        val relevant = pairs.filter {
            it.audio.identity === audio.identity && (video !is FixedSetupVideo || it.video.identity === video.identity)
        }
        val supported = relevant.filter(::qualified).groupBy { requireNotNull(it.video.identity) }
        if (supported.isEmpty()) return null
        if (video == AutomaticSetupVideo && !coversAutomatic(relevant, supported.keys)) return null
        val references = supported.values.flatten().map { it.rendition }.toSet()
        val received = technical.filterKeys { it in references }.values.toList()
        if (received.any { it.material !== material }) return null
        if (received.groupBy { it.playlist }.values.any { it.size != 1 } ||
            received.flatMap { it.maps }.groupBy { it.url to it.span }.values.any { maps ->
                maps.any { !it.bytes.contentEquals(maps.first().bytes) }
            }
        ) return null
        return ExactMediaSelection(material, video, audio, supported, isCurrent, received, this)
    }

    fun options(video: SetupVideoRequest, audio: ExactSetupAudio?): SetupMediaOptions {
        if (!complete || !isCurrent()) return SetupMediaOptions()
        val withAudio = if (audio == null) emptyList() else pairs.filter { it.audio.identity === audio.identity }
        val withVideo = when (video) {
            AutomaticSetupVideo -> pairs
            is FixedSetupVideo -> pairs.filter { it.video.identity === video.identity }
        }
        val videos = withAudio.filter(::qualified).groupBy { it.video }.map { (track, matches) ->
            val rows = matches.map { it.variant }.distinct()
            val range = matches.map { pair ->
                when {
                    pair.videoCodec?.let { it.startsWith("dvh", true) || it.startsWith("dva", true) } == true ->
                        SetupVideoRange.DOLBY_VISION
                    pair.variant.videoRange.value == "HLG" -> SetupVideoRange.HLG
                    pair.variant.videoRange.value == "PQ" -> SetupVideoRange.PQ
                    pair.variant.videoRange.value == "SDR" -> SetupVideoRange.SDR
                    else -> SetupVideoRange.UNKNOWN
                }
            }.common() ?: SetupVideoRange.UNKNOWN
            SetupVideoOption(FixedSetupVideo(requireNotNull(track.identity)), rows.map { it.resolution.value }.common(),
                range, track.declaredAverage(rows).bitsPerSecond, rows.map { it.frameRate.value }.common(),
                matches.map { it.videoCodec }.common(), rows.map { it.stableId.value }.common())
        }
        val audios = withVideo.filter(::qualified).groupBy { it.audio }.map { (track, matches) ->
            val rows = matches.map { it.rendition }.distinct()
            val preferences = matches.flatMap { it.preferences }
            SetupAudioOption(ExactSetupAudio(requireNotNull(track.identity)), rows.map { it.language.value }.common(),
                matches.all { it.preferences.singleOrNull()?.category == At2Category.ORIGINAL },
                rows.all { it.declaresAudioDescription },
                preferences.map { it.format }.common(), preferences.map { it.layout }.common())
        }
        val current = if (audio == null) emptyList() else withVideo.filter { it.audio.identity === audio.identity }
        val automatic = coversAutomatic(withAudio, videos.map { it.request.identity }.toSet())
        val validity = when {
            audio == null -> SetupMediaValidity.INSUFFICIENT
            video == AutomaticSetupVideo && !automatic && current.any(::qualified) ->
                if (current.any { it.compatibility == At2Compatibility.CONFLICT }) SetupMediaValidity.CONFLICT
                else SetupMediaValidity.UNKNOWN
            current.any { qualified(it) && it.compatibility == At2Compatibility.SUPPORTED } -> SetupMediaValidity.SUPPORTED
            current.any(::qualified) -> SetupMediaValidity.AUDIO_CAPABILITY_UNESTABLISHED
            current.any { it.compatibility == At2Compatibility.CONFLICT } -> SetupMediaValidity.CONFLICT
            current.any { it.compatibility != At2Compatibility.INCOMPATIBLE } -> SetupMediaValidity.UNKNOWN
            current.isNotEmpty() || (withVideo.isNotEmpty() && withAudio.isNotEmpty()) -> SetupMediaValidity.INCOMPATIBLE
            else -> SetupMediaValidity.UNKNOWN
        }
        return SetupMediaOptions(automatic, videos, audios, validity)
    }

    private fun coversAutomatic(relevant: List<PlaybackCompatibilityPair>, supported: Set<HlsLogicalIdentity>) =
        supported.isNotEmpty() && relevant.none {
            it.compatibility != At2Compatibility.INCOMPATIBLE && it.video.identity !in supported
        }

    private fun qualified(pair: PlaybackCompatibilityPair) = pair.admitsExactSelection && pair.variant.declaresVideo()

    companion object {
        val Insufficient = SetupCompatibility(emptyList(), complete = false)
    }
}

internal class ExactMediaSelection(
    val material: SetupMaterialEvidence,
    val video: SetupVideoRequest,
    val audio: ExactSetupAudio,
    private val pairs: Map<HlsLogicalIdentity, List<PlaybackCompatibilityPair>>,
    val isCurrent: () -> Boolean,
    val technical: List<SetupAudioMetadata> = emptyList(),
    private val compatibility: SetupCompatibility? = null,
) {
    val videoIdentities get() = pairs.keys
    val policy get() = PlaybackMediaPolicy(video, audio)

    fun alternatives(): List<ExactMediaSelection> {
        val relation = compatibility ?: return emptyList()
        return relation.options(AutomaticSetupVideo, audio).audio.flatMap { option ->
            val options = relation.options(AutomaticSetupVideo, option.request)
            val videos = listOfNotNull(AutomaticSetupVideo.takeIf { options.automatic }) +
                options.video.map { it.request }
            videos.mapNotNull { video ->
                relation.exactSelection(material, video, option.request)?.takeIf { candidate ->
                    // Only the Session's already acquired preparation objects may back native selection.
                    candidate.technical.all { it in technical }
                }
            }
        }
    }

    fun options(): SetupMediaOptions = compatibility?.options(video, audio) ?: SetupMediaOptions()

    /** Each redundant member must have a supported original declaration edge in both directions. */
    fun supports(identity: HlsLogicalIdentity, videoOrigins: List<List<HlsReference>>,
        audioOrigins: List<HlsReference>, currentVideo: List<HlsReference>, currentAudio: HlsReference,
        pathway: String? = null): Boolean {
        val supported = pairs[identity] ?: return false
        val metadata = technical.singleOrNull { it.declaration.uri === currentAudio }
        if (metadata != null && (metadata.identity !== audio.identity ||
                (metadata.pathway != null && metadata.pathway != pathway))
        ) return false
        return supported.any { it.variant.uri in currentVideo && it.rendition.uri === currentAudio } &&
            videoOrigins.all { references ->
            supported.any { it.variant.uri in references && it.rendition.uri in audioOrigins }
        } && audioOrigins.all { reference ->
            supported.any { pair -> pair.rendition.uri === reference && videoOrigins.any { pair.variant.uri in it } }
        }
    }
}

/** A null Audio request leaves the initial choice to the native selector. */
internal data class PlaybackMediaPolicy(val video: SetupVideoRequest, val audio: ExactSetupAudio?) {
    companion object {
        val NativeDefault = PlaybackMediaPolicy(AutomaticSetupVideo, null)
    }
}

private fun <T> List<T>.common(): T? = distinct().singleOrNull()
