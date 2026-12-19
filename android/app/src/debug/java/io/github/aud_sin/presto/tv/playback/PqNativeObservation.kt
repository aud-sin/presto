package io.github.aud_sin.presto.tv.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.ExoTrackSelection.Definition
import androidx.media3.exoplayer.trackselection.MappingTrackSelector.MappedTrackInfo
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import java.util.concurrent.atomic.AtomicReference

/** All Period and selector observations are synchronous on the single playback worker. */
@OptIn(UnstableApi::class)
internal class PqNativeObservation(
    override val observeMixedMaster: Boolean = false,
    private val emit: (String) -> Unit,
) : NativePlaybackObservation, NativeHlsPeriodObservation {
    private data class Registered(val id: MediaPeriodId, val groups: TrackGroupArray)
    private data class Witness(val id: MediaPeriodId, val group: TrackGroup, val index: Int)
    private var registration: Registered? = null
    private var witness: Witness? = null
    private var beforeRelease = false
    private var first = true
    private val selection = AtomicReference<Boolean>()
    private val revocation = AtomicReference<Boolean>()
    private var player: ExoPlayer? = null
    private var transport: PlaybackSessionTransport? = null
    lateinit var attempt: NativePlaybackAttempt

    override val memberPeriods get() = this
    val selectionObserved get() = selection.get()
    val releaseObserved get() = revocation.get()

    override fun constructed(player: ExoPlayer, presentation: Player, builderMeter: DefaultBandwidthMeter,
        transport: PlaybackSessionTransport) {
        this.player = player
        this.transport = transport
    }

    override fun releasing() = Unit

    override fun released(released: Boolean, presentationDetached: Boolean) {
        player = null
        transport = null
    }

    fun removeMedia() { checkNotNull(player).clearMediaItems() }

    override fun prepared(id: MediaPeriodId, groups: TrackGroupArray) {
        registration = Registered(id, groups)
        emit("periodPrepared registeredGroups=${groups.length}")
        if (observeMixedMaster) {
            val transfers = transport?.evidence?.snapshot()?.transfers.orEmpty()
            emit("preparedBoundary transfersByRole=${transfers.groupingBy { it.role }.eachCount()} " +
                "mediaTimelineBytes=${transfers.filter { it.mediaTimeMs != null }.sumOf { it.effectiveBytes }}")
        }
    }

    override fun trackSelector(context: Context) = object : DefaultTrackSelector(context) {
        override fun selectAllTracks(definitions: Array<Definition?>, mappedTrackInfo: MappedTrackInfo,
            rendererFormatSupports: Array<Array<IntArray>>, rendererMixedMimeTypeAdaptationSupports: IntArray,
            params: Parameters) {
            val initial = first
            if (initial) {
                first = false
                if (observeMixedMaster) emit("firstSelectAllTracksEntry registered=${registration != null}")
            }
            val result = if (initial) runCatching { inspect(mappedTrackInfo) }.getOrElse {
                emit("selectorInspectionFailed type=${it.javaClass.simpleName}")
                false
            } else null
            super.selectAllTracks(definitions, mappedTrackInfo, rendererFormatSupports, rendererMixedMimeTypeAdaptationSupports, params)
            if (result != null) {
                if (observeMixedMaster) emit("nativeDefault selected=${definitions.filterNotNull().joinToString { definition ->
                    "${definition.group.type}:${definition.tracks.joinToString("/") { definition.group.getFormat(it).sampleMimeType.orEmpty() }}"
                }}")
                selection.set(result)
            }
        }
    }

    private fun inspect(info: MappedTrackInfo): Boolean {
        val registered = registration
        val mapped = (0 until info.rendererCount).flatMap { renderer ->
            val groups = info.getTrackGroups(renderer)
            (0 until groups.length).map(groups::get)
        }.filter { it.type == C.TRACK_TYPE_AUDIO || it.type == C.TRACK_TYPE_VIDEO }
        val sameGroups = registered != null && mapped.isNotEmpty() && mapped.all { group ->
            (0 until registered.groups.length).any { registered.groups[it] === group }
        }
        val results = mapped.flatMap { group ->
            (0 until group.length).mapNotNull { index ->
                attempt.receiveNativeMember(group, index) as? NativeHlsMemberAssociation.Received
            }
        }
        if (observeMixedMaster) return inspectLive(registered, mapped, sameGroups, results)
        val video = results.filter { it.group.type == C.TRACK_TYPE_VIDEO }.sortedBy { it.trackIndex }
        val audio = results.filter { it.group.type == C.TRACK_TYPE_AUDIO }.singleOrNull()
        val typed = sameGroups && mapped.sumOf { it.length } == 3 &&
            results.all { it.periodId === registered?.id && it.origins.size == 1 } &&
            video.size == 2 && audio != null && video[0].group === video[1].group &&
            video.map { it.origins.single().key.groupIndex to it.origins.single().key.streamIndex }.toSet() ==
            setOf(0 to 0, 0 to 1) && audio.origins.single().key.let { it.groupIndex == 1 && it.streamIndex == 0 }
        val distinctEqual = typed && video[0].group.getFormat(video[0].trackIndex) == video[1].group.getFormat(video[1].trackIndex) &&
            video[0].identity !== video[1].identity && video[0].playlist != video[1].playlist
        val linked = typed && results.all { member ->
            val origin = member.origins.single()
            val expected = if (origin.key.groupIndex == 1) "audio/index.m3u8"
                else listOf("pattern/index.m3u8", "alternate/index.m3u8")[origin.key.streamIndex]
            val manifest = member.material.declarations
            val identity = if (origin.key.groupIndex == 1) {
                manifest.audio.singleOrNull { it.uri === origin.reference }?.let(manifest::logicalAudioFor)?.identity
            } else {
                manifest.variants.singleOrNull { it.uri === origin.reference }?.let(manifest::logicalVideoFor)?.identity
            }
            val matches = origin.reference.raw == expected && origin.reference.effectiveUri.toString() == member.playlist.toString() &&
                identity === member.identity
            if (matches) emit("member track=${member.trackIndex} key=${origin.key.groupIndex}/${origin.key.streamIndex} " +
                "declaration=$expected originalIdentityLinked=true")
            matches
        }
        val complete = distinctEqual && linked
        if (complete) witness = video[0].let { Witness(it.periodId, it.group, it.trackIndex) }
        emit("firstSelector sameRegisteredPeriod=$sameGroups completeTypedKeys=$typed linkedResources=$linked " +
            "equalVideoFormatsDistinctIdentities=$distinctEqual audioMembers=${if (audio == null) 0 else 1} " +
            "videoIndices=${video.map { it.trackIndex }}")
        return complete
    }

    private fun inspectLive(registered: Registered?, mapped: List<TrackGroup>, sameGroups: Boolean,
        results: List<NativeHlsMemberAssociation.Received>): Boolean {
        val members = results.filter { sameGroups && it.periodId === registered?.id }
        val video = members.filter { it.group.type == C.TRACK_TYPE_VIDEO }
        val audio = members.filter { it.group.type == C.TRACK_TYPE_AUDIO }
        val equalPair = video.groupBy { it.group to it.group.getFormat(it.trackIndex) }.values.firstNotNullOfOrNull { matches ->
            val first = matches.first()
            matches.firstOrNull { it.group === first.group && it.identity !== first.identity &&
                it.playlist != first.playlist }?.let { first to it }
        }
        val examples = listOfNotNull(equalPair?.first ?: video.firstOrNull(), equalPair?.second, audio.firstOrNull())
        examples.forEach { member ->
            val keys = member.origins.joinToString(",") { "${it.key.periodIndex}/${it.key.groupIndex}/${it.key.streamIndex}" }
            emit("liveMember childGroup=${(0 until registered!!.groups.length).first { registered.groups[it] === member.group }} " +
                "track=${member.trackIndex} type=${member.group.type} mime=${member.group.getFormat(member.trackIndex).sampleMimeType} " +
                "keys=$keys originalDeclarations=${member.origins.sumOf { it.declarations.size }} " +
                "selectedHost=${member.playlist.host}")
        }
        val example = video.firstOrNull() ?: audio.firstOrNull()
        witness = example?.let { Witness(it.periodId, it.group, it.trackIndex) }
        emit("liveSelector sameRegisteredPeriod=$sameGroups mappedTracks=${mapped.sumOf { it.length }} " +
            "mappedVideo=${mapped.filter { it.type == C.TRACK_TYPE_VIDEO }.sumOf { it.length }} " +
            "mappedAudio=${mapped.filter { it.type == C.TRACK_TYPE_AUDIO }.sumOf { it.length }} " +
            "receivedVideo=${video.size} receivedIndependentAudio=${audio.size} equalVideoFormatsDistinctIdentities=${equalPair != null} " +
            "steeringDeclared=${example?.master?.contentSteeringInfo != null}")
        return witness != null
    }

    override fun releasing(id: MediaPeriodId) {
        val previous = witness?.takeIf { it.id === id } ?: return
        beforeRelease = attempt.receiveNativeMember(previous.group, previous.index) is NativeHlsMemberAssociation.Received
    }

    override fun released(id: MediaPeriodId, sameLiveContext: Boolean) {
        val previous = witness?.takeIf { it.id === id } ?: return
        val removed = attempt.receiveNativeMember(previous.group, previous.index) == NativeHlsMemberAssociation.Unresolved
        emit("periodReleased beforeRelease=$beforeRelease sameLiveContext=$sameLiveContext revoked=$removed")
        revocation.set(beforeRelease && sameLiveContext && removed)
        witness = null
        registration = null
    }
}
