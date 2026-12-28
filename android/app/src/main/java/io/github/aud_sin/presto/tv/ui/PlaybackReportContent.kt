package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.playback.localisedVideoLabel
import io.github.aud_sin.presto.tv.cdn.CdnProvider
import io.github.aud_sin.presto.tv.cdn.EvidenceConfidence
import io.github.aud_sin.presto.tv.playback.PlaybackCdnLocation
import io.github.aud_sin.presto.tv.playback.history.PlaybackReport
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportOutcome
import io.github.aud_sin.presto.tv.playback.history.ReportAddressFamily
import io.github.aud_sin.presto.tv.playback.history.ReportDnsTransport
import io.github.aud_sin.presto.tv.playback.history.ReportEvent
import io.github.aud_sin.presto.tv.playback.history.ReportEventKind
import io.github.aud_sin.presto.tv.playback.history.ReportFact
import io.github.aud_sin.presto.tv.playback.history.ReportField
import io.github.aud_sin.presto.tv.playback.history.ReportNetwork
import io.github.aud_sin.presto.tv.playback.history.ReportNetworkType
import io.github.aud_sin.presto.tv.playback.history.ReportSource
import io.github.aud_sin.presto.tv.playback.history.ReportState
import io.github.aud_sin.presto.tv.playback.history.ReportValue
import io.github.aud_sin.presto.tv.playback.history.cdnPairGroups
import java.math.BigDecimal
import java.time.ZoneId

private data class ReportCell(val label: String, val value: String)

@Composable
internal fun PlaybackReportContent(report: PlaybackReport, currentCdn: List<CurrentReportCdnGroup>? = null) {
    ReportIdentity(report)
    ReportHeading(R.string.playback_report_summary, major = true)
    ReportMetrics(report)
    ReportHeading(R.string.playback_report_evidence, major = true)
    ReportHeading(R.string.player_video, R.string.playback_report_last_observed)
    ReportPanel { ReportFields(videoCells(report)) }
    ReportHeading(R.string.player_audio, R.string.playback_report_last_observed)
    ReportPanel { ReportFields(playbackReportAudioFields.map { factCell(it, report.facts.getValue(it)) }) }
    ReportHeading(R.string.player_network)
    ReportPanel { ReportNetworkEvidence(report, currentCdn) }
    ReportHeading(R.string.player_events)
    ReportPanel {
        val events = remember(report.events) { playbackReportEvents(report.events) }
        if (events.isEmpty()) ReportCaption(stringResource(R.string.playback_report_no_events))
        events.forEachIndexed { index, event ->
            if (index != 0) ReportDivider()
            ReportEventRow(event)
        }
    }
}

@Composable
private fun ReportIdentity(report: PlaybackReport) {
    val colours = LocalPrestoColours.current
    val locale = LocalResources.current.configuration.locales[0]
    val zone = ZoneId.systemDefault()
    val date = remember(report.terminalUtcMs, zone, locale) {
        report.terminalUtcMs?.let { playbackReportDate(it, zone, locale) }
    }
    val outcome = when (report.outcome) {
        PlaybackReportOutcome.COMPLETED -> colours.success
        PlaybackReportOutcome.FAILED -> colours.error
        else -> colours.secondaryText
    }
    val identity: @Composable () -> Unit = {
        Text(stringResource(report.outcome.label()), color = outcome)
        Text(report.content.programme, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
        ReportCaption(report.content.trailer)
        ReportCaption(date ?: stringResource(R.string.history_unknown_date))
    }
    val position = playbackReportPositionFields.map { factCell(it, report.facts.getValue(it)) }
    val time: @Composable () -> Unit = {
        ReportCaption(position.first().label)
        val description = position.joinToString(" · ") { "${it.label} ${it.value}" }
        Text(position.joinToString(" / ") { it.value }, Modifier.clearAndSetSemantics { contentDescription = description },
            style = MaterialTheme.typography.titleMedium)
    }
    ReportPanel {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth >= 510.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
                Row(horizontalArrangement = Arrangement.spacedBy(TvTokens.gutter), verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f), content = { identity() })
                    Column(Modifier.widthIn(max = 230.dp), horizontalAlignment = Alignment.End, content = { time() })
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { identity(); time() }
            }
        }
    }
}

