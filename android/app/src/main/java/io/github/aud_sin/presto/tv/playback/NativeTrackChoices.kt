package io.github.aud_sin.presto.tv.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import io.github.aud_sin.presto.tv.measurement.HlsManifest
import io.github.aud_sin.presto.tv.measurement.HlsResolution
import io.github.aud_sin.presto.tv.playback.setup.At2Format
import io.github.aud_sin.presto.tv.playback.setup.AutomaticSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.ExactSetupAudio
import io.github.aud_sin.presto.tv.playback.setup.FixedSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.PlaybackMediaPolicy
import io.github.aud_sin.presto.tv.playback.setup.SetupAudioOption
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoOption
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRequest
import io.github.aud_sin.presto.tv.playback.history.ReportSource
import java.math.BigDecimal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal fun preferredOriginalAudioLanguage(manifest: HlsManifest): String? {
    val original = manifest.audio.filter { it.declaresOriginal && !it.declaresAudioDescription }
    return original.map { it.language.value }.distinct().singleOrNull()
}

internal class NativeOverrideCompatibility(manifest: HlsManifest) {
    private val videoGroups = manifest.logicalVideos.mapNotNull { video ->
        video.identity?.let { it to video.declarations.mapNotNull { row -> row.audioGroup.value }.toSet() }
    }.toMap()
    private val audioGroups = manifest.logicalAudio.mapNotNull { audio ->
        audio.identity?.let { it to audio.declarations.mapNotNull { row -> row.group.value }.toSet() }
    }.toMap()

    fun allows(policy: PlaybackMediaPolicy): Boolean {
        val video = policy.video as? FixedSetupVideo ?: return true
        val audio = policy.audio ?: return true
        val videoDeclarations = videoGroups[video.identity] ?: return true
        val audioDeclarations = audioGroups[audio.identity] ?: return true
        return audioDeclarations.any(videoDeclarations::contains)
    }
}

