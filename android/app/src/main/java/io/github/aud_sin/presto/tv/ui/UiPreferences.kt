package io.github.aud_sin.presto.tv.ui

import android.content.Context
import java.util.Locale
import io.github.aud_sin.presto.tv.playback.SubtitlePreference

internal enum class UiLanguage(val tag: String) {
    SIMPLIFIED_CHINESE("zh-CN"),
    BRITISH_ENGLISH("en-GB");

    val locale: Locale get() = Locale.forLanguageTag(tag)
}

internal enum class UiAppearance(val key: String) {
    DARK("dark"),
    LIGHT("light"),
    AUTOMATIC("automatic");

    fun isDark(systemDark: Boolean): Boolean = when (this) {
        DARK -> true
        LIGHT -> false
        AUTOMATIC -> systemDark
    }
}

internal data class UiPreferences(
    val language: UiLanguage = UiLanguage.SIMPLIFIED_CHINESE,
    val appearance: UiAppearance = UiAppearance.DARK,
)

internal class UiPreferencesStore(
    private val read: (String) -> String?,
    private val write: (Map<String, String>) -> Unit,
) {
    fun load(): UiPreferences {
        val language = read("language")
        val appearance = read("appearance")
        return UiPreferences(
            language = UiLanguage.entries.firstOrNull { it.tag == language } ?: UiLanguage.SIMPLIFIED_CHINESE,
            appearance = UiAppearance.entries.firstOrNull { it.key == appearance } ?: UiAppearance.DARK,
        )
    }

    fun save(selection: UiPreferences, measurementActive: Boolean): Boolean {
        if (measurementActive) return false
        write(mapOf("language" to selection.language.tag, "appearance" to selection.appearance.key))
        return true
    }

    fun loadSubtitles(): SubtitlePreference = SubtitlePreference.decode(read("subtitles"))

    fun saveSubtitles(preference: SubtitlePreference) {
        write(mapOf("subtitles" to preference.encode()))
    }

    companion object {
        fun open(context: Context): UiPreferencesStore {
            val preferences = context.getSharedPreferences("ui_preferences", Context.MODE_PRIVATE)
            return UiPreferencesStore({ preferences.getString(it, null) }) { values ->
                val editor = preferences.edit()
                values.forEach { (key, value) -> editor.putString(key, value) }
                editor.apply()
            }
        }
    }
}