@Composable
private fun ReportMetrics(report: PlaybackReport) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val surface = LocalPrestoColours.current.surface
        val gap = minOf(TvTokens.gutter, maxWidth * .025f)
        val groups = if (LocalMobileCompatibility.current) playbackReportSummaryFields.chunked(2)
            else listOf(playbackReportSummaryFields)
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (group in groups) {
                Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for (field in group) {
                        val cell = factCell(field, report.facts.getValue(field))
                        Column(Modifier.weight(1f).fillMaxHeight().background(surface, TvTokens.cardShape)
                            .padding(horizontal = 12.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            ReportCaption(cell.label)
                            Text(cell.value, style = if (cell.value.length > 9) MaterialTheme.typography.titleMedium
                                else MaterialTheme.typography.headlineMedium)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReportHeading(label: Int, qualifier: Int? = null, major: Boolean = false) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
        verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f).semantics { heading() },
            style = if (major) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium)
        qualifier?.let { ReportCaption(stringResource(it)) }
    }
}

@Composable
private fun ReportPanel(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(LocalPrestoColours.current.surface, TvTokens.cardShape)
        .padding(horizontal = TvTokens.gutter, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing), content = content)
}

@Composable
private fun ReportCaption(text: String) {
    Text(text, color = LocalPrestoColours.current.secondaryText, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ReportDivider() {
    androidx.compose.foundation.layout.Spacer(Modifier.fillMaxWidth().height(1.dp)
        .background(LocalPrestoColours.current.secondaryText.copy(alpha = .22f)))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReportFields(cells: List<ReportCell>, valueStyle: TextStyle = MaterialTheme.typography.titleMedium) {
    val captionStyle = MaterialTheme.typography.bodySmall
    val measurer = rememberTextMeasurer()
    val gap = TvTokens.gutter * 2
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth <= gap
        val half = with(LocalDensity.current) { ((constraints.maxWidth - gap.roundToPx()) / 2).coerceAtLeast(1).toDp() }
        val halfConstraints = with(LocalDensity.current) { Constraints(maxWidth = half.roundToPx()) }
        fun fits(value: String, style: TextStyle): Boolean = !measurer.measure(AnnotatedString(value),
            style = style, softWrap = false, maxLines = 1, constraints = halfConstraints).hasVisualOverflow

        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap),
            verticalArrangement = Arrangement.spacedBy(14.dp), maxItemsInEachRow = 2) {
            for (cell in cells) {
                val wide = narrow || !fits(cell.label, captionStyle) || !fits(cell.value, valueStyle)
                Column(if (wide) Modifier.fillMaxWidth() else Modifier.width(half),
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    ReportCaption(cell.label)
                    Text(cell.value, style = valueStyle)
                }
            }
        }
    }
}

@Composable
private fun videoCells(report: PlaybackReport): List<ReportCell> {
    val width = report.facts.getValue(ReportField.VIDEO_WIDTH)
    val height = report.facts.getValue(ReportField.VIDEO_HEIGHT)
    val widthValue = (width.value as? ReportValue.Whole)?.number
    val heightValue = (height.value as? ReportValue.Whole)?.number
    val combined = when {
        width == ReportFact.Unknown && height == ReportFact.Unknown ->
            ReportCell(stringResource(R.string.player_resolution), stringResource(R.string.player_unknown))
        width.state == ReportState.EXACT && height.state == ReportState.EXACT && widthValue != null && heightValue != null &&
            width.association != null && width.association == height.association && width.source == height.source ->
            ReportCell(stringResource(R.string.player_resolution), stringResource(R.string.player_resolution_value, widthValue, heightValue))
        else -> null
    }
    return playbackReportVideoFields.mapNotNull { field ->
        when {
            combined != null && field == ReportField.VIDEO_WIDTH -> combined
            combined != null && field == ReportField.VIDEO_HEIGHT -> null
            field == ReportField.VIDEO_BITRATE_BPS -> report.videoBitrateField.let { factCell(it, report.facts.getValue(it)) }
            else -> factCell(field, report.facts.getValue(field))
        }
    }
}

