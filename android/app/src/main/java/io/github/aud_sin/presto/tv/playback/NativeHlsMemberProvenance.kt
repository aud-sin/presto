package io.github.aud_sin.presto.tv.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.StreamKey
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.hls.HlsTrackMetadataEntry
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsRedundantGroup
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import io.github.aud_sin.presto.tv.measurement.HlsAudioAssociation
import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import io.github.aud_sin.presto.tv.measurement.HlsReference
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence

@OptIn(UnstableApi::class)
internal sealed interface NativeHlsMemberAssociation {
    data object Unresolved : NativeHlsMemberAssociation

    class Received(
        val material: SetupMaterialEvidence,
        val master: HlsMultivariantPlaylist,
        val periodId: MediaPeriodId,
        val group: TrackGroup,
        val trackIndex: Int,
        val identity: HlsLogicalIdentity,
        val redundantGroup: HlsRedundantGroup,
        val playlist: Uri,
        val origins: List<NativeHlsMemberOrigin>,
    ) : NativeHlsMemberAssociation
}

/** The reference belongs to the original declaration. The key addresses the adapted Master. */
@OptIn(UnstableApi::class)
internal class NativeHlsMemberOrigin(
    val key: StreamKey,
    val reference: HlsReference,
    val identity: HlsLogicalIdentity,
    val originalFormat: Format,
    val adaptedFormat: Format,
    val declarations: List<HlsReference> = listOf(reference),
)

