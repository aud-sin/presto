package io.github.aud_sin.presto.tv.playback

import android.net.Uri
import android.os.SystemClock

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.StreamKey
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.hls.playlist.HlsRedundantGroup
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.trackselection.ExoTrackSelection.Definition
import androidx.media3.exoplayer.trackselection.MappingTrackSelector.MappedTrackInfo
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import io.github.aud_sin.presto.tv.playback.NativeHlsMemberAssociation.Received
import io.github.aud_sin.presto.tv.playback.setup.AutomaticSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.ExactMediaSelection
import io.github.aud_sin.presto.tv.playback.setup.PlaybackMediaPolicy
import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import java.util.concurrent.atomic.AtomicBoolean
import java.util.IdentityHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal enum class ExactSelectionFailure {
    STALE_CONTEXT, CONFLICTING_PARAMETERS, UNRESOLVED_MEMBER, UNREPRESENTABLE, NATIVE_APPLICATION,
}

internal data class ExactSelectionEvidence(
    val automatic: Boolean,
    val submittedVideo: List<Int> = emptyList(),
    val submittedAudio: Int? = null,
    val applied: Boolean = false,
    val mediaOpensBeforeFirstSelection: Long? = null,
    val mediaOpensAtFirstApplication: Long? = null,
    val videoAdaptiveFlags: List<Int> = emptyList(),
    val submittedVideoKeys: List<List<StreamKey>> = emptyList(),
    val submittedAudioKeys: List<StreamKey> = emptyList(),
    val restoredAudioMembers: Map<String, Int> = emptyMap(),
    val completeVideoCandidates: List<Int> = emptyList(),
    val nativeMixedMimeSupport: Int? = null,
    val adaptiveQualified: Boolean? = null,
    val effectiveVideo: Int? = null,
    val effectiveAudio: Int? = null,
    val failure: ExactSelectionFailure? = null,
    val effectiveVideoSample: EffectiveNativeSample? = null,
    val effectiveAudioSample: EffectiveNativeSample? = null,
)

internal data class EffectiveNativeSample(
    val index: Int,
    val key: StreamKey,
    val timeUs: Long,
    val receivedAtMs: Long,
    val declarations: List<Int>,
)

internal data class RuntimeSelection(
    val requested: PlaybackMediaPolicy,
    val revision: Long = 0,
    val previous: PlaybackMediaPolicy? = null,
    val available: Set<PlaybackMediaPolicy> = emptySet(),
    val applied: PlaybackMediaPolicy? = null,
    val recovery: Boolean = false,
    val revalidating: Boolean = false,
    val optionsRevision: Long = 0,
) {
    val keepPrevious get() = previous?.takeIf { recovery && it != requested && it in available }

    fun request(policy: PlaybackMediaPolicy, fromRevision: Long): RuntimeSelection? {
        if (revalidating || fromRevision != revision || policy == requested || policy !in available) return null
        return copy(requested = policy, revision = revision + 1, previous = requested, recovery = false)
    }
}