@Composable
private fun factCell(field: ReportField, fact: ReportFact): ReportCell {
    val locale = LocalResources.current.configuration.locales[0]
    val value = fact.value
    val formatted = when (fact.state) {
        ReportState.EXACT, ReportState.LOWER_BOUND -> {
            val number = playbackReportNumber(field, checkNotNull(value), locale, lowerBound = fact.state == ReportState.LOWER_BOUND)
            val quantity = ((value as? ReportValue.Whole)?.number ?: 0).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val unit = when (field) {
                ReportField.TERMINAL_MEDIA_POSITION, ReportField.MEDIA_DURATION -> number
                ReportField.START_UP, ReportField.REBUFFERING_DURATION -> stringResource(R.string.player_seconds_value, number)
                ReportField.REBUFFERING_EVENTS -> if (fact.state == ReportState.LOWER_BOUND)
                    pluralStringResource(R.plurals.playback_history_event_count, quantity, number) else number
                ReportField.DROPPED_FRAMES -> if (fact.state == ReportState.LOWER_BOUND)
                    pluralStringResource(R.plurals.playback_history_frame_count, quantity, number) else number
                ReportField.VIDEO_WIDTH, ReportField.VIDEO_HEIGHT -> stringResource(R.string.playback_report_pixels, number)
                ReportField.VIDEO_FRAME_RATE -> stringResource(R.string.player_fps_value, number)
                ReportField.VIDEO_CODEC, ReportField.VIDEO_DYNAMIC_RANGE ->
                    number.localisedVideoLabel(stringResource(R.string.playback_dolby_vision))
                ReportField.VIDEO_BITRATE_BPS, ReportField.VIDEO_AUDIO_BITRATE_BPS, ReportField.VARIANT_AVERAGE_BPS, ReportField.VARIANT_PEAK_BPS ->
                    stringResource(R.string.player_mbps_value, number)
                ReportField.AUDIO_BITRATE_BPS -> stringResource(R.string.playback_report_kbps, number)
                ReportField.AUDIO_SAMPLE_RATE_HZ, ReportField.AUDIO_OUTPUT_SAMPLE_RATE_HZ ->
                    stringResource(R.string.player_khz_value, number)
                else -> number
            }
            if (fact.state == ReportState.LOWER_BOUND) stringResource(R.string.playback_history_at_least, unit) else unit
        }
        ReportState.UNKNOWN -> stringResource(R.string.player_unknown)
        ReportState.NOT_APPLICABLE -> stringResource(R.string.playback_history_not_applicable)
        ReportState.NOT_STARTED -> stringResource(R.string.playback_history_not_started)
        ReportState.INSUFFICIENT_DATA -> stringResource(R.string.player_insufficient)
    }
    val displayValue = if (field == ReportField.AUDIO_TRACK && fact.state == ReportState.EXACT &&
        fact.source == ReportSource.ORIGINAL_DECLARATION && value is ReportValue.Text)
        formatted.replace(Regex("(?:^| )#[0-9]+$"), "").ifBlank { stringResource(R.string.player_unknown) }
    else formatted
    return ReportCell(stringResource(field.reportLabel()), displayValue)
}

