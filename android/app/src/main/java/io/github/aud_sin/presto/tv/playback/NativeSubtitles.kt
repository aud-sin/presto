package io.github.aud_sin.presto.tv.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal sealed interface SubtitleChoice {
    data object Automatic : SubtitleChoice
    data object Off : SubtitleChoice
    data class Track(val group: TrackGroup, val index: Int) : SubtitleChoice
}

internal data class PlaybackSubtitles(
    val tracks: List<SubtitleChoice.Track> = emptyList(),
    val selected: SubtitleChoice? = SubtitleChoice.Automatic,
) {
    val choices: List<SubtitleChoice> = if (tracks.isEmpty()) emptyList() else listOf(SubtitleChoice.Automatic, SubtitleChoice.Off) + tracks
}

/** Native text-track controls for the existing Player. */
@OptIn(UnstableApi::class)
internal class NativeSubtitles(
    private val player: Player,
    private var preference: SubtitlePreference,
    private val savePreference: (SubtitlePreference) -> Unit,
) : Player.Listener {
    private var confirmedTrack: SubtitleChoice.Track? = null
    private val available = MutableStateFlow(PlaybackSubtitles())
    val state = available.asStateFlow()
    private val cueState = MutableStateFlow(CueGroup.EMPTY_TIME_ZERO)
    val cues = cueState.asStateFlow()

    init {
        player.trackSelectionParameters = subtitleParameters(player.trackSelectionParameters, preference.resolve(emptyList()))
        player.addListener(this)
    }

    fun confirm(choice: SubtitleChoice): Boolean {
        checkMainLooper()
        val tracks = player.currentTracks.availableSubtitles()
        if (tracks.isEmpty()) return false
        val current = if (choice is SubtitleChoice.Track) tracks.firstOrNull { it == choice } ?: return false else choice
        confirmedTrack = current as? SubtitleChoice.Track
        preference = when (current) {
            SubtitleChoice.Automatic -> SubtitlePreference.Automatic
            SubtitleChoice.Off -> SubtitlePreference.Off
            is SubtitleChoice.Track -> current.preference()
        }
        savePreference(preference)
        player.trackSelectionParameters = subtitleParameters(player.trackSelectionParameters, current)
        return true
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (!events.containsAny(Player.EVENT_TRACKS_CHANGED, Player.EVENT_TRACK_SELECTION_PARAMETERS_CHANGED)) return
        val native = player.currentTracks
        val tracks = native.availableSubtitles()
        val desired = confirmedTrack?.takeIf { it in tracks } ?: preference.resolve(tracks)
        val parameters = player.trackSelectionParameters
        val updated = subtitleParameters(parameters, desired)
        if (updated != parameters) player.trackSelectionParameters = updated
        val selected = if (desired is SubtitleChoice.Track) desired.takeIf { candidate ->
            native.groups.any { it.mediaTrackGroup == candidate.group && it.isTrackSelected(candidate.index) }
        } else desired
        available.value = PlaybackSubtitles(tracks, selected)
    }

    override fun onCues(cueGroup: CueGroup) {
        cueState.value = cueGroup
    }

    fun close() {
        player.removeListener(this)
        cueState.value = CueGroup.EMPTY_TIME_ZERO
        available.value = PlaybackSubtitles()
    }
}

@OptIn(UnstableApi::class)
internal fun subtitleParameters(base: TrackSelectionParameters, choice: SubtitleChoice): TrackSelectionParameters =
    base.buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, choice == SubtitleChoice.Off)
        .setSelectTextByDefault(false)
        .setPreferredTextLanguages()
        .setPreferredTextRoleFlags(0)
        .setPreferredTextLabels()
        .setSelectUndeterminedTextLanguage(false)
        .setIgnoredTextSelectionFlags(C.SELECTION_FLAG_DEFAULT)
        .apply {
            if (choice is SubtitleChoice.Track) setOverrideForType(TrackSelectionOverride(choice.group, choice.index))
        }
        .build()

@OptIn(UnstableApi::class)
internal fun Tracks.availableSubtitles(): List<SubtitleChoice.Track> =
    groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
        (0 until group.length).filter { group.isTrackSupported(it) }.map { SubtitleChoice.Track(group.mediaTrackGroup, it) }
    }
