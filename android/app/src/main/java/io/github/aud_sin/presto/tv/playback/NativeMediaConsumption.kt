package io.github.aud_sin.presto.tv.playback

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import io.github.aud_sin.presto.tv.measurement.HlsManifest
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
    private var videoOrigin: Origin? = null
    private var audioManifest: HlsManifest? = null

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
        if (type == C.TRACK_TYPE_VIDEO) videoOrigin = null else audioManifest = null
        publish(type == C.TRACK_TYPE_VIDEO, ++nextEpoch, null)
        if (type == C.TRACK_TYPE_AUDIO) refreshVideoDeclaration()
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
                    if (video) videoOrigin = null else audioManifest = null
                    publish(video, epoch, null)
                    if (!video) refreshVideoDeclaration()
                }
                return@receive
            }
            val from = candidate.origin
            val rendition = renditionIds.getOrPut(candidate.member.identity) { renditionIds.size.toLong() + 1 }
            if (before?.rendition == rendition && before.origin == from.key.streamIndex &&
                before.consumedVideoColour == stream.videoColour) return@receive
            val manifest = candidate.member.material.declarations
            val audio = manifest.audio.singleOrNull { !video && it.uri === from.reference }
            val format = stream.group.getFormat(candidate.member.trackIndex)
            val now = SystemClock.elapsedRealtime()
            val sameOrigin = before?.rendition == rendition && before.origin == from.key.streamIndex
            val member = EffectiveMediaMember(video, epoch, rendition, from.key.streamIndex,
                if (sameOrigin) checkNotNull(before).atMs else now,
                audio?.ordinal, null, null, audio?.name?.value.safeTrackName(),
                audio?.language?.value.safeTrackName(), previousRendition = if (sameOrigin) before?.previousRendition
                    else predecessors.remove(type)?.rendition,
                nativeVideoQuality = format.takeIf { video && it.width > 0 && it.height > 0 }?.let {
                    VideoQuality(it.width, it.height)
                }, detailsAtMs = now, consumedVideoColour = stream.videoColour)
            if (video) videoOrigin = candidate else audioManifest = manifest
            val qualified = if (video) qualifyVideo(member, candidate, now) else member
            current[type] = qualified
            publish(video, epoch, qualified)
            if (!video) refreshVideoDeclaration()
        }
        stream.receiveChunk = { chunk ->
            val member = current[type]?.takeIf { it.epoch == epoch && nativeCurrent() &&
                origins[chunk.playlist.toString()]?.singleOrNull()?.origin?.key?.streamIndex == it.origin
            }
            receiveChunk(chunk, member?.let { chunk.logicalSegment(tracker, it) })
        }
    }

    private fun qualifyVideo(member: EffectiveMediaMember, candidate: Origin, atMs: Long): EffectiveMediaMember {
        val manifest = candidate.member.material.declarations
        val variants = manifest.variants.filter { it.uri in candidate.origin.declarations }
        val audio = current[C.TRACK_TYPE_AUDIO]?.declaration.takeIf { audioManifest === manifest }
        return member.withVideoDeclaration(manifest, variants, audio, atMs)
    }

    private fun refreshVideoDeclaration() {
        val before = current[C.TRACK_TYPE_VIDEO] ?: return
        val origin = videoOrigin ?: return
        val qualified = qualifyVideo(before, origin, before.detailsAtMs)
        if (before == qualified) return
        val updated = qualified.copy(detailsAtMs = SystemClock.elapsedRealtime())
        current[C.TRACK_TYPE_VIDEO] = updated
        publish(true, updated.epoch, updated)
    }
}
