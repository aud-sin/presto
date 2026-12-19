package io.github.aud_sin.presto.tv.playback

import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.chunk.MediaChunk
import io.github.aud_sin.presto.tv.BuildConfig

@OptIn(UnstableApi::class)
internal class NativeHlsConsumedChunk(val playlist: Uri, val chunk: MediaChunk, val part: Int, val discontinuity: Int,
    val initialisation: DataSpec?, val composition: MediaTrackComposition?)

/** Original Spec is used only to join the existing, owner-bound transport ledger. */
@OptIn(UnstableApi::class)
internal class NativeHlsSegmentEvidence(val member: EffectiveMediaMember, val spec: DataSpec, val loadId: Long,
    val sequence: Long, val discontinuity: Long, val durationUs: Long, val composition: MediaTrackComposition)

@OptIn(UnstableApi::class)
internal fun NativeHlsConsumedChunk.logicalSegment(tracker: HlsPlaylistTracker,
    member: EffectiveMediaMember): NativeHlsSegmentEvidence? {
    val expectedRole = if (member.video) PlaybackLoadRole.VIDEO else PlaybackLoadRole.AUDIO
    if (composition == null || composition.role != expectedRole)
        return unavailable(expectedRole, "extractor-composition")
    if (part != C.INDEX_UNSET || chunk.chunkIndex < 0) return unavailable(expectedRole, "part-or-index")
    val vod = tracker.getPlaylistSnapshot(playlist, false) ?: return unavailable(expectedRole, "playlist-unobserved")
    // An immutable VOD snapshot can be associated after the native read without choosing between revisions.
    if (vod.playlistType != HlsMediaPlaylist.PLAYLIST_TYPE_VOD || !vod.hasEndTag)
        return unavailable(expectedRole, "playlist-type-${vod.playlistType}-ended-${vod.hasEndTag}")
    val index = chunk.chunkIndex - vod.mediaSequence
    if (index !in 0L until vod.segments.size.toLong()) return unavailable(expectedRole, "sequence-unassociated")
    val segment = vod.segments[index.toInt()]
    val start = (vod.startTimeUs - tracker.initialStartTimeUs) + segment.relativeStartTimeUs
    val sequence = vod.discontinuitySequence.toLong() + segment.relativeDiscontinuitySequence
    val spec = chunk.dataSpec
    if (segment.hasGapTag || segment.fullSegmentEncryptionKeyUri != null || segment.drmInitData != null ||
        segment.durationUs <= 0) return unavailable(expectedRole, "segment-unqualified")
    if (sequence != discontinuity.toLong() || chunk.startTimeUs != start || chunk.durationUs != segment.durationUs)
        return unavailable(expectedRole, "timeline-unassociated")
    if (!segment.matches(vod, spec) ||
        vod.segments.count { it.matches(vod, spec) } != 1 ||
        vod.segments.any { it.initializationSegment?.matches(vod, spec) == true }
    ) return unavailable(expectedRole, "original-span-unassociated")
    return NativeHlsSegmentEvidence(member, spec, chunk.loadTaskId, chunk.chunkIndex, sequence, segment.durationUs,
        composition)
}

@OptIn(UnstableApi::class)
private fun NativeHlsConsumedChunk.unavailable(expected: PlaybackLoadRole, reason: String): Nothing? {
    if (BuildConfig.DEBUG) Log.i("PrestoFormal", "segmentUnqualified=$reason expectedRole=$expected composition=$composition " +
        "sequence=${chunk.chunkIndex}")
    return null
}

@OptIn(UnstableApi::class)
private fun HlsMediaPlaylist.Segment.matches(playlist: HlsMediaPlaylist, spec: DataSpec): Boolean =
    UriUtil.resolveToUri(playlist.baseUri, url) == spec.uri && byteRangeOffset == spec.position && byteRangeLength == spec.length