/** Resolves each confirmed policy through the actual child Period and the native selection factory. */
@OptIn(UnstableApi::class)
internal class NativeExactSelection(private val initial: ExactMediaSelection, private val sessionCurrent: () -> Boolean,
    private val mediaOpenCount: () -> Long, private val stalls: NativePlaybackStalls? = null,
    private val logEvidence: ((String) -> Unit)? = null) {
    private data class Member(val renderer: Int, val receipt: Received, val flags: Int) {
        val group get() = receipt.group
        val index get() = receipt.trackIndex
    }

    private class Selection(val request: ExactMediaSelection, val video: List<Member>, val audio: Member,
        val mixedMime: Int) {
        val period get() = audio.receipt.periodId
        fun members(group: TrackGroup) = when {
            group === video.first().group -> video
            group === audio.group -> listOf(audio)
            else -> emptyList()
        }
    }

    private val requests = (listOf(initial) + initial.alternatives()).distinctBy { it.policy }.associateBy { it.policy }
    private val policyIds = requests.keys.withIndex().associate { it.value to it.index }
    private val policyOptions = requests.mapValues { it.value.options() }
    private val runtime = MutableStateFlow(RuntimeSelection(initial.policy))
    val selection = runtime.asStateFlow()
    private val evidence = MutableStateFlow(ExactSelectionEvidence(initial.video == AutomaticSetupVideo))
    val state = evidence.asStateFlow()
    private val contextLost = AtomicBoolean()
    @Volatile private var submitted: Selection? = null
    private var applied: Selection? = null
    private var probeAssociation: (() -> Map<PlaybackMediaPolicy, Pair<Selection?, ExactSelectionFailure?>>)? = null
    private var adaptive: AdaptiveTrackSelection? = null
    private var loggedAdaptiveEstimate: Long? = null
    private var nextEpoch = 0L
    private val sampleEpochs = mutableMapOf<Int, Long>()
    private val logicalMembers = IdentityHashMap<HlsLogicalIdentity, Long>()
    private val currentMembers = mutableMapOf<Int, EffectiveMediaMember>()
    private val streamSelections = mutableMapOf<Int, List<Member>>()
    private val streamOrigins = mutableMapOf<Int, Map<String, Pair<Member, NativeHlsMemberOrigin>>>()
    private val samplesBeforeSwitch = mutableMapOf<Int, EffectiveMediaMember>()
    var receiveMember: ((Boolean, Long, EffectiveMediaMember?) -> Unit)? = null

    fun options(policy: PlaybackMediaPolicy) = policyOptions.getValue(policy)
    fun id(policy: PlaybackMediaPolicy) = policyIds.getValue(policy)

    fun confirm(policy: PlaybackMediaPolicy, fromRevision: Long): Boolean {
        if (!current()) return false
        while (true) {
            val previous = runtime.value
            val next = previous.request(policy, fromRevision) ?: return false
            if (runtime.compareAndSet(previous, next)) return true
        }
    }

    fun restoredAudioMembers(members: Map<String, Int>) {
        evidence.update { it.copy(restoredAudioMembers = members) }
    }

    fun usesGroup(id: MediaPeriodId, group: HlsRedundantGroup): Boolean = applied?.let { selection ->
        selection.period === id && (selection.audio.receipt.redundantGroup === group ||
            selection.video.any { it.receipt.redundantGroup === group })
    } == true

    inner class Selector(context: Context, private val source: NativeHlsMemberSource,
        private val meter: DefaultBandwidthMeter) : DefaultTrackSelector(context) {
        init {
            if (requests.values.any { it.video == AutomaticSetupVideo && it.videoIdentities.size > 1 }) {
                setParameters(parameters.buildUpon().setAllowVideoMixedMimeTypeAdaptiveness(true))
            }
        }

        fun reselect() = invalidate(parameters)

        fun revalidateAssociation(id: MediaPeriodId, sameLayout: Boolean): Boolean =
            this@NativeExactSelection.revalidateAssociation(id, sameLayout, ::reselect)

        fun submitConfirmation() {
            logEvidence?.invoke(
                "manualSelectionRevision=${runtime.value.revision} meterAtConfirmationBps=${meter.bitrateEstimate}")
            reselect()
        }

        override fun selectAllTracks(definitions: Array<Definition?>, mappedTrackInfo: MappedTrackInfo,
            rendererFormatSupports: Array<Array<IntArray>>, rendererMixedMimeTypeAdaptationSupports: IntArray,
            params: Parameters) {
            check(bandwidthMeter === meter)
            constrain(definitions, mappedTrackInfo, rendererFormatSupports, rendererMixedMimeTypeAdaptationSupports,
                params, source::receive, chooseAncillary = {
                    super.selectAllTracks(definitions, mappedTrackInfo, rendererFormatSupports,
                        rendererMixedMimeTypeAdaptationSupports, params)
                })
        }
    }

    /** A true result holds new child loads until native selection has proved a lawful application. */
    internal fun revalidateAssociation(id: MediaPeriodId, sameLayout: Boolean, reselect: () -> Unit): Boolean {
        val previous = applied?.takeIf { it.period === id } ?: return false
        val candidates = if (sameLayout && current()) probeAssociation?.invoke() else null
        val retained = candidates?.get(previous.request.policy)?.first?.let { sameMembers(previous, it) } == true
        if (retained) {
            val available = candidates.filterValues { it.first != null }.keys
            while (true) {
                val target = runtime.value
                if (target.requested in available) break
                val waiting = target.copy(available = available, revalidating = false, recovery = true)
                if (runtime.compareAndSet(target, waiting)) {
                    logEvidence?.invoke("associationAwaitingCurrentRequest revision=${target.revision}")
                    return false
                }
            }
        }
        runtime.update { it.copy(revalidating = true) }
        reselect()
        return !retained
    }

    /** The same resolver is used for the actual mapped Period and for offline selection checks. */
    internal fun constrain(definitions: Array<Definition?>, info: MappedTrackInfo, flags: Array<Array<IntArray>>,
        mixedMimeSupports: IntArray, params: DefaultTrackSelector.Parameters,
        receive: (TrackGroup, Int) -> NativeHlsMemberAssociation, chooseAncillary: () -> Unit = {}) {
        recordFirstSelectionEntry()
        val (av, selected) = resolve(info, flags, mixedMimeSupports, params, receive)
        constrain(definitions, av, selected)
        // Media3 uses the selected audio language when choosing applicable forced text tracks.
        chooseAncillary()
        probeAssociation = {
            if (applied?.period !== selected.period) emptyMap()
            else resolveCandidates(info, flags, mixedMimeSupports, params, av, receive)
        }
    }

    private fun recordFirstSelectionEntry() {
        val initial = evidence.value
        if (initial.mediaOpensBeforeFirstSelection == null) {
            evidence.value = initial.copy(mediaOpensBeforeFirstSelection = mediaOpenCount())
        }
    }

    @Suppress("DEPRECATION") // Legacy overrides still take effect in Media3 1.11.1.
    private fun resolve(info: MappedTrackInfo, rendererFormatSupports: Array<Array<IntArray>>,
        rendererMixedMimeTypeAdaptationSupports: IntArray, params: DefaultTrackSelector.Parameters,
        receive: (TrackGroup, Int) -> NativeHlsMemberAssociation): Pair<List<Int>, Selection> {
        if (!current()) reject(ExactSelectionFailure.STALE_CONTEXT)
        val av = avRenderers(info)
        if (params.disabledTrackTypes.any { it.isAv() } || params.overrides.keys.any { it.type.isAv() } ||
            av.any { params.getRendererDisabled(it) || params.hasSelectionOverride(it, info.getTrackGroups(it)) }
        ) reject(ExactSelectionFailure.CONFLICTING_PARAMETERS)

        val resolved = resolveCandidates(info, rendererFormatSupports, rendererMixedMimeTypeAdaptationSupports, params, av, receive)
        val available = resolved.filterValues { it.first != null }.keys
        while (true) {
            val target = runtime.value
            val (selected, failure) = resolved.getValue(target.requested)
            // Leave a still lawful native selection in use while the new request is unresolved.
            val retained = applied?.takeIf { selected == null }?.let { previous ->
                resolved.getValue(previous.request.policy).first?.takeIf { sameMembers(previous, it) }
            }
            val next = target.copy(available = available, revalidating = false, recovery = retained != null)
            if (!runtime.compareAndSet(target, next)) continue
            return av to (selected ?: retained ?: reject(checkNotNull(failure)))
        }
    }

    private fun avRenderers(info: MappedTrackInfo) = (0 until info.rendererCount).filter { info.getRendererType(it).isAv() }

    private fun resolveCandidates(info: MappedTrackInfo, rendererFormatSupports: Array<Array<IntArray>>,
        rendererMixedMimeTypeAdaptationSupports: IntArray, params: DefaultTrackSelector.Parameters, av: List<Int>,
        receive: (TrackGroup, Int) -> NativeHlsMemberAssociation): Map<PlaybackMediaPolicy, Pair<Selection?, ExactSelectionFailure?>> {
        var unresolvedVideo = false
        val members = buildList {
            for (renderer in av) {
                val groups = info.getTrackGroups(renderer)
                val type = info.getRendererType(renderer)
                for (groupIndex in 0 until groups.length) {
                    val group = groups[groupIndex]
                    if (group.type != type) continue
                    for (index in 0 until group.length) {
                        val flags = rendererFormatSupports[renderer][groupIndex][index]
                        val format = group.getFormat(index)
                        if (!eligible(format, flags)) continue
                        val received = receive(group, index) as? Received
                        if (received == null) {
                            if (type == C.TRACK_TYPE_VIDEO) unresolvedVideo = true
                            continue
                        }
                        if (received.material !== initial.material) reject(ExactSelectionFailure.STALE_CONTEXT)
                        add(Member(renderer, received, flags))
                    }
                }
            }
        }
        return requests.mapValues { (_, request) ->
            resolveRequest(request, members, unresolvedVideo, rendererMixedMimeTypeAdaptationSupports, params)
        }
    }

    private fun resolveRequest(request: ExactMediaSelection, members: List<Member>, unresolvedVideo: Boolean,
        mixedMimeSupports: IntArray, params: DefaultTrackSelector.Parameters): Pair<Selection?, ExactSelectionFailure?> {
        val automatic = request.video == AutomaticSetupVideo
        if (automatic && unresolvedVideo) return null to ExactSelectionFailure.UNRESOLVED_MEMBER
        val matchingAudio = members.filter { it.group.type == C.TRACK_TYPE_AUDIO && it.receipt.identity === request.audio.identity }
        val candidates = matchingAudio.mapNotNull { audio ->
            val matchingVideo = members.filter { video ->
                video.group.type == C.TRACK_TYPE_VIDEO && video.receipt.periodId === audio.receipt.periodId &&
                    compatible(request, video.receipt, audio.receipt)
            }
            if (matchingVideo.groupBy { it.receipt.identity }.let { matches ->
                    matches.keys != request.videoIdentities || matches.values.any { it.size != 1 }
                }
            ) return@mapNotNull null
            val first = matchingVideo.first()
            if (matchingVideo.any { it.group !== first.group || it.renderer != first.renderer }) return@mapNotNull null
            val mixedMime = mixedMimeSupports[first.renderer]
            val supportsAdaptation = canAdapt(first.group, matchingVideo.map { it.index to it.flags }, mixedMime, params)
            if (!supportsAdaptation) return@mapNotNull null
            Selection(request, matchingVideo, audio, mixedMime)
        }
        val selected = candidates.singleOrNull()
        return selected to when {
            selected != null -> null
            matchingAudio.isEmpty() -> ExactSelectionFailure.UNRESOLVED_MEMBER
            else -> ExactSelectionFailure.UNREPRESENTABLE
        }
    }

    private fun constrain(definitions: Array<Definition?>, av: List<Int>, selected: Selection) {
        if (!current()) reject(ExactSelectionFailure.STALE_CONTEXT)
        val previous = applied?.takeIf { it.period === selected.period }
        val same = previous?.let { sameMembers(it, selected) } == true
        if (previous != null && !same && sameNativeDefinitions(previous, selected)) {
            // Media3 can skip applying equal TrackSelections even when their provenance changed.
            reject(ExactSelectionFailure.NATIVE_APPLICATION)
        }
        av.forEach { definitions[it] = null }
        val first = selected.video.first()
        val videoIndices = selected.video.map { it.index }
        definitions[first.renderer] = Definition(first.group, *videoIndices.toIntArray())
        definitions[selected.audio.renderer] = Definition(selected.audio.group, selected.audio.index)
        evidence.update { previous ->
            when {
                contextLost.get() -> previous.stale()
                else -> previous.copy(automatic = selected.request.video == AutomaticSetupVideo,
                    submittedVideo = videoIndices, submittedAudio = selected.audio.index,
                    videoAdaptiveFlags = selected.video.map { RendererCapabilities.getAdaptiveSupport(it.flags) },
                    submittedVideoKeys = selected.video.map { member -> member.receipt.origins.map { it.key } },
                    submittedAudioKeys = selected.audio.receipt.origins.map { it.key },
                    completeVideoCandidates = videoIndices,
                    nativeMixedMimeSupport = selected.mixedMime,
                    adaptiveQualified = selected.video.size > 1,
                    applied = same, failure = null)
            }
        }
        if (contextLost.get()) reject(ExactSelectionFailure.STALE_CONTEXT)
        submitted = selected
        if (same) {
            applied = selected
            runtime.update { it.copy(applied = selected.request.policy) }
        }
    }

    fun requireApplication(id: MediaPeriodId, selections: Array<out ExoTrackSelection?>,
        receive: (TrackGroup, Int) -> NativeHlsMemberAssociation) {
        if (selections.none { it?.trackGroup?.type?.isAv() == true }) {
            if (submitted?.period === id) reject(ExactSelectionFailure.NATIVE_APPLICATION)
            return
        }
        if (!current()) reject(ExactSelectionFailure.STALE_CONTEXT)
        val expected = submitted?.takeIf { it.period === id } ?: reject(ExactSelectionFailure.STALE_CONTEXT)
        if (!matches(selections, expected.video) || !matches(selections, listOf(expected.audio))) {
            reject(ExactSelectionFailure.NATIVE_APPLICATION)
        }
        if (expected.video.size > 1 && selections[expected.video.first().renderer] !is AdaptiveTrackSelection) {
            reject(ExactSelectionFailure.NATIVE_APPLICATION)
        }
        fun ensureMember(member: Member): Received {
            val current = receive(member.group, member.index) as? Received
            if (current?.identity !== member.receipt.identity || current.periodId !== id || current.master !== member.receipt.master ||
                current.redundantGroup !== member.receipt.redundantGroup ||
                current.origins.map { it.key } != member.receipt.origins.map { it.key }
            ) reject(ExactSelectionFailure.STALE_CONTEXT)
            return current
        }
        val audio = ensureMember(expected.audio)
        if (expected.video.any { !compatible(expected.request, ensureMember(it), audio) }) {
            reject(ExactSelectionFailure.STALE_CONTEXT)
        }
    }

    fun applied(id: MediaPeriodId, streams: Array<out SampleStream?>,
        selections: Array<out ExoTrackSelection?>? = null, retained: Set<Int> = emptySet(),
        discardedBuffer: Boolean = false) {
        val expected = submitted?.takeIf { it.period === id } ?: return
        val previous = evidence.value
        if (!current()) reject(ExactSelectionFailure.STALE_CONTEXT)
        if (streams[expected.video.first().renderer] == null || streams[expected.audio.renderer] == null) {
            reject(ExactSelectionFailure.NATIVE_APPLICATION)
        }
        val opens = previous.mediaOpensAtFirstApplication ?: mediaOpenCount()
        val previousPolicy = applied?.request?.policy
        val manual = previousPolicy != null && previousPolicy != expected.request.policy
        if (discardedBuffer && manual) {
            stalls?.selectionReset(id, setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO) - retained)
        }
        for (members in listOf(expected.video, listOf(expected.audio))) {
            val type = members.first().group.type
            if (type !in retained) {
                val prior = currentMembers[type] ?: samplesBeforeSwitch[type]
                invalidateSamples(type)
                if (manual && prior != null) samplesBeforeSwitch[type] = prior
            }
            // Retained HLS queues can still consume samples from members of their old set.
            bindMembers(type, (streamSelections[type].orEmpty() + members).distinctBy { it.index })
        }
        applied = expected
        val nativeAdaptive = selections?.get(expected.video.first().renderer) as? AdaptiveTrackSelection
        if (adaptive !== nativeAdaptive) loggedAdaptiveEstimate = null
        adaptive = nativeAdaptive
        runtime.update { it.copy(applied = expected.request.policy) }
        evidence.update { it.copy(applied = true, mediaOpensAtFirstApplication = opens) }
        if (logEvidence != null && selections != null) logEvidence.invoke(
            "nativeAppliedVideoBps=${expected.video.map { it.group.getFormat(it.index).bitrate }} " +
                "nativeAdaptive=${nativeAdaptive != null} nativeAppliedAudio=${expected.audio.index}")
    }

    /** Create an observation for the currently applied renderer stream and selection epoch. */
    fun receiveSamples(id: MediaPeriodId, group: TrackGroup, videoColour: () -> VideoColourEvidence? = { null },
        nativeCurrent: () -> Boolean): ((Uri?, Long?) -> Unit)? {
        val expected = applied?.takeIf { it.period === id } ?: return null
        if (expected.members(group).isEmpty()) return null
        val video = group.type == C.TRACK_TYPE_VIDEO
        val epoch = ++nextEpoch
        sampleEpochs[group.type] = epoch
        return receive@{ playlist, timeUs ->
            val previous = evidence.value
            if (sampleEpochs[group.type] != epoch || applied?.period !== id) return@receive
            if (!nativeCurrent()) {
                invalidateSamples()
                applied = null
                runtime.update { it.copy(applied = null, available = emptySet(), recovery = false) }
                evidence.update { it.stale() }
                return@receive
            }
            if (video) logNativeAbr()
            val candidate = streamOrigins[group.type]?.get(playlist?.toString())?.takeIf { it.first.group === group }
            if (candidate != null && timeUs != null) stalls?.consumed(id, group.type)
            val observed = if (video) previous.effectiveVideoSample else previous.effectiveAudioSample
            val sameOrigin = candidate?.first?.index == observed?.index && candidate?.second?.key == observed?.key
            if (sameOrigin) {
                val member = currentMembers[group.type]
                if (video && member?.epoch == epoch && member.consumedVideoColour != videoColour() && current()) {
                    val updated = member.copy(consumedVideoColour = videoColour(), detailsAtMs = SystemClock.elapsedRealtime())
                    currentMembers[group.type] = updated
                    receiveMember?.invoke(true, epoch, updated)
                }
                return@receive
            }
            if (!current()) {
                invalidateSamples()
                evidence.update { it.stale() }
                return@receive
            }
            val sample = if (candidate != null && timeUs != null) {
                val receipt = candidate.second
                val rows = if (video) initial.material.declarations.variants.filter { it.uri in receipt.declarations }.map { it.ordinal }
                    else initial.material.declarations.audio.filter { it.uri in receipt.declarations }.map { it.ordinal }
                EffectiveNativeSample(candidate.first.index, receipt.key, timeUs, SystemClock.elapsedRealtime(), rows)
            } else null
            val next = if (video) previous.copy(effectiveVideo = sample?.index, effectiveVideoSample = sample)
                else previous.copy(effectiveAudio = sample?.index, effectiveAudioSample = sample)
            if (evidence.compareAndSet(previous, next)) {
                val member = if (sample != null && candidate != null) {
                    val identity = logicalMembers.getOrPut(candidate.first.receipt.identity) { logicalMembers.size.toLong() + 1 }
                    val audio = initial.material.declarations.audio.singleOrNull { !video && it.ordinal == sample.declarations.singleOrNull() }
                    val predecessor = samplesBeforeSwitch.remove(group.type)
                    val nativeQuality = candidate.first.group.getFormat(candidate.first.index).takeIf { video &&
                        it.width > 0 && it.height > 0 }?.let { VideoQuality(it.width, it.height) }
                    val member = EffectiveMediaMember(video, epoch, identity, sample.key.streamIndex, sample.receivedAtMs,
                        audio?.ordinal, null, null, audio?.name?.value.safeTrackName(), audio?.language?.value.safeTrackName(),
                        previousRendition = predecessor?.rendition, nativeVideoQuality = nativeQuality,
                        consumedVideoColour = videoColour().takeIf { video })
                    if (video) qualifyVariant(member, sample, sample.receivedAtMs) else member
                } else null
                if (member != null) currentMembers[group.type] = member else currentMembers.remove(group.type)
                receiveMember?.invoke(video, epoch, member)
                if (!video && next.effectiveVideoSample != null) refreshVariant(next.effectiveVideoSample)
            }
        }
    }

    fun resetSamples(id: MediaPeriodId) {
        val current = applied?.takeIf { it.period === id } ?: return
        invalidateSamples()
        stalls?.clearSelectionReset(id)
        bindMembers(C.TRACK_TYPE_VIDEO, current.video)
        bindMembers(C.TRACK_TYPE_AUDIO, listOf(current.audio))
    }

    fun releasing(id: MediaPeriodId) {
        if (submitted?.period !== id) return
        submitted = null
        probeAssociation = null
        stalls?.clearSelectionReset(id)
        applied = null
        adaptive = null
        runtime.update { it.copy(available = emptySet(), applied = null, recovery = false) }
        invalidateSamples()
        evidence.update { it.copy(applied = false).withoutSamples() }
    }

    fun segmentMember(id: MediaPeriodId, group: TrackGroup, playlist: Uri): EffectiveMediaMember? {
        if (applied?.period !== id) return null
        val member = currentMembers[group.type] ?: return null
        val origin = streamOrigins[group.type]?.get(playlist.toString()) ?: return null
        return member.takeIf { sampleEpochs[group.type] == member.epoch &&
            origin.first.group === group && origin.second.key.streamIndex == member.origin }
    }

    private fun bindMembers(type: Int, members: List<Member>) {
        streamSelections[type] = members
        streamOrigins[type] = members.flatMap { member ->
            member.receipt.origins.mapNotNull { origin ->
                origin.reference.effectiveUri?.toString()?.let { it to (member to origin) }
            }
        }.groupBy({ it.first }, { it.second }).mapNotNull { (uri, origins) ->
            origins.singleOrNull()?.let { uri to it }
        }.toMap()
    }

    private fun invalidateSamples(type: Int) {
        sampleEpochs.remove(type)
        streamSelections.remove(type)
        streamOrigins.remove(type)
        currentMembers.remove(type)
        samplesBeforeSwitch.remove(type)
        val boundary = ++nextEpoch
        val video = type == C.TRACK_TYPE_VIDEO
        evidence.update {
            if (video) it.copy(effectiveVideo = null, effectiveVideoSample = null)
            else it.copy(effectiveAudio = null, effectiveAudioSample = null)
        }
        receiveMember?.invoke(video, boundary, null)
    }

    private fun invalidateSamples() {
        invalidateSamples(C.TRACK_TYPE_VIDEO)
        invalidateSamples(C.TRACK_TYPE_AUDIO)
    }

    private fun logNativeAbr() {
        val log = logEvidence ?: return
        val estimate = adaptive?.latestBitrateEstimate?.takeIf { it > 0 && it != loggedAdaptiveEstimate } ?: return
        loggedAdaptiveEstimate = estimate
        log("nativeAbrEstimateBps=$estimate nativeAbrMembers=${adaptive?.length()}")
    }

    private fun qualifyVariant(member: EffectiveMediaMember, sample: EffectiveNativeSample, atMs: Long): EffectiveMediaMember {
        val declarations = initial.material.declarations
        val variants = declarations.variants.filter { it.ordinal in sample.declarations }
        return member.withVideoDeclaration(declarations, variants, currentMembers[C.TRACK_TYPE_AUDIO]?.declaration, atMs)
    }

    private fun refreshVariant(sample: EffectiveNativeSample) {
        val previous = currentMembers[C.TRACK_TYPE_VIDEO] ?: return
        val next = qualifyVariant(previous, sample, previous.detailsAtMs)
        if (previous == next) return
        val received = next.copy(detailsAtMs = SystemClock.elapsedRealtime())
        currentMembers[C.TRACK_TYPE_VIDEO] = received
        receiveMember?.invoke(true, received.epoch, received)
    }

    private fun current(): Boolean {
        if (!contextLost.get() && (!initial.isCurrent() || !sessionCurrent())) contextLost.set(true)
        return !contextLost.get()
    }

    private fun ExactSelectionEvidence.stale() = copy(applied = false,
        failure = ExactSelectionFailure.STALE_CONTEXT).withoutSamples()

    private fun ExactSelectionEvidence.withoutSamples() = copy(effectiveVideo = null, effectiveAudio = null,
        effectiveVideoSample = null, effectiveAudioSample = null)

    private fun compatible(request: ExactMediaSelection, video: Received, audio: Received): Boolean {
        val currentVideo = video.origins.singleOrNull {
            it.reference.effectiveUri.toString() == video.playlist.toString()
        } ?: return false
        val currentAudio = audio.origins.singleOrNull {
            it.reference.effectiveUri.toString() == audio.playlist.toString()
        } ?: return false
        return request.supports(video.identity, video.origins.map { it.declarations }, audio.origins.map { it.reference },
            currentVideo.declarations, currentAudio.reference, audio.redundantGroup.currentPathwayId)
    }

    private fun reject(reason: ExactSelectionFailure): Nothing {
        if (submitted != null) invalidateSamples()
        submitted = null
        probeAssociation = null
        applied = null
        adaptive = null
        runtime.update { it.copy(available = emptySet(), applied = null, recovery = false) }
        evidence.update {
            if (contextLost.get()) it.stale()
            else it.copy(applied = false, failure = reason).withoutSamples()
        }
        throw ExoPlaybackException.createForUnexpected(IllegalStateException("Exact selection failed: ${reason.name}."),
            PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK)
    }

    private fun sameMembers(first: Selection, second: Selection) = first.period === second.period &&
        sameMember(first.audio, second.audio) && first.video.size == second.video.size &&
        first.video.zip(second.video).all { (old, new) -> sameMember(old, new) }

    private fun sameMember(first: Member, second: Member) = first.renderer == second.renderer &&
        first.group === second.group && first.index == second.index &&
        first.receipt.identity === second.receipt.identity && first.receipt.master === second.receipt.master &&
        first.receipt.redundantGroup === second.receipt.redundantGroup &&
        first.receipt.origins.map { it.key } == second.receipt.origins.map { it.key }

    private fun sameNativeDefinitions(previous: Selection, next: Selection): Boolean {
        fun equivalent(first: Member, second: Member) =
            first.renderer == second.renderer && first.group == second.group
        return equivalent(previous.audio, next.audio) && previous.audio.index == next.audio.index &&
            equivalent(previous.video.first(), next.video.first()) &&
            previous.video.map { it.index }.toSet() == next.video.map { it.index }.toSet()
    }

    private fun matches(selections: Array<out ExoTrackSelection?>, members: List<Member>): Boolean {
        val first = members.first()
        val selection = selections[first.renderer] ?: return false
        return selection.trackGroup === first.group && selection.length() == members.size &&
            selections.count { it?.trackGroup?.type == first.group.type } == 1 &&
            (0 until selection.length()).map(selection::getIndexInTrackGroup).toSet() == members.map { it.index }.toSet()
    }
}