/** Receipt of the parser's actual input and its two native views, before the tracker groups them. */
@OptIn(UnstableApi::class)
internal class PreparedHlsMaster private constructor(
    val material: SetupMaterialEvidence,
    val original: HlsMultivariantPlaylist,
    val adapted: HlsMultivariantPlaylist,
) {
    private val declarations = material.declarations
    private val videoRows = declarations.variants.groupBy { it.uri.effectiveUri?.toString() }
    private val audioRows = declarations.audio.groupBy { it.uri.effectiveUri?.toString() }
    private val iFrameUrls = declarations.iFrames.mapNotNull { it.uri.effectiveUri?.toString() }.toSet()
    private val originalVariants = original.variants.groupBy { it.url }
    private val originalAudio = original.audios.groupBy { it.url }
    private val initiallyReferencedAudio = original.variants.mapNotNull { it.audioGroupId }.toSet()

    fun restoresAudio(member: NativeHlsMemberAssociation.Received): Boolean = member.origins.any { origin ->
        audioRows[origin.reference.effectiveUri.toString()]?.singleOrNull()?.group?.value
            ?.let { it !in initiallyReferencedAudio } == true
    }

    fun variantOrigin(key: StreamKey): NativeHlsMemberOrigin? {
        val member = adapted.variants.getOrNull(key.streamIndex) ?: return null
        val raw = originalVariants[member.url]?.singleOrNull() ?: return null
        val address = member.url.toString()
        val row = videoRows[address]?.singleOrNull() ?: return null
        if (address in iFrameUrls || raw.isIFrame() || member.isIFrame() ||
            raw.stableVariantId != member.stableVariantId || row.stableId.value != raw.stableVariantId ||
            raw.audioGroupId != member.audioGroupId || row.audioGroup.value != raw.audioGroupId ||
            raw.pathwayId != member.pathwayId || row.pathway.value?.let { it != raw.pathwayId } == true ||
            raw.format.metadata !== member.format.metadata
        ) return null
        val metadata = raw.format.metadata?.let { entries ->
            (0 until entries.length()).mapNotNull { entries[it] as? HlsTrackMetadataEntry }.singleOrNull()
        } ?: return null
        if (metadata.variantInfos.size != 1) return null
        val identity = declarations.logicalVideoFor(row).identity ?: return null
        return NativeHlsMemberOrigin(key, row.uri, identity, raw.format, member.format)
    }

    /** The parser can collapse several declarations of one Video URI into one native variant. */
    fun variantOriginWithAliases(key: StreamKey): NativeHlsMemberOrigin? {
        variantOrigin(key)?.let { return it }
        val member = adapted.variants.getOrNull(key.streamIndex) ?: return null
        val raw = originalVariants[member.url]?.singleOrNull() ?: return null
        val rows = videoRows[member.url.toString()] ?: return null
        if (rows.size < 2 || member.url.toString() in iFrameUrls || raw.isIFrame() || member.isIFrame() ||
            raw.stableVariantId != member.stableVariantId || raw.videoGroupId != member.videoGroupId ||
            raw.subtitleGroupId != member.subtitleGroupId || raw.captionGroupId != member.captionGroupId ||
            raw.pathwayId != member.pathwayId ||
            raw.format.metadata !== member.format.metadata
        ) return null
        val metadata = raw.format.metadata?.let { entries ->
            (0 until entries.length()).mapNotNull { entries[it] as? HlsTrackMetadataEntry }.singleOrNull()
        } ?: return null
        val described = rows.map { row ->
            if (row.stableId.value != raw.stableVariantId ||
                row.pathway.value?.let { it != raw.pathwayId } == true) return null
            HlsTrackMetadataEntry.VariantInfo(row.averageBandwidth.value?.toInt() ?: Format.NO_VALUE,
                row.bandwidth.value?.toInt() ?: Format.NO_VALUE, row.videoGroup.value, row.audioGroup.value,
                row.subtitlesGroup.value, row.closedCaptions.value?.takeUnless { it == "NONE" })
        }
        if (described.groupingBy { it }.eachCount() != metadata.variantInfos.groupingBy { it }.eachCount()) return null
        val primary = rows.first()
        if (primary.audioGroup.value != raw.audioGroupId || rows.none { it.audioGroup.value == member.audioGroupId }) return null
        val identity = declarations.logicalVideoFor(primary).identity ?: return null
        if (rows.any { declarations.logicalVideoFor(it).identity !== identity }) return null
        return NativeHlsMemberOrigin(key, primary.uri, identity, raw.format, member.format, rows.map { it.uri })
    }

    fun audioOrigin(key: StreamKey): NativeHlsMemberOrigin? {
        val member = adapted.audios.getOrNull(key.streamIndex) ?: return null
        val address = member.url ?: return null
        val raw = originalAudio[address]?.singleOrNull()?.takeIf { it === member } ?: return null
        val row = audioRows[address.toString()]?.singleOrNull() ?: return null
        if (row.group.value != raw.groupId || row.stableId.value != raw.stableRenditionId || row.name.value != raw.name) {
            return null
        }
        val identity = declarations.logicalAudioFor(row).identity ?: return null
        return NativeHlsMemberOrigin(key, row.uri, identity, raw.format, member.format)
    }

    /** Conservative initial scope. The first variant is retained by the native main wrapper as video. */
    fun supportsChunklessMembers(variants: List<HlsRedundantGroup>, audios: List<HlsRedundantGroup>): Boolean =
        !declarations.declaresSessionEncryption && adapted.sessionKeyDrmInitData.isEmpty() &&
            adapted.videos.isEmpty() && adapted.subtitles.isEmpty() && adapted.closedCaptions.isEmpty() &&
            adapted.muxedAudioFormat == null && adapted.muxedCaptionFormats.isNullOrEmpty() &&
            declarations.variants.all { variant ->
                val audio = declarations.audioFor(variant) as? HlsAudioAssociation.Declared
                audio != null && audio.declarations.all { it.uri.effectiveUri != null }
            } && adapted.variants.all { member ->
                member.format.hasCodec(C.TRACK_TYPE_VIDEO, MimeTypes.VIDEO_H264) &&
                    (member.isIFrame() || member.format.hasCodec(C.TRACK_TYPE_AUDIO, MimeTypes.AUDIO_AAC))
            } && variants.firstOrNull()?.groupKey?.format?.let {
                it.hasCodec(C.TRACK_TYPE_VIDEO, MimeTypes.VIDEO_H264) &&
                    it.hasCodec(C.TRACK_TYPE_AUDIO, MimeTypes.AUDIO_AAC)
            } == true && audios.isNotEmpty() && adapted.audios.all { it.url != null } &&
            audios.all { it.groupKey.format.hasCodec(C.TRACK_TYPE_AUDIO, MimeTypes.AUDIO_AAC) }

    fun supportsObservedMembers(): Boolean = !declarations.declaresSessionEncryption &&
        adapted.sessionKeyDrmInitData.isEmpty()

    companion object {
        fun receive(material: SetupMaterialEvidence, text: String?, original: HlsMultivariantPlaylist,
            adapted: HlsMultivariantPlaylist): PreparedHlsMaster? {
            val base = material.declarations.effectiveUri.toString()
            if (text != material.original || original.baseUri != base || adapted.baseUri != base) return null
            return PreparedHlsMaster(material, original, adapted)
        }
    }
}