/** Explicit controls use the supported groups reported by the same native Player. */
@OptIn(UnstableApi::class)
internal class NativeTrackChoices(
    private val player: Player,
    private val source: NativeHlsMemberSource,
    material: SetupMaterialEvidence,
    initial: PlaybackMediaPolicy,
    private val logEvidence: ((String) -> Unit)?,
) : Player.Listener {
    private data class Location(val group: TrackGroup, val index: Int) {
        val format get() = group.getFormat(index)
        fun override() = TrackSelectionOverride(group, index)
        fun selectedIn(tracks: Tracks) = tracks.groups.any { it.mediaTrackGroup == group && it.isTrackSelected(index) }
    }

    private data class MappedTrack(val location: Location, val declaredIdentity: HlsLogicalIdentity?)

    private val runtime = MutableStateFlow(RuntimeSelection(PlaybackMediaPolicy.NativeDefault))
    val selection = runtime.asStateFlow()
    private val compatibility = NativeOverrideCompatibility(material.declarations)
    private val declarations = material.declarations
    private var initialRequest = initial.takeUnless { it == PlaybackMediaPolicy.NativeDefault }
    private val localIdentities = mutableMapOf<Location, HlsLogicalIdentity>()
    private val keys = mutableMapOf<PlaybackMediaPolicy, Int>()
    private var videos = emptyMap<FixedSetupVideo, Location>()
    private var audios = emptyMap<ExactSetupAudio, Location>()
    private var videoOptions = emptyMap<FixedSetupVideo, SetupVideoOption>()
    private var audioOptions = emptyMap<ExactSetupAudio, SetupAudioOption>()
    private val videoOptionsByAudio = mutableMapOf<ExactSetupAudio?, List<SetupVideoOption>>()
    private val audioOptionsByVideo = mutableMapOf<SetupVideoRequest, List<SetupAudioOption>>()
    private var mapped = Tracks.EMPTY
    private var layout = emptyList<MappedTrack>()
    private var optionsRevision = 0L
    private var offeredFor: PlaybackMediaPolicy? = null
    private var offeredPolicies = emptySet<PlaybackMediaPolicy>()

    fun videoOption(policy: PlaybackMediaPolicy): SetupVideoOption? = videoOptions[policy.video as? FixedSetupVideo]

    val automaticVideo get() = videos.isNotEmpty()

    fun videoOptions(policy: PlaybackMediaPolicy): List<SetupVideoOption> =
        videoOptionsByAudio.getOrPut(policy.audio) {
            videoOptions.values.filter { compatibility.allows(policy.copy(video = it.request)) }
        }

    fun audioOptions(policy: PlaybackMediaPolicy): List<SetupAudioOption> =
        audioOptionsByVideo.getOrPut(policy.video) {
            audioOptions.values.filter { compatibility.allows(policy.copy(audio = it.request)) }
        }

    init {
        val language = preferredOriginalAudioLanguage(material.declarations)
        if (language != null) player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(language).setPreferredAudioRoleFlags(C.ROLE_FLAG_MAIN).build()
        logEvidence?.invoke("nativeInitialVideo=automatic nativeInitialAudio=default originalLanguage=${language ?: "unknown"}")
        player.addListener(this)
    }

    fun id(policy: PlaybackMediaPolicy): Int = keys.getOrPut(policy) { keys.size }

    fun confirm(policy: PlaybackMediaPolicy, revision: Long): Boolean {
        checkMainLooper()
        if (mapped != player.currentTracks || !compatibility.allows(policy)) return false
        val next = runtime.value.request(policy, revision) ?: return false
        source.manualSelection(rolesChanged(runtime.value.requested, policy))
        runtime.value = next
        apply(policy)
        logEvidence?.invoke("nativeManualRevision=${next.revision} fixedVideo=${policy.video != AutomaticSetupVideo} " +
            "explicitAudio=${policy.audio != null}")
        return true
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (!events.containsAny(Player.EVENT_TRACKS_CHANGED, Player.EVENT_TRACK_SELECTION_PARAMETERS_CHANGED)) return
        val tracks = player.currentTracks
        if (mapped !== tracks) {
            mapped = tracks
            val nextLayout = trackLayout(tracks)
            if (layout != nextLayout) updateOptions(nextLayout)
        }

        val state = runtime.value
        if (tracks.isEmpty) {
            runtime.value = state.copy(available = emptySet(), applied = null, optionsRevision = optionsRevision)
            return
        }
        val target = initialRequest ?: state.requested
        initialRequest = null
        val offered = PlaybackMediaPolicy(
            (target.video as? FixedSetupVideo)?.takeIf(videos::containsKey) ?: AutomaticSetupVideo,
            target.audio?.takeIf(audios::containsKey),
        )
        val current = offered.takeIf(compatibility::allows) ?: offered.copy(audio = null)
        val applied = (tracks.isTypeSelected(C.TRACK_TYPE_VIDEO) || tracks.isTypeSelected(C.TRACK_TYPE_AUDIO)) &&
            (current.video == AutomaticSetupVideo || videos[current.video as? FixedSetupVideo]?.selectedIn(tracks) == true) &&
            (current.audio == null || audios[current.audio]?.selectedIn(tracks) == true)
        runtime.value = state.copy(requested = current, available = available(current), applied = current.takeIf { applied },
            optionsRevision = optionsRevision)
        apply(current)
    }

    private fun available(current: PlaybackMediaPolicy): Set<PlaybackMediaPolicy> {
        if (offeredFor == current) return offeredPolicies
        offeredPolicies = buildSet {
            if (videos.isNotEmpty()) {
                add(current.copy(video = AutomaticSetupVideo))
                for (request in videos.keys) {
                    val candidate = current.copy(video = request)
                    if (compatibility.allows(candidate)) add(candidate)
                }
            }
            if (audios.isNotEmpty()) {
                add(current.copy(audio = null))
                for (request in audios.keys) {
                    val candidate = current.copy(audio = request)
                    if (compatibility.allows(candidate)) add(candidate)
                }
            }
        }
        offeredFor = current
        return offeredPolicies
    }

    private fun trackLayout(tracks: Tracks): List<MappedTrack> = buildList {
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO && group.type != C.TRACK_TYPE_AUDIO) continue
            for (index in 0 until group.length) {
                if (!group.isTrackSupported(index) || group.getTrackFormat(index).roleFlags and C.ROLE_FLAG_TRICK_PLAY != 0) continue
                val location = Location(group.mediaTrackGroup, index)
                add(MappedTrack(location, source.nativeIdentity(location.group, index)))
            }
        }
    }

    private fun updateOptions(nextLayout: List<MappedTrack>) {
        layout = nextLayout
        optionsRevision++
        videos = choices(C.TRACK_TYPE_VIDEO).mapKeys { FixedSetupVideo(it.key) }
        audios = choices(C.TRACK_TYPE_AUDIO).mapKeys { ExactSetupAudio(it.key) }
        videoOptions = videos.mapValues { (request, location) ->
            val identity = layout.singleOrNull { it.location == location }?.declaredIdentity
            val rows = declarations.logicalVideos.singleOrNull { it.identity === identity && identity != null }
                ?.declarations.orEmpty()
            val declaration = rows.map { classifyVideoRange(it.videoRangeEvidence()) }.distinct().singleOrNull()
            videoOption(request, location.format, declaration)
        }
        audioOptions = audios.mapValues { (request, location) -> audioOption(request, location.format) }
        videoOptionsByAudio.clear()
        audioOptionsByVideo.clear()
        offeredFor = null
    }

    private fun choices(type: Int): Map<HlsLogicalIdentity, Location> {
        val groups = layout.filter { it.location.group.type == type }.groupBy {
            it.declaredIdentity ?: localIdentities.getOrPut(it.location) { HlsLogicalIdentity() }
        }
        // Different native choices stay independently addressable when a declaration has aliases.
        return buildMap {
            for ((identity, group) in groups) {
                for ((location) in group) {
                    val key = if (group.size == 1) identity else localIdentities.getOrPut(location) { HlsLogicalIdentity() }
                    put(key, location)
                }
            }
        }
    }

    private fun apply(policy: PlaybackMediaPolicy) {
        val current = player.trackSelectionParameters
        val video = videos[policy.video as? FixedSetupVideo]?.override()
        val audio = audios[policy.audio]?.override()
        val mediaOverrides = current.overrides.values.filter { it.type == C.TRACK_TYPE_VIDEO || it.type == C.TRACK_TYPE_AUDIO }
        if (mediaOverrides.size == (if (video == null) 0 else 1) + (if (audio == null) 0 else 1) &&
            (video == null || video in mediaOverrides) && (audio == null || audio in mediaOverrides)) return
        val updated = current.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO).apply {
                video?.let { setOverrideForType(it) }
                audio?.let { setOverrideForType(it) }
            }.build()
        if (updated != current) player.trackSelectionParameters = updated
    }

    fun close() {
        player.removeListener(this)
    }
}

