package io.github.aud_sin.presto.tv.ui

import io.github.aud_sin.presto.tv.cdn.CdnProvider
import io.github.aud_sin.presto.tv.playback.PlaybackCdnEvidence
import io.github.aud_sin.presto.tv.playback.PlaybackCdnLocation
import io.github.aud_sin.presto.tv.playback.history.ReportCdnObservation
import io.github.aud_sin.presto.tv.playback.history.ReportEvent
import io.github.aud_sin.presto.tv.playback.history.ReportField
import io.github.aud_sin.presto.tv.playback.history.ReportPop
import io.github.aud_sin.presto.tv.playback.history.ReportValue
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

internal data class CurrentReportCdnGroup(
    val provider: CdnProvider?,
    val location: PlaybackCdnLocation,
    val support: List<ReportCdnObservation>,
    val estimated: Boolean = false,
)

internal fun currentReportCdnGroups(evidence: PlaybackCdnEvidence): List<CurrentReportCdnGroup> =
    evidence.currentObservations()
        .filter { (pair, support) -> support != null || pair.location.online != null }
        .groupBy { (pair, _) -> pair.provider to pair.location.placeKey() }
        .values.map { group ->
            val first = group.first().first
            CurrentReportCdnGroup(first.provider, first.location,
                group.mapNotNull { it.second }.distinctBy { it.copy(order = 0) },
                group.any { it.first.location.online != null })
        }

internal val playbackReportSummaryFields = listOf(
    ReportField.START_UP, ReportField.REBUFFERING_EVENTS, ReportField.REBUFFERING_DURATION, ReportField.DROPPED_FRAMES,
)
internal val playbackReportPositionFields = listOf(ReportField.TERMINAL_MEDIA_POSITION, ReportField.MEDIA_DURATION)
internal val playbackReportVideoFields = listOf(
    ReportField.VIDEO_QUALITY, ReportField.VIDEO_WIDTH, ReportField.VIDEO_HEIGHT, ReportField.VIDEO_FRAME_RATE,
    ReportField.VIDEO_DYNAMIC_RANGE, ReportField.VIDEO_CODEC, ReportField.VIDEO_PROFILE, ReportField.VIDEO_BITRATE_BPS,
    ReportField.VARIANT_AVERAGE_BPS, ReportField.VARIANT_PEAK_BPS,
)
internal val playbackReportAudioFields = listOf(
    ReportField.AUDIO_TRACK, ReportField.AUDIO_LANGUAGE, ReportField.AUDIO_ROLE, ReportField.AUDIO_CODEC,
    ReportField.AUDIO_PROFILE, ReportField.AUDIO_LAYOUT, ReportField.AUDIO_BITRATE_BPS, ReportField.AUDIO_SAMPLE_RATE_HZ,
    ReportField.AUDIO_OUTPUT_MODE, ReportField.AUDIO_OUTPUT_ENCODING, ReportField.AUDIO_OUTPUT_LAYOUT,
    ReportField.AUDIO_OUTPUT_SAMPLE_RATE_HZ,
)

/** Order known occurrences without treating an unknown occurrence or media position as a timestamp. */
internal fun playbackReportEvents(events: List<ReportEvent>): List<ReportEvent> {
    val known = events.filter { it.elapsedUs != null }.sortedByDescending { it.elapsedUs }.iterator()
    return events.map { if (it.elapsedUs == null) it else known.next() }
}

internal fun playbackReportDate(terminalUtcMs: Long, zone: ZoneId, locale: Locale): String {
    val terminal = Instant.ofEpochMilli(terminalUtcMs).atZone(zone)
    val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(locale).format(terminal)
    val time = DateTimeFormatter.ofPattern("HH:mm", locale).format(terminal)
    return "$date · $time"
}

internal fun playbackReportClock(microseconds: Long, locale: Locale, precise: Boolean = false): String {
    val seconds = microseconds / 1_000_000
    val hours = seconds / 3_600
    val format = if (hours == 0L) "%02d:%02d" else "%d:%02d:%02d"
    val clock = if (hours == 0L) String.format(locale, format, seconds / 60, seconds % 60)
        else String.format(locale, format, hours, seconds / 60 % 60, seconds % 60)
    val fraction = microseconds % 1_000_000
    if (!precise || fraction == 0L) return clock
    return clock + playbackReportDecimal(BigDecimal.valueOf(fraction, 6), locale).drop(1)
}

internal fun playbackReportDecimal(value: BigDecimal, locale: Locale, places: Int? = null,
    rounding: RoundingMode = RoundingMode.HALF_UP): String {
    val number = value.stripTrailingZeros()
    return NumberFormat.getNumberInstance(locale).apply {
        maximumFractionDigits = places ?: number.scale().coerceAtLeast(0)
        minimumFractionDigits = places ?: 0
        roundingMode = rounding
    }.format(number)
}

internal fun playbackReportNumber(field: ReportField, value: ReportValue, locale: Locale, lowerBound: Boolean = false): String {
    val number = when (value) {
        is ReportValue.Whole -> BigDecimal.valueOf(value.number)
        is ReportValue.Decimal -> BigDecimal.valueOf(value.number)
        is ReportValue.Text -> return value.text
    }
    val rounding = if (lowerBound) RoundingMode.DOWN else RoundingMode.HALF_UP
    return when (field) {
        ReportField.TERMINAL_MEDIA_POSITION, ReportField.MEDIA_DURATION -> playbackReportClock(number.longValueExact(), locale)
        ReportField.START_UP, ReportField.REBUFFERING_DURATION, ReportField.VIDEO_BITRATE_BPS,
        ReportField.VIDEO_AUDIO_BITRATE_BPS, ReportField.VARIANT_AVERAGE_BPS, ReportField.VARIANT_PEAK_BPS ->
            playbackReportDecimal(number.movePointLeft(6), locale, 1, rounding)
        ReportField.VIDEO_FRAME_RATE -> playbackReportDecimal(number.setScale(2, rounding), locale)
        ReportField.AUDIO_BITRATE_BPS -> playbackReportDecimal(number.movePointLeft(3), locale, 0, rounding)
        ReportField.AUDIO_SAMPLE_RATE_HZ, ReportField.AUDIO_OUTPUT_SAMPLE_RATE_HZ ->
            playbackReportDecimal(number.movePointLeft(3), locale)
        else -> playbackReportDecimal(number, locale)
    }
}

internal fun ReportPop.location(locale: Locale): String {
    val chinese = locale.language == "zh"
    val names = listOfNotNull(city, region, country).map { if (chinese) it.zhCn else it.en }.distinct()
    return if (chinese) names.asReversed().joinToString("，") else names.joinToString(", ")
}