@Composable
private fun ReportNetworkEvidence(report: PlaybackReport, currentCdn: List<CurrentReportCdnGroup>?) {
    ReportCaption(stringResource(R.string.playback_report_cdn_providers))
    val locale = LocalResources.current.configuration.locales[0]
    val groups = currentCdn ?: remember(report.cdn) {
        report.cdnPairGroups().map { CurrentReportCdnGroup(it.first().provider, PlaybackCdnLocation(null, null), it) }
    }
    if (groups.isEmpty()) ReportCaption(stringResource(R.string.player_unknown))
    for ((index, group) in groups.withIndex()) {
        if (index != 0) ReportDivider()
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvTokens.gutter),
            verticalAlignment = Alignment.Top) {
            Text(cdnProviderLabel(group.provider), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.End) {
                val location = if (currentCdn == null) group.support.first().pop?.location(locale)
                    else group.location.label(locale).ifBlank { null }
                Text(location ?: stringResource(R.string.playback_history_location_unknown),
                    color = LocalPrestoColours.current.secondaryText)
                if (currentCdn != null && group.support.any { it.pop != null }) {
                    ReportCaption(stringResource(R.string.playback_report_native_delivery_pop))
                }
                if (group.estimated) ReportCaption(stringResource(R.string.playback_report_freeipapi_estimate))
            }
        }
        if (group.support.any { it.providerConfidence == EvidenceConfidence.CONFLICTING }) {
            ReportCaption(stringResource(R.string.playback_report_provider_confidence,
                stringResource(R.string.playback_report_confidence_conflicting)))
        }
    }
    ReportDivider()
    ReportFields(networkCells(report.network), MaterialTheme.typography.bodyLarge)
}

@Composable
internal fun cdnProviderLabel(provider: CdnProvider?): String = when (provider) {
    CdnProvider.APPLE -> "Apple"
    CdnProvider.FASTLY -> "Fastly"
    CdnProvider.AKAMAI -> "Akamai"
    null -> stringResource(R.string.player_unknown)
}

@Composable
private fun networkCells(network: ReportNetwork?): List<ReportCell> {
    val unknown = stringResource(R.string.player_unknown)
    val last = stringResource(R.string.playback_report_last_observed)
    val dnsTransport = when (network?.dnsTransport) {
        ReportDnsTransport.SYSTEM -> stringResource(R.string.player_dns_system)
        ReportDnsTransport.DOH -> "DoH"
        ReportDnsTransport.DOT -> "DoT"
        else -> network?.dnsTransport?.name
    }
    val networkType = when (network?.networkType) {
        ReportNetworkType.WIFI -> stringResource(R.string.bench_wifi)
        ReportNetworkType.ETHERNET -> stringResource(R.string.bench_ethernet)
        ReportNetworkType.OTHER -> stringResource(R.string.playback_other_audio)
        null -> null
    }
    val family: (ReportAddressFamily?) -> String? = { it?.let { if (it == ReportAddressFamily.IPV4) "IPv4" else "IPv6" } }
    val dns = listOfNotNull(network?.dnsService, dnsTransport, family(network?.dnsFamily)).distinct().joinToString(" · ")
    val connection = listOfNotNull(networkType, family(network?.socketFamily), network?.cdnPeer).joinToString(" · ")
    return listOf(
        ReportCell(stringResource(R.string.player_dns_service) + " · " + last, dns.ifEmpty { unknown }),
        ReportCell(stringResource(R.string.player_media_connection) + " · " + last, connection.ifEmpty { unknown }),
    )
}

@Composable
private fun ReportEventRow(event: ReportEvent) {
    val locale = LocalResources.current.configuration.locales[0]
    val unknown = stringResource(R.string.player_unknown)
    val position = event.positionUs?.let { playbackReportClock(it, locale) } ?: unknown
    val positionLabel = stringResource(R.string.playback_report_position) + " " + position
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(position, Modifier.widthIn(min = 64.dp, max = 100.dp).clearAndSetSemantics { contentDescription = positionLabel },
            style = MaterialTheme.typography.bodySmall, color = LocalPrestoColours.current.secondaryText)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(stringResource(event.kind.reportLabel()), style = MaterialTheme.typography.bodyLarge)
            val dolbyVision = stringResource(R.string.playback_dolby_vision)
            val previous = if (event.kind == ReportEventKind.VIDEO_QUALITY_CHANGED)
                event.previous?.localisedVideoLabel(dolbyVision) else event.previous
            val current = if (event.kind == ReportEventKind.VIDEO_QUALITY_CHANGED)
                event.current?.localisedVideoLabel(dolbyVision) else event.current
            val transition = if (previous != null || current != null)
                stringResource(R.string.player_event_transition, previous ?: unknown, current ?: unknown) else null
            val duration = event.durationUs?.let {
                stringResource(R.string.player_seconds_value, playbackReportDecimal(BigDecimal.valueOf(it, 6), locale))
            } ?: unknown.takeIf { event.kind == ReportEventKind.STARTED || event.kind == ReportEventKind.REBUFFERING }
            val interrupted = if (event.interrupted) stringResource(R.string.playback_history_interrupted) else null
            val error = event.errorCode?.let { stringResource(R.string.playback_report_error_code, it) }
            val detail = listOfNotNull(transition, duration, interrupted, error)
            if (detail.isNotEmpty()) ReportCaption(detail.joinToString(" · "))
        }
    }
}

