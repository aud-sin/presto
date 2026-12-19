package io.github.aud_sin.presto.tv.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.StreamKey
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.hls.playlist.HlsRedundantGroup
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import java.util.IdentityHashMap
import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity

@OptIn(UnstableApi::class)
internal interface NativeHlsPeriodObservation {
    val observeMixedMaster: Boolean get() = false
    fun prepared(id: MediaPeriodId, groups: TrackGroupArray)
    fun releasing(id: MediaPeriodId)
    fun released(id: MediaPeriodId, sameLiveContext: Boolean)
}

/** Receives the actual HLS child period before forwarding its prepared callback. */
@OptIn(UnstableApi::class)
internal class NativeHlsMemberSource(
    source: HlsMediaSource,
    private val tracker: HlsPlaylistTracker,
    private val observer: NativeHlsPeriodObservation?,
    private val exact: NativeExactSelection?,
    private val receiveChunk: ((NativeHlsConsumedChunk, NativeHlsSegmentEvidence?) -> Unit)? = null,
    private val logEvidence: ((String) -> Unit)? = null,
    private val nativeConsumption: NativeMediaConsumption? = null,
    private val preparedMaster: () -> PreparedHlsMaster?,
) : WrappingMediaSource(source) {
    private val periods = IdentityHashMap<MediaPeriod, PreparedHlsPeriodMembers?>()
    @Volatile private var playbackThread: Thread? = null
    @Volatile private var nativeMembers = emptyMap<TrackGroup, List<NativeHlsMemberAssociation.Received?>>()

    fun nativeIdentity(group: TrackGroup, index: Int): HlsLogicalIdentity? =
        nativeMembers[group]?.getOrNull(index)?.identity

    fun manualSelection(roles: Set<Int>) { nativeConsumption?.manualSelection(roles) }
    var associationChanged: ((MediaPeriodId, Boolean) -> Boolean)? = null

    private data class Pathway(val group: HlsRedundantGroup, val id: String?, val playlist: Uri?)

    private fun pathways(): List<Pathway> = listOf(HlsRedundantGroup.VARIANT, HlsRedundantGroup.AUDIO_RENDITION)
        .flatMap { tracker.getRedundantGroups(it).orEmpty() }
        .map { Pathway(it, it.currentPathwayId, it.currentPlaylistUrl) }

    override fun createPeriod(id: MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod {
        val child = super.createPeriod(id, allocator, startPositionUs)
        playbackThread = Thread.currentThread()
        periods[child] = null
        return ObservedPeriod(child, id)
    }

    override fun releasePeriod(mediaPeriod: MediaPeriod) {
        val period = mediaPeriod as ObservedPeriod
        val child = period.child
        val previousMaster = if (observer != null) currentMaster() else null
        observer?.releasing(period.id)
        period.detachStreams()
        exact?.releasing(period.id)
        nativeConsumption?.reset(period.id)
        if (nativeConsumption != null) nativeMembers = emptyMap()
        periods.remove(child)
        super.releasePeriod(child)
        observer?.released(period.id, previousMaster != null && currentMaster() === previousMaster &&
            Thread.currentThread() === playbackThread)
    }

    /** Called on the playback thread with the actual mapped group supplied by Media3. */
    fun receive(group: TrackGroup, index: Int): NativeHlsMemberAssociation {
        if (Thread.currentThread() !== playbackThread) return NativeHlsMemberAssociation.Unresolved
        val master = currentMaster() ?: return NativeHlsMemberAssociation.Unresolved
        val period = periods.values.filterNotNull().singleOrNull { it.owns(group) }
            ?: return NativeHlsMemberAssociation.Unresolved
        return period.receive(master, group, index)
    }

    private fun register(child: MediaPeriod, id: MediaPeriodId) {
        if (!periods.containsKey(child)) return
        periods[child] = null
        if (nativeConsumption != null) nativeMembers = emptyMap()
        val master = currentMaster() ?: return
        val groups = child.trackGroups
        val variants = tracker.getRedundantGroups(HlsRedundantGroup.VARIANT)?.toList() ?: return
        val audios = tracker.getRedundantGroups(HlsRedundantGroup.AUDIO_RENDITION).orEmpty().toList()
        val mixed = observer?.observeMixedMaster ?: true
        val eligible = if (mixed) {
            master.supportsObservedMembers() && variants.isNotEmpty() && (audios.isNotEmpty() || nativeConsumption != null) &&
                (0 until groups.length).any { groups[it].type == C.TRACK_TYPE_VIDEO || groups[it].type == C.TRACK_TYPE_AUDIO }
        } else {
            (0 until groups.length).count { groups[it].type == C.TRACK_TYPE_VIDEO } == 1 &&
                master.supportsChunklessMembers(variants, audios)
        }
        if (!eligible) return
        val received = PreparedHlsPeriodMembers(master, id, groups, variants, audios, mixed, child::getStreamKeys)
        periods[child] = received
        if (nativeConsumption != null) {
            nativeMembers = (0 until groups.length).map(groups::get)
                .filter { it.type == C.TRACK_TYPE_VIDEO || it.type == C.TRACK_TYPE_AUDIO }
                .associateWith { group ->
                    (0 until group.length).map { received.receive(master, group, it) as? NativeHlsMemberAssociation.Received }
                }
        }
        exact?.restoredAudioMembers((0 until groups.length).asSequence().map(groups::get)
            .filter { it.type == C.TRACK_TYPE_AUDIO }
            .flatMap { group -> (0 until group.length).asSequence().mapNotNull {
                received.receive(master, group, it) as? NativeHlsMemberAssociation.Received
            } }.filter(master::restoresAudio).groupingBy { member ->
                member.group.getFormat(member.trackIndex).sampleMimeType ?: "unknown"
            }.eachCount())
        observer?.prepared(id, groups)
    }

    private fun currentMaster() = preparedMaster()?.takeIf { tracker.multivariantPlaylist === it.adapted }

    private inner class ObservedPeriod(val child: MediaPeriod, val id: MediaPeriodId) : MediaPeriod by child {
        private val watched = mutableListOf<NativeHlsObservedStream>()
        private var receivedPathways = emptyList<Pathway>()
        private var receivedMaster: PreparedHlsMaster? = null
        private var receivedGroups: TrackGroupArray? = null
        private var loadingHeldForAssociation = false

        // Kotlin delegation leaves Java interface defaults on the wrapper.
        override fun getStreamKeys(trackSelections: List<ExoTrackSelection>): List<StreamKey> =
            child.getStreamKeys(trackSelections)

        override fun setUsesStreamPrerollFlags() = child.setUsesStreamPrerollFlags()

        override fun setEndPositionUs(endPositionUs: Long): Long = child.setEndPositionUs(endPositionUs)

        override fun selectTracks(selections: Array<out ExoTrackSelection?>, mayRetainStreamFlags: BooleanArray,
            streams: Array<SampleStream?>, streamResetFlags: BooleanArray, positionUs: Long): Long {
            if (exact == null && nativeConsumption == null) {
                return child.selectTracks(selections, mayRetainStreamFlags, streams, streamResetFlags, positionUs)
            }
            exact?.requireApplication(id, selections, this@NativeHlsMemberSource::receive)
            val native = Array(streams.size) { index ->
                val old = streams[index]
                if (old is NativeHlsObservedStream) old.child else old
            }
            val bufferedBefore = child.bufferedPositionUs
            val position = child.selectTracks(selections, mayRetainStreamFlags, native, streamResetFlags, positionUs)
            if (selections.any { it?.trackGroup?.type == C.TRACK_TYPE_VIDEO || it?.trackGroup?.type == C.TRACK_TYPE_AUDIO }) {
                loadingHeldForAssociation = false
            }
            val retained = streams.indices.mapNotNull { index ->
                val old = streams[index] as? NativeHlsObservedStream ?: return@mapNotNull null
                old.group.type.takeIf { old.child === native[index] && old.group === selections[index]?.trackGroup &&
                    !streamResetFlags[index] }
            }.toSet()
            val bufferedAfter = child.bufferedPositionUs
            val discardedBuffer = bufferedBefore > position && bufferedAfter in 0..position
            exact?.applied(id, native, selections, retained, discardedBuffer)
            nativeConsumption?.applied(id, discardedBuffer, retained, watched.map { it.group.type }.toSet())
            watched.filter { it.group.type !in retained }.forEach(NativeHlsObservedStream::detach)
            watched.clear()
            for (index in streams.indices) {
                val stream = native[index]
                val group = selections[index]?.trackGroup
                streams[index] = if (stream == null || group == null ||
                    (group.type != C.TRACK_TYPE_VIDEO && group.type != C.TRACK_TYPE_AUDIO)
                ) stream else {
                    val old = streams[index] as? NativeHlsObservedStream
                    val bound = old?.takeIf { it.child === stream && it.group === group } ?: NativeHlsObservedStream(stream, group)
                    watched.add(bound)
                    bound
                }
            }
            bindStreams()
            return position
        }

        override fun seekToUs(positionUs: Long): Long {
            watched.forEach(NativeHlsObservedStream::detach)
            exact?.resetSamples(id)
            nativeConsumption?.reset(id)
            return child.seekToUs(positionUs).also { bindStreams() }
        }

        override fun readDiscontinuity(): Long = child.readDiscontinuity().also {
            if (it != C.TIME_UNSET) {
                watched.forEach(NativeHlsObservedStream::detach)
                exact?.resetSamples(id)
                nativeConsumption?.reset(id)
                bindStreams()
            }
        }

        fun detachStreams() {
            watched.forEach(NativeHlsObservedStream::detach)
            watched.clear()
        }

        private fun bindStreams() {
            val master = currentMaster()
            val period = periods[child]
            watched.forEach { stream ->
                if (stream.receive != null) return@forEach
                val current = {
                    Thread.currentThread() === playbackThread && period != null && periods[child] === period &&
                        master != null && currentMaster() === master
                }
                if (nativeConsumption != null && receiveChunk != null) {
                    nativeConsumption.bind(stream, id, nativeMembers[stream.group].orEmpty().filterNotNull(),
                        tracker, current, receiveChunk)
                    return@forEach
                }
                stream.receive = exact?.receiveSamples(id, stream.group, { stream.videoColour }, current)
                if (receiveChunk != null) stream.receiveChunk = { chunk ->
                    exact?.segmentMember(id, stream.group, chunk.playlist)?.let { member ->
                        val segment = chunk.logicalSegment(tracker, member)
                        receiveChunk.invoke(chunk, segment)
                    }
                }
            }
        }

        override fun continueLoading(loadingInfo: LoadingInfo): Boolean =
            !loadingHeldForAssociation && child.continueLoading(loadingInfo)

        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
            child.prepare(object : MediaPeriod.Callback {
                override fun onPrepared(mediaPeriod: MediaPeriod) {
                    if (mediaPeriod !== child || !periods.containsKey(child)) return
                    register(child, id)
                    if (exact != null || nativeConsumption != null) {
                        receivedPathways = pathways()
                        receivedMaster = currentMaster()
                        receivedGroups = child.trackGroups
                    }
                    callback.onPrepared(this@ObservedPeriod)
                }

                override fun onContinueLoadingRequested(source: MediaPeriod) {
                    if (source !== child || !periods.containsKey(child)) return
                    if ((exact != null || nativeConsumption != null) && receivedGroups != null) {
                        val current = pathways()
                        val master = currentMaster()
                        val groups = child.trackGroups
                        val sameLayout = master === receivedMaster && groups === receivedGroups &&
                            current.size == receivedPathways.size &&
                            current.indices.all { current[it].group === receivedPathways[it].group }
                        if (!sameLayout || current != receivedPathways) {
                            if (sameLayout && logEvidence != null && exact != null) {
                                val changes = receivedPathways.zip(current).filter { (old, new) ->
                                    old != new && exact.usesGroup(id, new.group)
                                }.map { (old, new) ->
                                    "${old.id}@${old.playlist?.host} to ${new.id}@${new.playlist?.host}"
                                }.distinct()
                                if (changes.isNotEmpty()) logEvidence.invoke("appliedAssociationsChanged=$changes")
                            }
                            if (!sameLayout) {
                                register(child, id)
                                if (nativeConsumption != null) {
                                    watched.forEach(NativeHlsObservedStream::detach)
                                    nativeConsumption.reset(id)
                                    bindStreams()
                                }
                            }
                            receivedPathways = current
                            receivedMaster = master
                            receivedGroups = groups
                            loadingHeldForAssociation = associationChanged?.invoke(id, sameLayout) == true
                            if (loadingHeldForAssociation) logEvidence?.invoke("mediaLoadingHeldForAssociation=true")
                        }
                    }
                    callback.onContinueLoadingRequested(this@ObservedPeriod)
                }
            }, positionUs)
        }
    }
}
