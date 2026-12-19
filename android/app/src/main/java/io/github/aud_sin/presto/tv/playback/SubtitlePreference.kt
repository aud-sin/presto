package io.github.aud_sin.presto.tv.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import java.util.Locale

internal sealed interface SubtitlePreference {
    data object Automatic : SubtitlePreference
    data object Off : SubtitlePreference
    data class Language(val locale: Locale, val roles: Int) : SubtitlePreference

    fun encode(): String = when (this) {
        Automatic -> "automatic"
        Off -> "off"
        is Language -> "${locale.toLanguageTag()}:$roles"
    }

    fun resolve(tracks: List<SubtitleChoice.Track>): SubtitleChoice = when (this) {
        Automatic -> SubtitleChoice.Automatic
        Off -> SubtitleChoice.Off
        is Language -> tracks.mapNotNull { track ->
            val candidate = track.preference()
            if (candidate.roles != roles) null else subtitleMatch(locale, candidate.locale)?.let { track to it }
        }.maxByOrNull { it.second }?.first ?: SubtitleChoice.Automatic
    }

    companion object {
        fun decode(value: String?): SubtitlePreference {
            if (value == "off") return Off
            val parts = value.orEmpty().split(':')
            if (parts.size != 2) return Automatic
            val roles = parts[1].toIntOrNull()?.takeIf { it in 0..7 } ?: return Automatic
            return Language(subtitleLocale(parts[0]), roles)
        }
    }
}

internal data class SubtitleRoles(val forced: Boolean, val sdh: Boolean, val cc: Boolean) {
    val key get() = (if (forced) 1 else 0) + (if (sdh) 2 else 0) + (if (cc) 4 else 0)
}

internal fun subtitleRoles(format: Format): SubtitleRoles {
    val sdh = C.ROLE_FLAG_TRANSCRIBES_DIALOG or C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND
    return SubtitleRoles(
        format.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
        format.roleFlags and sdh == sdh,
        format.roleFlags and C.ROLE_FLAG_CAPTION != 0 ||
            format.sampleMimeType in setOf(MimeTypes.APPLICATION_CEA608, MimeTypes.APPLICATION_CEA708),
    )
}

internal fun SubtitleChoice.Track.preference(): SubtitlePreference.Language {
    val format = group.getFormat(index)
    return SubtitlePreference.Language(subtitleLocale(format.language), subtitleRoles(format).key)
}

private val subtitleLanguageAliases by lazy {
    Locale.getISOLanguages().associateBy { runCatching { Locale.forLanguageTag(it).isO3Language }.getOrDefault(it) } +
        mapOf("chi" to "zh", "eng" to "en", "fre" to "fr", "ger" to "de", "dut" to "nl")
}

internal fun subtitleLocale(value: String?): Locale {
    val tag = Locale.forLanguageTag(value.orEmpty().replace('_', '-'))
    val language = subtitleLanguageAliases[tag.language] ?: tag.language
    val script = tag.script.ifEmpty {
        if (language in setOf("zh", "cmn")) when (tag.country) {
            "CN", "SG" -> "Hans"
            "TW", "HK", "MO" -> "Hant"
            else -> ""
        } else ""
    }
    return Locale.Builder().setLanguage(language).setScript(script).setRegion(tag.country).build()
}

private fun subtitleMatch(saved: Locale, offered: Locale): Int? {
    if (saved.language != offered.language) return null
    if (saved == offered) return 3
    if (saved.script != offered.script && saved.language in setOf("zh", "cmn")) return null
    if (saved.script.isNotEmpty() && offered.script.isNotEmpty() && saved.script != offered.script) return null
    if (saved.country.isNotEmpty() && offered.country.isNotEmpty() && saved.country != offered.country) return null
    return if (saved.script == offered.script) 2 else 1
}