private fun ReportField.reportLabel() = when (this) {
    ReportField.START_UP -> R.string.playback_history_start_up
    ReportField.REBUFFERING_EVENTS -> R.string.playback_report_rebuffering_count
    ReportField.REBUFFERING_DURATION -> R.string.playback_history_rebuffering_duration
    ReportField.DROPPED_FRAMES -> R.string.player_dropped_frames
    ReportField.VIDEO_QUALITY -> R.string.player_quality
    ReportField.VIDEO_WIDTH -> R.string.playback_report_width
    ReportField.VIDEO_HEIGHT -> R.string.playback_report_height
    ReportField.VIDEO_FRAME_RATE -> R.string.playback_report_frame_rate
    ReportField.VIDEO_DYNAMIC_RANGE -> R.string.playback_report_dynamic_range
    ReportField.VIDEO_CODEC -> R.string.playback_report_video_codec
    ReportField.VIDEO_PROFILE -> R.string.playback_report_profile
    ReportField.VIDEO_BITRATE_BPS -> R.string.player_video_bitrate
    ReportField.VIDEO_AUDIO_BITRATE_BPS -> R.string.player_video_audio_bitrate
    ReportField.VARIANT_AVERAGE_BPS -> R.string.playback_report_declared_average
    ReportField.VARIANT_PEAK_BPS -> R.string.playback_report_declared_peak
    ReportField.AUDIO_TRACK -> R.string.player_audio_track
    ReportField.AUDIO_LANGUAGE -> R.string.playback_report_audio_language
    ReportField.AUDIO_ROLE -> R.string.playback_report_audio_role
    ReportField.AUDIO_CODEC -> R.string.player_audio_format
    ReportField.AUDIO_PROFILE -> R.string.playback_report_profile
    ReportField.AUDIO_LAYOUT -> R.string.playback_report_input_layout
    ReportField.AUDIO_BITRATE_BPS -> R.string.player_audio_bitrate
    ReportField.AUDIO_SAMPLE_RATE_HZ -> R.string.playback_report_sample_rate
    ReportField.AUDIO_OUTPUT_MODE -> R.string.player_output_mode
    ReportField.AUDIO_OUTPUT_ENCODING -> R.string.playback_report_output_encoding
    ReportField.AUDIO_OUTPUT_LAYOUT -> R.string.playback_report_output_layout
    ReportField.AUDIO_OUTPUT_SAMPLE_RATE_HZ -> R.string.playback_report_output_sample_rate
    ReportField.TERMINAL_MEDIA_POSITION -> R.string.playback_report_position
    ReportField.MEDIA_DURATION -> R.string.playback_report_media_duration
}

private fun ReportEventKind.reportLabel() = when (this) {
    ReportEventKind.STARTED -> R.string.player_event_started
    ReportEventKind.REBUFFERING -> R.string.playback_report_rebuffering
    ReportEventKind.VIDEO_QUALITY_CHANGED -> R.string.player_event_quality
    ReportEventKind.AUDIO_TRACK_CHANGED -> R.string.playback_report_audio_track_changed
    ReportEventKind.AUDIO_FORMAT_CHANGED -> R.string.player_event_audio_format
    ReportEventKind.AUDIO_OUTPUT_CHANGED -> R.string.playback_report_audio_output_changed
    ReportEventKind.ENDED -> R.string.player_event_ended
    ReportEventKind.ERROR -> R.string.player_event_error
}
