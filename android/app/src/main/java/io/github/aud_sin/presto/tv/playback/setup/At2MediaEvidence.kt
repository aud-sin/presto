package io.github.aud_sin.presto.tv.playback.setup

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsRedundantGroup
import io.github.aud_sin.presto.tv.measurement.HlsAttributeState
import io.github.aud_sin.presto.tv.measurement.HlsAudioAssociation
import io.github.aud_sin.presto.tv.measurement.HlsAudioDeclaration
import io.github.aud_sin.presto.tv.measurement.HlsManifest
import io.github.aud_sin.presto.tv.measurement.HlsVariantDeclaration
import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.associatedAudioCodec
import io.github.aud_sin.presto.tv.playback.PreparedHlsMaster
import io.github.aud_sin.presto.tv.playback.compatiblePathwayVariants
import io.github.aud_sin.presto.tv.playback.withSteeringView
import io.github.aud_sin.presto.tv.playback.preserveSteeringAudioGroups
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun interface At2CapabilityAssessment {
    suspend fun assess(video: List<Format>, audio: List<Format>): At2Capabilities?
}

internal class At2Capabilities(
    val video: Map<Format, At2Compatibility>,
    val audio: Map<Format, At2Compatibility>,
    val isCurrent: () -> Boolean = { true },
)

internal class SetupAudioAcquisition(
    val material: SetupMaterialEvidence,
    val video: SetupVideoRequest,
    val exactAudio: HlsLogicalIdentity?,
    val read: suspend (HttpTask) -> HttpReply,
)

@OptIn(UnstableApi::class)
internal suspend fun assessAt2(
    original: String,
    manifest: HlsManifest,
    assessment: At2CapabilityAssessment,
): At2Initialisation = assessPlaybackCompatibility(original, manifest, assessment).initialAudio()

@OptIn(UnstableApi::class)
internal suspend fun assessPlaybackCompatibility(
    original: String,
    manifest: HlsManifest,
    assessment: At2CapabilityAssessment,
): SetupCompatibility = assessPlaybackCompatibility(original, manifest, assessment, null)

@OptIn(UnstableApi::class)
internal suspend fun assessPlaybackCompatibility(
    original: String,
    manifest: HlsManifest,
    assessment: At2CapabilityAssessment,
    acquisition: SetupAudioAcquisition?,
): SetupCompatibility {
    val associations = manifest.variants.associateWith(manifest::audioFor)
    if (associations.values.any { it !is HlsAudioAssociation.Declared } || manifest.audio.isEmpty() ||
        manifest.audio.any { it.group.value == null }
    ) {
        return SetupCompatibility.Insufficient
    }
    val prepared = withContext(Dispatchers.Default) { preparationEvidence(original, manifest) }
        ?: return SetupCompatibility.Insufficient
    val evidence = assessment.assess(prepared.video.values.distinct(), prepared.audio.values.distinct())
        ?: return SetupCompatibility.Insufficient
    val mixedAudioGroups = manifest.variants.groupBy { it.audioGroup.value }.filterValues { variants ->
        variants.mapNotNull(::associatedAudioCodec).distinct().size > 1
    }.keys
    fun pairs(refined: Map<HlsAudioDeclaration, At2Compatibility> = emptyMap()) = associations.flatMap { (variant, association) ->
        check(association is HlsAudioAssociation.Declared)
        association.declarations.map { audio ->
            val videoFormat = prepared.video[variant]
            val audioFormat = prepared.audio[audio]
            val codec = associatedAudioCodec(variant)
            val support = when {
                audio.group.value in mixedAudioGroups -> At2Compatibility.CONFLICT
                audio.declaresJoc && codec != null && MimeTypes.getMediaMimeType(codec) != MimeTypes.AUDIO_E_AC3 ->
                    At2Compatibility.CONFLICT
                else -> combination(videoFormat?.let(evidence.video::get),
                    refined[audio] ?: audioFormat?.let(evidence.audio::get))
            }
            PlaybackCompatibilityPair(manifest.logicalVideoFor(variant), manifest.logicalAudioFor(audio),
                support, preferences(audio, codec, audioFormat), variant, audio, videoFormat?.codecs,
                admitsUnknownAudio = audioFormat != null && videoFormat?.let(evidence.video::get) == At2Compatibility.SUPPORTED)
        }
    }
    val baseline = pairs()
    if (acquisition == null || acquisition.material.declarations !== manifest || !evidence.isCurrent()) {
        return SetupCompatibility(baseline, manifest = manifest, isCurrent = evidence.isCurrent)
    }
    val fixed = (acquisition.video as? FixedSetupVideo)?.identity
    val eligibleVideo = prepared.video.filter { (row, format) ->
        (fixed == null || manifest.logicalVideoFor(row).identity === fixed) &&
            evidence.video[format] == At2Compatibility.SUPPORTED
    }
    val candidates = prepared.audio.filter { (row, format) ->
        format.sampleRate == Format.NO_VALUE && evidence.audio[format] == At2Compatibility.UNKNOWN &&
            format.codecs in setupAudioCodecs && manifest.variantsFor(row).any { it in eligibleVideo }
    }
    val initial = SetupCompatibility(baseline, manifest = manifest, isCurrent = evidence.isCurrent)
    if (candidates.isEmpty()) return initial
    val target = acquisition.exactAudio ?: run {
        if (exactAt2(baseline, true, fixed) is At2Initialisation.ExactRequest) return initial
        // Query only a rendition that could settle AT2 while keeping every unresolved competitor.
        val hypothetical = pairs(candidates.mapValues { At2Compatibility.SUPPORTED })
        (exactAt2(hypothetical, true, fixed) as? At2Initialisation.ExactRequest)?.identity ?: return initial
    }
    val technical = mutableMapOf<HlsAudioDeclaration, SetupAudioMetadata>()
    val formats = mutableMapOf<HlsAudioDeclaration, Format>()
    for ((row, format) in candidates) {
        if (manifest.logicalAudioFor(row).identity !== target) continue
        val received = readSetupAudioMetadata(acquisition.material, row, format, acquisition.read) ?: continue
        technical[row] = received
        formats[row] = format.buildUpon().setSampleRate(received.sampleRate)
            .setChannelCount(received.channelCount).build()
    }
    if (formats.isEmpty() || !evidence.isCurrent()) return initial
    val refined = assessment.assess(listOf(eligibleVideo.values.first()), formats.values.distinct()) ?: return initial
    val supports = formats.mapNotNull { (row, format) -> refined.audio[format]?.let { row to it } }.toMap()
    return SetupCompatibility(pairs(supports), manifest = manifest,
        isCurrent = { evidence.isCurrent() && refined.isCurrent() }, technical = technical)
}