/** The TrackGroups and StreamKeys come from the same prepared child period. */
@OptIn(UnstableApi::class)
internal class PreparedHlsPeriodMembers(
    private val master: PreparedHlsMaster,
    private val periodId: MediaPeriodId,
    private val groups: TrackGroupArray,
    private val variants: List<HlsRedundantGroup>,
    private val audios: List<HlsRedundantGroup>,
    private val observeMixedMaster: Boolean = false,
    private val streamKeys: (List<FixedTrackSelection>) -> List<StreamKey>,
) {
    fun owns(group: TrackGroup): Boolean = (0 until groups.length).any { groups[it] === group }

    fun receive(currentMaster: PreparedHlsMaster?, group: TrackGroup, index: Int): NativeHlsMemberAssociation {
        if (currentMaster !== master || index !in 0 until group.length || !owns(group) ||
            (0 until groups.length).count { groups[it] == group } != 1
        ) return NativeHlsMemberAssociation.Unresolved

        val video = group.type == C.TRACK_TYPE_VIDEO
        if ((!video && group.type != C.TRACK_TYPE_AUDIO) ||
            group.getFormat(index).roleFlags and C.ROLE_FLAG_TRICK_PLAY != 0
        ) return NativeHlsMemberAssociation.Unresolved
        val mime = group.getFormat(index).sampleMimeType ?: return NativeHlsMemberAssociation.Unresolved
        if (!observeMixedMaster && mime != (if (video) MimeTypes.VIDEO_H264 else MimeTypes.AUDIO_AAC)) {
            return NativeHlsMemberAssociation.Unresolved
        }
        val expectedType = if (video) HlsMultivariantPlaylist.GROUP_INDEX_VARIANT else HlsMultivariantPlaylist.GROUP_INDEX_AUDIO
        val keys = try {
            streamKeys(listOf(FixedTrackSelection(group, index)))
        } catch (_: IndexOutOfBoundsException) {
            return NativeHlsMemberAssociation.Unresolved
        }
        if (keys.isEmpty() || keys.any { it.periodIndex != 0 || it.groupIndex != expectedType } ||
            keys.toSet().size != keys.size
        ) return NativeHlsMemberAssociation.Unresolved

        val indices = keys.map { it.streamIndex }.toSet()
        val redundant = (if (video) variants else audios).singleOrNull {
            val members = it.indicesInMultivariantPlaylist
            members.size == keys.size && members.toSet() == indices
        } ?: return NativeHlsMemberAssociation.Unresolved
        if (observeMixedMaster && !redundant.groupKey.format.hasCodec(group.type, mime) &&
            redundant.groupKey.format.sampleMimeType != mime) return NativeHlsMemberAssociation.Unresolved
        val origins = keys.map { key ->
            val origin = when {
                !video -> master.audioOrigin(key)
                observeMixedMaster -> master.variantOriginWithAliases(key)
                else -> master.variantOrigin(key)
            }
            origin ?: return NativeHlsMemberAssociation.Unresolved
        }
        val identity = origins.first().identity
        val playlist = redundant.currentPlaylistUrl
        if (origins.any { it.identity !== identity } || origins.none { it.reference.effectiveUri.toString() == playlist.toString() }) {
            return NativeHlsMemberAssociation.Unresolved
        }
        return NativeHlsMemberAssociation.Received(master.material, master.adapted, periodId, group, index, identity,
            redundant, playlist, origins)
    }
}

@OptIn(UnstableApi::class)
private fun HlsMultivariantPlaylist.Variant.isIFrame() = format.roleFlags and C.ROLE_FLAG_TRICK_PLAY != 0

@OptIn(UnstableApi::class)
private fun Format.hasCodec(type: Int, mime: String): Boolean = Util.getCodecCountOfType(codecs, type) == 1 &&
    MimeTypes.getMediaMimeType(Util.getCodecsOfType(codecs, type)) == mime
