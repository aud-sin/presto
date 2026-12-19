package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.playback.setup.SetupVideoOption
import java.util.Locale

internal val videoQualityOrder = compareByDescending<SetupVideoOption> { it.resolution?.width }
    .thenByDescending { it.resolution?.height }
    .thenBy { it.range }
    .thenByDescending { it.average }

internal fun subtitleLanguageName(language: String?, display: Locale): String? {
    val tag = subtitleLocale(language).takeIf { it.language.isNotBlank() } ?: return null
    val chinese = display.language == "zh"
    if (tag.language == "en" && tag.country == "GB" && tag.script in listOf("", "Latn")) {
        return if (chinese) "英语（英国）" else "English (UK)"
    }
    if (tag.language !in listOf("zh", "cmn")) return tag.getDisplayName(display).takeIf { it.isNotBlank() }
    val name = when (tag.script) {
        "Hans" -> if (chinese) "简体中文" else "Chinese (Simplified)"
        "Hant" -> if (chinese) "繁體中文" else "Chinese (Traditional)"
        "" -> if (tag.language == "cmn") {
            if (chinese) "普通话" else "Mandarin"
        } else {
            if (chinese) "中文" else "Chinese"
        }
        else -> return tag.getDisplayName(display)
    }
    val region = tag.getDisplayCountry(display)
    return when {
        region.isEmpty() -> name
        chinese -> "$name（$region）"
        else -> "$name ($region)"
    }
}
