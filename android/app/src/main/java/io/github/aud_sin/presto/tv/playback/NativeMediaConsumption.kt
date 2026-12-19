package io.github.aud_sin.presto.tv.playback

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicReference

/** Observes what the native Period actually consumes, including samples retained after a switch. */
@OptIn(UnstableApi::class)
internal class NativeMediaConsumption(
    private val stalls: NativePlaybackStalls,
    private val publish: (Boolean, Long, EffectiveMediaMember?) -> Unit,
) {
    private data class Origin(val member: NativeHlsMemberAssociation.Received, val origin: NativeHlsMemberOrigin)

    private val renditionIds = IdentityHashMap<HlsLogicalIdentity, Long>()
    private val epochs = mutableMapOf<Int, Long>()
    private val current = mutableMapOf<Int, EffectiveMediaMember>()
    private val predecessors = mutableMapOf<Int, EffectiveMediaMember>()
    private val pendingManual = AtomicReference(emptySet<Int>())
    private var nextEpoch = 0L

    fun manualSelection(roles: Set<Int>) {
        pendingManual.updateAndGet { it + roles }
    }

    fun applied(id: MediaPeriodId, discardedBuffer: Boolean, retained: Set<Int>, previous: Set<Int>) {
        val changed = pendingManual.getAndSet(emptySet())
        if (discardedBuffer) stalls.selectionReset(id, changed - retained)
        for (type in previous - retained) invalidate(type, rememberPrevious = type in changed)
    }

    fun reset(id: MediaPeriodId) {
        for (type in epochs.keys.toList()) invalidate(type)
        stalls.clearSelectionReset(id)
    }

    private fun invalidate(type: Int, rememberPrevious: Boolean = false) {
        epochs.remove(type)
        val previous = current.remove(type) ?: predecessors[type]
        if (rememberPrevious && previous != null) predecessors[type] = previous else predecessors.remove(type)
        publish(type == C.TRACK_TYPE_VIDEO, ++nextEpoch, null)
    }

    fun bind(stream: NativeHlsObservedStream, id: MediaPeriodId, members: List<NativeHlsMemberAssociation.Received>,
        tracker: HlsPlaylistTracker, nativeCurrent: () -> Boolean,
        receiveChunk: (NativeHlsConsumedChunk, NativeHlsSegmentEvidence?) -> Unit) {
        val type = stream.group.type
        val video = type == C.TRACK_TYPE_VIDEO
        val epoch = ++nextEpoch
        epochs[type] = epoch
        val origins = members.flatMap { member -> member.origins.map { Origin(member, it) } }
            .groupBy { it.origin.reference.effectiveUri?.toString() }
        stream.receive = receive@{ uri, timeUs ->
            if (epochs[type] != epoch) return@receive
            val candidate = if (nativeCurrent() && uri != null && timeUs != null) {
                stalls.consumed(id, type)
                origins[uri.toString()]?.singleOrNull()
            } else null
            val before = current[type]
            if (candidate == null) {
                if (before != null) {
                    current.remove(type)
                    publish(video, epoch, null)
                }
                return@receive
            }
            val from = candidate.origin
            val rendition = renditionIds.getOrPut(candidate.member.identity) { renditionIds.size.toLong() + 1 }
            if (before?.rendition == rendition && before.origin == from.key.streamIndex) return@receive
            val manifest = candidate.member.material.declarations
            val audio = manifest.audio.singleOrNull { !video && it.uri === from.reference }
            val videoRow = manifest.variants.singleOrNull { video && it.uri in from.declarations }
            val format = stream.group.getFormat(candidate.member.trackIndex)
            val member = EffectiveMediaMember(video, epoch, rendition, from.key.streamIndex, SystemClock.elapsedRealtime(),
                audio?.ordinal ?: videoRow?.ordinal, videoRow?.averageBandwidth?.value.reportBandwidth(),
                videoRow?.bandwidth?.value.reportBandwidth(), audio?.name?.value.safeTrackName(),
                audio?.language?.value.safeTrackName(), previousRendition = predecessors.remove(type)?.rendition,
                nativeVideoQuality = format.takeIf { video && it.width > 0 && it.height > 0 }?.let {
                    VideoQuality(it.width, it.height)
                })
            current[type] = member
            publish(video, epoch, member)
        }
        stream.receiveChunk = { chunk ->
            val member = current[type]?.takeIf { it.epoch == epoch && nativeCurrent() &&
                origins[chunk.playlist.toString()]?.singleOrNull()?.origin?.key?.streamIndex == it.origin
            }
            receiveChunk(chunk, member?.let { chunk.logicalSegment(tracker, it) })
        }
    }
}