private fun rolesChanged(old: PlaybackMediaPolicy, new: PlaybackMediaPolicy) = buildSet {
    if (old.video != new.video) add(C.TRACK_TYPE_VIDEO)
    if (old.audio != new.audio) add(C.TRACK_TYPE_AUDIO)
}

@OptIn(UnstableApi::class)
private fun videoOption(request: FixedSetupVideo, format: Format, declaration: VideoRangeClassification?): SetupVideoOption {
    val range = selectVideoRange(
        ObservedVideoRange(classifyVideoRange(format.videoColourEvidence()), ReportSource.LOGICAL_MEDIA),
        declaration?.let { ObservedVideoRange(it, ReportSource.ORIGINAL_DECLARATION) }
    )?.classification?.range ?: SetupVideoRange.UNKNOWN
    return SetupVideoOption(request, HlsResolution(format.width, format.height).takeIf { it.width > 0 && it.height > 0 },
        range, format.averageBitrate.takeIf { it > 0 }?.toULong(),
        format.frameRate.takeIf { it > 0 && it.isFinite() }?.let { BigDecimal(it.toString()) }, format.codecs, null)
}

@OptIn(UnstableApi::class)
private fun audioOption(request: ExactSetupAudio, format: Format): SetupAudioOption {
    val codec = when (format.sampleMimeType) {
        MimeTypes.AUDIO_E_AC3_JOC -> At2Format.ATMOS
        MimeTypes.AUDIO_E_AC3 -> At2Format.DD_PLUS
        MimeTypes.AUDIO_AC3 -> At2Format.DD
        MimeTypes.AUDIO_AAC -> At2Format.AAC
        null -> null
        else -> At2Format.OTHER
    }
    return SetupAudioOption(request, format.language, false,
        format.roleFlags and C.ROLE_FLAG_DESCRIBES_VIDEO != 0, codec, null)
}