private fun combination(video: At2Compatibility?, audio: At2Compatibility?): At2Compatibility = when {
    video == At2Compatibility.INCOMPATIBLE || audio == At2Compatibility.INCOMPATIBLE -> At2Compatibility.INCOMPATIBLE
    video == At2Compatibility.CONFLICT || audio == At2Compatibility.CONFLICT -> At2Compatibility.CONFLICT
    video == At2Compatibility.SUPPORTED && audio == At2Compatibility.SUPPORTED -> At2Compatibility.SUPPORTED
    else -> At2Compatibility.UNKNOWN
}

private class PreparationEvidence(
    val video: Map<HlsVariantDeclaration, Format>,
    val audio: Map<HlsAudioDeclaration, Format>,
)

/** The same PP17/PP18 variant view is used by Setup and the Session parser. */
@OptIn(UnstableApi::class)
private fun preparationEvidence(original: String, manifest: HlsManifest): PreparationEvidence? {
    try {
        val base = Uri.parse(manifest.effectiveUri.toString())
        val parsed = DefaultHlsPlaylistParserFactory().createPlaylistParser()
            .parse(base, original.byteInputStream()) as? HlsMultivariantPlaylist ?: return null
        if (parsed.baseUri != base.toString() || parsed.muxedAudioFormat != null ||
            parsed.videos.isNotEmpty() || parsed.sessionKeyDrmInitData.isNotEmpty() || manifest.declaresSessionEncryption
        ) return null
        val material = SetupMaterialEvidence(manifest.effectiveUri, manifest, original)
        val adapted = preserveSteeringAudioGroups(material, parsed,
            parsed.withSteeringView(compatiblePathwayVariants(parsed, original)))
        val receipt = PreparedHlsMaster.receive(material,
            original, parsed, adapted) ?: return null
        val factory = HlsRedundantGroup.Factory(adapted)
        val variants = factory.createVariantRedundantGroupList()
        val renditions = factory.createRenditionRedundantGroupList(HlsRedundantGroup.AUDIO_RENDITION)
        // An I-frame group can precede all ordinary variants. Each ordinary pair has its own codec evidence.
        val videoRows = manifest.variants.associateBy { it.uri }
        val audioRows = manifest.audio.associateBy { it.uri }
        val video = buildMap {
            for (group in variants) {
                val origins = group.indicesInMultivariantPlaylist.mapNotNull {
                    receipt.variantOriginWithAliases(StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_VARIANT, it))
                }
                if (origins.size != group.indicesInMultivariantPlaylist.size ||
                    origins.map { it.identity }.distinct().size != 1
                ) continue
                for (origin in origins) for (reference in origin.declarations) {
                    val row = videoRows.getValue(reference)
                    videoFormat(row, origin.originalFormat)?.let { put(row, it) }
                }
            }
        }
        val audio = buildMap {
            for (group in renditions) {
                val origins = group.indicesInMultivariantPlaylist.mapNotNull {
                    receipt.audioOrigin(StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_AUDIO, it))
                }
                if (origins.size != group.indicesInMultivariantPlaylist.size ||
                    origins.map { it.identity }.distinct().size != 1
                ) continue
                for (origin in origins) {
                    val row = audioRows.getValue(origin.reference)
                    audioFormat(manifest, row, origin.originalFormat)?.let { put(row, it) }
                }
            }
        }
        return PreparationEvidence(video, audio)
    } catch (_: IOException) {
        return null
    } catch (_: RuntimeException) {
        return null
    }
}

