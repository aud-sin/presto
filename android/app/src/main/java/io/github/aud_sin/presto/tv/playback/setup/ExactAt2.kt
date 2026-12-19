package io.github.aud_sin.presto.tv.playback.setup

import io.github.aud_sin.presto.tv.measurement.HlsLogicalAudio
import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import io.github.aud_sin.presto.tv.measurement.HlsLogicalVideo
import io.github.aud_sin.presto.tv.measurement.HlsAudioDeclaration
import io.github.aud_sin.presto.tv.measurement.HlsVariantDeclaration

internal enum class At2Compatibility { SUPPORTED, INCOMPATIBLE, UNKNOWN, CONFLICT }

internal enum class At2Category { ORIGINAL, DEFAULT, ORDINARY, AUDIO_DESCRIPTION }

internal enum class At2Format { ATMOS, DD_PLUS, DD, AAC, OTHER }

internal data class At2Layout(val nonLfe: Int, val lfe: Int)

internal data class At2Preference(val category: At2Category, val format: At2Format?, val layout: At2Layout?)

/** One evidenced association in the common compatibility relation, before Session selection. */
internal class PlaybackCompatibilityPair(
    val video: HlsLogicalVideo,
    val audio: HlsLogicalAudio,
    val compatibility: At2Compatibility,
    val preferences: List<At2Preference>,
    val variant: HlsVariantDeclaration,
    val rendition: HlsAudioDeclaration,
    val videoCodec: String?,
    private val admitsUnknownAudio: Boolean = false,
) {
    // UNKNOWN describes audio capability only when the video and both declaration members were received.
    val admitsExactSelection get() = video.identity != null && audio.identity != null &&
        (compatibility == At2Compatibility.SUPPORTED || compatibility == At2Compatibility.UNKNOWN && admitsUnknownAudio)
}

internal sealed interface At2Initialisation {
    data object Insufficient : At2Initialisation
    data object Blocked : At2Initialisation
    data object Conflict : At2Initialisation
    class ExactRequest(val identity: HlsLogicalIdentity) : At2Initialisation
}

/** Uses the same logical pair relation for Automatic and for a particular Fixed Video. */
internal fun exactAt2(
    pairs: List<PlaybackCompatibilityPair>,
    complete: Boolean,
    fixedVideo: HlsLogicalIdentity? = null,
): At2Initialisation {
    if (!complete) return At2Initialisation.Insufficient
    val relevant = pairs.filter { fixedVideo == null || it.video.identity === fixedVideo }
    val originalLanguage = pairs.filter { it.preferences.singleOrNull()?.category == At2Category.ORIGINAL }
        .mapNotNull { it.rendition.primaryLanguage() }.distinct().singleOrNull()
    val candidates = relevant.filter { it.admitsExactSelection }.filter { it.preferences.size == 1 }
    val selected = candidates.minWithOrNull(compareBy<PlaybackCompatibilityPair> {
        val preference = it.preferences.single()
        val language = it.rendition.primaryLanguage()
        when {
            preference.category == At2Category.AUDIO_DESCRIPTION -> 3
            originalLanguage != null && language == originalLanguage -> 0
            preference.category == At2Category.ORIGINAL -> 0
            originalLanguage == null && language == "en" -> 0
            preference.category == At2Category.DEFAULT -> 1
            else -> 2
        }
    }.thenBy { it.preferences.single().format ?: At2Format.OTHER })
    return when {
        selected != null -> At2Initialisation.ExactRequest(requireNotNull(selected.audio.identity))
        relevant.isEmpty() || relevant.all { it.compatibility == At2Compatibility.INCOMPATIBLE } -> At2Initialisation.Blocked
        relevant.any { it.compatibility == At2Compatibility.CONFLICT } -> At2Initialisation.Conflict
        else -> At2Initialisation.Insufficient
    }
}

private fun HlsAudioDeclaration.primaryLanguage() = language.value?.substringBefore('-')?.lowercase()
