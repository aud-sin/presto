package io.github.aud_sin.presto.tv.ui

import android.content.res.Resources
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.playback.setup.At2Format
import io.github.aud_sin.presto.tv.playback.setup.SetupAudioOption
import io.github.aud_sin.presto.tv.playback.setup.SetupMediaRequest
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoOption
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange
import io.github.aud_sin.presto.tv.playback.videoQualityOrder
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

internal class SetupMediaNumbers {
    private val numbers = mutableMapOf<SetupMediaRequest, Int>()

    fun number(request: SetupMediaRequest, collides: Boolean): Int? =
        numbers[request] ?: if (collides) {
            val next = numbers.size + 1
            numbers[request] = next
            next
        } else null
}

internal fun orderSetupAudio(options: List<SetupAudioOption>, current: SetupMediaRequest?): List<SetupAudioOption> {
    val originalLanguages = options.filter { it.original }.mapNotNull { it.language }.toSet()
    return options.sortedWith(compareByDescending<SetupAudioOption> { it.request == current }
        .thenBy { it.language !in originalLanguages }.thenBy { it.language == null }.thenBy { it.language }
        .thenByDescending { it.original }.thenBy { it.description }.thenBy { it.format == null }.thenBy { it.format }
        .thenByDescending { it.layout?.nonLfe }.thenByDescending { it.layout?.lfe }
        .thenBy { it.request.identity.audioComparisonKey })
}

internal fun setupAverageMbps(average: ULong, precision: Int): String =
    BigDecimal(average.toString()).movePointLeft(6).setScale(precision, RoundingMode.HALF_UP).toPlainString()

private fun setupVideoName(option: SetupVideoOption, resources: Resources): String {
    val size = option.resolution?.let { resolution ->
        when (resolution.width) {
            7680 -> "8K"
            3840 -> "4K"
            2560 -> "1440p"
            1920 -> "1080p"
            1280 -> "720p"
            960 -> "540p"
            854 -> "480p"
            640 -> "360p"
            426 -> "240p"
            else -> "${resolution.width} × ${resolution.height}"
        }
    } ?: resources.getString(R.string.playback_media_unknown)
    val range = when (option.range) {
        SetupVideoRange.DOLBY_VISION -> resources.getString(R.string.playback_dolby_vision)
        SetupVideoRange.HDR10_PLUS -> "HDR10+"
        SetupVideoRange.HDR10 -> "HDR10"
        SetupVideoRange.HLG -> "HLG"
        SetupVideoRange.PQ -> "PQ"
        SetupVideoRange.SDR -> "SDR"
        SetupVideoRange.UNKNOWN -> resources.getString(R.string.playback_media_unknown)
    }
    return "$size · $range"
}

private fun setupAudioName(option: SetupAudioOption, display: Locale, resources: Resources): String {
    val language = option.language?.let {
        val tag = Locale.forLanguageTag(it)
        when (tag.language to tag.country) {
            "en" to "GB" -> resources.getString(R.string.playback_english_uk)
            "en" to "US" -> resources.getString(R.string.playback_english_us)
            else -> tag.getDisplayName(display).takeUnless { name -> name.isBlank() || name.equals(it, true) }
        }
    } ?: resources.getString(R.string.playback_media_unknown)
    return if (option.original) resources.getString(R.string.playback_original_audio, language) else language
}

private fun setupAudioFormat(option: SetupAudioOption, resources: Resources): String {
    val format = when (option.format) {
        At2Format.ATMOS -> resources.getString(R.string.playback_dolby_atmos)
        At2Format.DD_PLUS -> "DD+"
        At2Format.DD -> "DD"
        At2Format.AAC -> "AAC"
        At2Format.OTHER -> resources.getString(R.string.playback_other_audio)
        null -> return "–"
    }
    val layout = option.layout
    return if (layout != null && option.format != At2Format.ATMOS) "$format ${layout.nonLfe}.${layout.lfe}" else format
}