@OptIn(UnstableApi::class)
private fun videoFormat(row: HlsVariantDeclaration, original: Format): Format? {
    val codecs = row.codecs.value ?: return null
    val declaredVideo = codecs.filter { MimeTypes.isVideo(MimeTypes.getMediaMimeType(it)) }.singleOrNull() ?: return null
    val resolution = row.resolution.value ?: return null
    val range = row.videoRange.value ?: return null
    if (row.videoGroup.state != HlsAttributeState.MISSING ||
        row.supplementalCodecs.state != HlsAttributeState.MISSING ||
        associatedAudioCodec(row) == null || !hasAudioAndVideoCodecs(original) ||
        Util.getCodecsOfType(original.codecs, C.TRACK_TYPE_VIDEO) != declaredVideo ||
        original.width != resolution.width || original.height != resolution.height ||
        original.frameRate != row.frameRate.value?.toFloat()
    ) return null
    val transfer = when (range) {
        "PQ" -> C.COLOR_TRANSFER_ST2084
        "HLG" -> C.COLOR_TRANSFER_HLG
        else -> null
    }
    val nativeTransfer = original.colorInfo?.colorTransfer
    if (transfer != null && nativeTransfer != null && nativeTransfer != Format.NO_VALUE && nativeTransfer != transfer) return null
    val colour = if (transfer == null) original.colorInfo else
        (original.colorInfo?.buildUpon() ?: ColorInfo.Builder()).setColorTransfer(transfer).build()
    return original.buildUpon().setCodecs(declaredVideo).setSampleMimeType(MimeTypes.getMediaMimeType(declaredVideo))
        .setColorInfo(colour).build()
}

@OptIn(UnstableApi::class)
private fun audioFormat(manifest: HlsManifest, row: HlsAudioDeclaration, original: Format): Format? {
    val codec = manifest.declaredCodec(row) ?: return null
    if (manifest.variantsFor(row).any { associatedAudioCodec(it) != codec }) return null
    val mime = if (row.declaresJoc && MimeTypes.getMediaMimeType(codec) == MimeTypes.AUDIO_E_AC3) {
        MimeTypes.AUDIO_E_AC3_JOC
    } else MimeTypes.getMediaMimeType(codec)
    // Media3 represents an EC-3 declaration with JOC channels as ec+3 in its rendition Format.
    val codecMatches = original.codecs.equals(codec, ignoreCase = true) ||
        (mime == MimeTypes.AUDIO_E_AC3_JOC && original.codecs == "ec+3")
    if (mime == null || original.sampleMimeType != mime || !MimeTypes.isAudio(mime) ||
        row.sampleRate.state == HlsAttributeState.INVALID ||
        original.sampleRate != (row.sampleRate.value ?: Format.NO_VALUE) ||
        row.channels.state == HlsAttributeState.INVALID ||
        original.channelCount != (row.channels.value?.declaredCount ?: Format.NO_VALUE) ||
        !codecMatches
    ) return null
    return original
}

@OptIn(UnstableApi::class)
private fun hasAudioAndVideoCodecs(format: Format): Boolean =
    Util.getCodecCountOfType(format.codecs, C.TRACK_TYPE_VIDEO) == 1 &&
        Util.getCodecCountOfType(format.codecs, C.TRACK_TYPE_AUDIO) == 1

@OptIn(UnstableApi::class)
private fun preferences(row: HlsAudioDeclaration, codec: String?, native: Format?): List<At2Preference> {
    val categories = when {
        row.declaresAudioDescription -> listOf(At2Category.AUDIO_DESCRIPTION)
        row.characteristics.state == HlsAttributeState.INVALID ||
            row.characteristics.value.orEmpty().any { it.startsWith("public.accessibility.") } -> emptyList()
        row.declaresOriginal -> listOf(At2Category.ORIGINAL)
        row.default.value == true -> listOf(At2Category.DEFAULT)
        else -> listOf(At2Category.ORDINARY)
    }
    val mimeType = codec?.let(MimeTypes::getMediaMimeType)
    val format = when {
        row.declaresJoc -> At2Format.ATMOS.takeIf { mimeType == MimeTypes.AUDIO_E_AC3 }
        mimeType == MimeTypes.AUDIO_E_AC3 -> At2Format.DD_PLUS
        mimeType == MimeTypes.AUDIO_AC3 -> At2Format.DD
        mimeType == MimeTypes.AUDIO_AAC -> At2Format.AAC
        mimeType != null && MimeTypes.isAudio(mimeType) -> At2Format.OTHER
        else -> null
    }
    // MPEG-1 audio (object type 0x6B) has one or two full-range channels and no separate LFE.
    val layout = native?.channelCount?.takeIf { codec.equals("mp4a.6b", ignoreCase = true) && it in 1..2 }
        ?.let { At2Layout(it, 0) }
    return categories.map { At2Preference(it, format, layout) }
}