private fun Int.isAv() = this == C.TRACK_TYPE_AUDIO || this == C.TRACK_TYPE_VIDEO

@OptIn(UnstableApi::class)
private fun eligible(format: Format, flags: Int): Boolean =
    format.roleFlags and C.ROLE_FLAG_TRICK_PLAY == 0 &&
        RendererCapabilities.getFormatSupport(flags) == C.FORMAT_HANDLED &&
        (format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION ||
            RendererCapabilities.getDecoderSupport(flags) != RendererCapabilities.DECODER_SUPPORT_FALLBACK_MIMETYPE)

@OptIn(UnstableApi::class)
internal fun canAdapt(group: TrackGroup, indicesAndFlags: List<Pair<Int, Int>>, mixedMimeSupport: Int,
    params: DefaultTrackSelector.Parameters): Boolean {
    if (indicesAndFlags.size == 1) return true
    val required = if (params.allowVideoNonSeamlessAdaptiveness) RendererCapabilities.ADAPTIVE_NOT_SEAMLESS
        else RendererCapabilities.ADAPTIVE_SEAMLESS
    if (indicesAndFlags.any { RendererCapabilities.getAdaptiveSupport(it.second) < required }) return false
    val mixedMime = indicesAndFlags.map { group.getFormat(it.first).sampleMimeType }.distinct().size > 1
    if (mixedMime && (!params.allowVideoMixedMimeTypeAdaptiveness || mixedMimeSupport < required)) return false
    return params.allowVideoMixedDecoderSupportAdaptiveness || indicesAndFlags.map {
        RendererCapabilities.getDecoderSupport(it.second) to RendererCapabilities.getHardwareAccelerationSupport(it.second)
    }.distinct().size == 1
}