internal data class MediaRow(val request: SetupMediaRequest, val name: String, val value: String = "",
    val ad: Boolean = false, val number: Int? = null, val adName: String? = null)

internal fun MediaRow.summary(): String {
    val displayName = if (ad) adName ?: "$name AD" else name
    val numberSuffix = number?.let { " #$it" }.orEmpty()
    return listOf(displayName + numberSuffix, value).filter(String::isNotBlank).joinToString(" · ")
}

internal fun videoRows(options: List<SetupVideoOption>, resources: Resources): List<MediaRow> {
    val sorted = options.sortedWith(videoQualityOrder)
    val names = sorted.map { setupVideoName(it, resources) }
    val digits = IntArray(sorted.size) { 1 }
    fun collision(index: Int, precision: Int) = names[index] to sorted[index].average?.let { setupAverageMbps(it, precision) }
    for (group in sorted.indices.groupBy { collision(it, 1) }.values) {
        if (group.size < 2 || group.map { sorted[it].average }.distinct().size < 2) continue
        val precision = if (group.map { collision(it, 2) }.distinct().size == group.map { sorted[it].average }.distinct().size) 2 else 3
        group.forEach { digits[it] = precision }
    }
    val values = sorted.mapIndexed { index, option ->
        option.average?.let { "${setupAverageMbps(it, digits[index])} Mbps" } ?: "–"
    }
    val captions = names.toMutableList()
    for (group in sorted.indices.groupBy { names[it] to values[it] }.values) {
        if (group.size == 1) continue
        val differentiateCodec = group.map { sorted[it].codec }.distinct().size > 1
        val differentiateRate = group.map { sorted[it].frameRate }.distinct().size > 1
        val differentiateResolution = group.map { sorted[it].resolution }.distinct().size > 1
        for (i in group) {
            val option = sorted[i]
            val codec = option.codec?.let { codec ->
                when (codec.substringBefore('.').lowercase(Locale.ROOT)) {
                    "avc1", "avc3" -> "AVC"
                    "hvc1", "hev1" -> "HEVC"
                    "dvh1", "dvhe" -> codec.split('.').getOrNull(1)?.toIntOrNull()?.let { "P$it" }
                    else -> null
                }
            }
            captions[i] = listOfNotNull(names[i], codec?.takeIf { differentiateCodec },
                option.frameRate?.takeIf { differentiateRate }
                    ?.stripTrailingZeros()?.toPlainString()?.let { "$it fps" },
                option.resolution?.takeIf { differentiateResolution }
                    ?.let { "${it.width} × ${it.height}" }).joinToString(" · ")
        }
    }
    val indices = duplicateVideoNumbers(sorted.indices.map { captions[it] to values[it] })
    return sorted.mapIndexed { i, option ->
        MediaRow(option.request, captions[i], values[i], number = indices[i])
    }
}

internal fun audioRows(options: List<SetupAudioOption>, current: SetupMediaRequest?, display: Locale,
    numbers: SetupMediaNumbers, resources: Resources): List<MediaRow> {
    val rows = orderSetupAudio(options, current).map {
        val name = setupAudioName(it, display, resources)
        MediaRow(it.request, name, setupAudioFormat(it, resources), it.description,
            adName = if (it.description) resources.getString(R.string.playback_audio_description_name, name) else null)
    }
    val counts = rows.groupingBy { Triple(it.name, it.value, it.ad) }.eachCount()
    return rows.map { row ->
        val duplicates = counts.getValue(Triple(row.name, row.value, row.ad)) > 1
        row.copy(number = numbers.number(row.request, duplicates))
    }
}

/** The caller supplies rows in the approved display order. */
internal fun <T> duplicateVideoNumbers(groups: List<T>): Map<Int, Int> =
    buildMap {
        for (group in groups.indices.groupBy(groups::get).values) {
            if (group.size > 1) group.forEachIndexed { rank, index -> put(index, rank + 1) }
        }
    }
