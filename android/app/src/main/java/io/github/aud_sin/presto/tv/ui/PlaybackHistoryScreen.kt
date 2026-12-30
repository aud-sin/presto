package io.github.aud_sin.presto.tv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.playback.localisedVideoLabel
import io.github.aud_sin.presto.tv.playback.history.PlaybackHistoryRecord
import io.github.aud_sin.presto.tv.playback.history.PlaybackReport
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportOutcome
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportStore
import io.github.aud_sin.presto.tv.playback.history.ReportDnsTransport
import io.github.aud_sin.presto.tv.playback.history.ReportFact
import io.github.aud_sin.presto.tv.playback.history.ReportField
import io.github.aud_sin.presto.tv.playback.history.ReportState
import io.github.aud_sin.presto.tv.playback.history.ReportValue
import io.github.aud_sin.presto.tv.playback.history.cdnPairs
import io.github.aud_sin.presto.tv.tvResultScrolling
import java.io.IOException
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class PlaybackHistoryAction { VIEW_REPORT, DELETE, CLEAR }
private enum class HistoryMetricUnit { SECONDS, EVENTS, FRAMES }
private data class PlaybackRemoval(val record: PlaybackHistoryRecord?) {
    val action get() = if (record == null) PlaybackHistoryAction.CLEAR else PlaybackHistoryAction.DELETE
    val label get() = if (record == null) R.string.playback_history_clear else R.string.history_delete
    val message get() = if (record == null) R.string.playback_history_clear_confirm else R.string.history_delete_message
    val safeAction get() = R.string.bench_cancel_action
}

internal fun playbackHistoryGroups(records: List<PlaybackHistoryRecord>, zone: ZoneId): Map<LocalDate?, List<PlaybackHistoryRecord>> =
    records.groupBy { it.timestamp(zone)?.toLocalDate() }

internal fun playbackHistorySelection(previous: String?, before: List<PlaybackHistoryRecord>, after: List<PlaybackHistoryRecord>): String? {
    if (after.any { it.id == previous }) return previous
    val index = before.indexOfFirst { it.id == previous }.coerceAtLeast(0)
    return after.getOrNull(index)?.id ?: after.lastOrNull()?.id
}

private fun PlaybackHistoryRecord.timestamp(zone: ZoneId): ZonedDateTime? =
    report?.terminalUtcMs?.let { Instant.ofEpochMilli(it).atZone(zone) }

internal fun playbackReportReturnTarget(source: String, records: List<PlaybackHistoryRecord>): Pair<String?, Any> {
    val selected = playbackHistorySelection(source, emptyList(), records.filter { it.report != null })
    val focus = if (selected == source) PlaybackHistoryAction.VIEW_REPORT else selected ?: HistoryCategory.PLAYBACK
    return selected to focus
}

@Composable
internal fun PlaybackHistoryScreen(store: PlaybackReportStore, browsing: HistoryBrowsePane, navigation: PlaybackReportNavigation) {
    val mobile = LocalMobileCompatibility.current
    val mobileDetail = mobile && browsing.mobileDetailId != null
    BackHandler(enabled = mobileDetail) { browsing.closeMobileDetail() }
    val pageFocus = LocalTvPageFocus.current
    val resources = LocalResources.current
    val locale = resources.configuration.locales[0]
    val zone = ZoneId.systemDefault()
    val scope = rememberCoroutineScope()
    val deleteFocus = remember { FocusRequester() }
    val viewFocus = remember { FocusRequester() }
    val time = remember(locale) { DateTimeFormatter.ofPattern("HH:mm", locale) }
    val fullDate = remember(locale) { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.LONG, FormatStyle.SHORT).withLocale(locale) }
    var records by remember { mutableStateOf<List<PlaybackHistoryRecord>?>(null) }
    var readFailed by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<PlaybackRemoval?>(null) }
    var message by remember { mutableStateOf<Int?>(null) }
    var focusTarget by remember { mutableStateOf<Any?>(null) }
    val entries = records.orEmpty()
    val selected = entries.firstOrNull { it.id == browsing.selectedId }
    val groups = remember(entries, zone) { playbackHistoryGroups(entries, zone) }
    val indices = remember(groups) {
        groups.flatMap { (day, rows) -> listOf(day) + rows.map(PlaybackHistoryRecord::id) }
            .mapIndexedNotNull { index, item -> (item as? String)?.let { it to index } }.toMap()
    }

    LaunchedEffect(store) {
        val loaded = withContext(Dispatchers.IO) { store.readHistory() }
        records = loaded.orEmpty()
        readFailed = loaded == null
        val source = navigation.takeReturnToSource()
        if (source != null) {
            val (selection, focus) = playbackReportReturnTarget(source, loaded.orEmpty())
            browsing.selectedId = selection
            if (mobile && selection == source) browsing.selectRecord(source, mobile = true)
            else browsing.closeMobileDetail()
            focusTarget = focus
        } else if (loaded != null) {
            browsing.selectedId = playbackHistorySelection(browsing.selectedId, emptyList(), loaded)
        }
        browsing.retainMobileDetail(loaded.orEmpty().map { it.id })
    }
    LaunchedEffect(browsing.enterList, records) {
        if (browsing.enterList && records != null) {
            browsing.enterList = false
            focusTarget = browsing.selectedId?.takeIf(indices::containsKey)
                ?: entries.firstOrNull()?.id ?: HistoryCategory.PLAYBACK
        }
    }
    LaunchedEffect(focusTarget, entries) {
        val target = focusTarget ?: return@LaunchedEffect
        if (mobile) {
            focusTarget = null
            return@LaunchedEffect
        }
        if (target == PlaybackHistoryAction.VIEW_REPORT && selected?.report != null && pageFocus != null) {
            pageFocus.restorePlacedControl(target)
            focusTarget = null
            return@LaunchedEffect
        }
        indices[target]?.let { index ->
            if (browsing.list.layoutInfo.visibleItemsInfo.none { it.index == index }) browsing.list.scrollToItem(index)
            snapshotFlow { browsing.list.layoutInfo.visibleItemsInfo.any { it.index == index } }.first { it }
        }
        withFrameNanos { }
        if (pageFocus?.restoreControl(target) != true) pageFocus?.restoreControl(HistoryCategory.PLAYBACK)
        focusTarget = null
    }

    if (entries.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TvIcon(R.drawable.ic_history)
                BenchmarkHeading(stringResource(when {
                    readFailed -> R.string.history_read_failed
                    records == null -> R.string.history_loading
                    else -> R.string.playback_history_empty
                }))
                message?.let { BenchmarkNote(stringResource(it), warning = true) }
            }
        }
    } else BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 650.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val list: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (mobile) message?.let { BenchmarkNote(stringResource(it), warning = true) }
                LazyColumn(Modifier.weight(1f).fillMaxWidth().selectableGroup(), state = browsing.list,
                    contentPadding = PaddingValues(horizontal = if (mobile) 0.dp else 8.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((day, rows) in groups) {
                        item(key = "playback-day:$day") { PlaybackHistoryDate(day, zone) }
                        for (record in rows) item(key = record.id) {
                            val report = record.report
                            val label = report?.content?.programme ?: stringResource(record.problem?.label() ?: R.string.player_unknown)
                            val caption = report?.let {
                                val timestamp = record.timestamp(zone)?.let(time::format) ?: stringResource(R.string.player_unknown)
                                listOf(it.content.trailer, timestamp, stringResource(it.outcome.label())).joinToString(" · ")
                            }
                            val select = {
                                browsing.selectRecord(record.id, mobile)
                                message = null
                            }
                            if (mobile) PrestoSettingsRow(label, null, record.id, description = caption,
                                enabled = !removing && !opening, onClick = select)
                            else PrestoOption(label, record.id == browsing.selectedId, select, description = caption,
                                modifier = Modifier.focusProperties {
                                    if (wide && !removing) right = if (selected?.report != null) viewFocus else deleteFocus
                                }.trackTvFocus(record.id), minHeight = 58.dp, showSelectionIndicator = false)
                        }
                    }
                }
                BenchmarkAction(stringResource(R.string.playback_history_clear), { confirmation = PlaybackRemoval(null) },
                    Modifier.fillMaxWidth(), enabled = !removing && !opening,
                    focusId = PlaybackHistoryAction.CLEAR, minHeight = 36.dp, destructive = mobile)
            }
        }
        val summary: @Composable (Modifier) -> Unit = { modifier ->
            selected?.let { record ->
                key(record.id) {
                    Column(modifier.fillMaxWidth().padding(horizontal = if (mobile) 0.dp else 8.dp)
                        .then(if (mobile) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val facts = if (mobile) Modifier.fillMaxWidth() else Modifier.weight(1f).fillMaxWidth()
                            .tvResultScrolling(rememberScrollState(), focusWhenContentFits = false)
                        val content: @Composable () -> Unit = {
                            val report = record.report
                            if (report != null) {
                                PlaybackExperience(report, record.timestamp(zone)?.let(fullDate::format))
                            } else {
                                BenchmarkHeading(stringResource(record.problem?.label() ?: R.string.player_unknown))
                                SmallResultNote(stringResource(R.string.playback_history_invalid))
                            }
                            message?.let { BenchmarkNote(stringResource(it), warning = true) }
                        }
                        if (mobile) MobileFacts(content)
                        else Column(facts.padding(4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
                        if (record.report != null) {
                            BenchmarkAction(stringResource(R.string.playback_history_view), {
                                if (!opening && !removing) {
                                    opening = true
                                    scope.launch {
                                        try {
                                            val result = navigation.open(record.id) {
                                                browsing.selectedId == record.id && (!mobile || browsing.mobileDetailId == record.id)
                                            }
                                            if (result == PlaybackReportOpen.UNAVAILABLE && browsing.selectedId == record.id) {
                                                val fresh = withContext(Dispatchers.IO) { store.readHistory() }
                                                records = fresh.orEmpty()
                                                readFailed = fresh == null
                                                browsing.selectedId = playbackHistorySelection(record.id, entries, fresh.orEmpty())
                                                browsing.retainMobileDetail(fresh.orEmpty().map { it.id })
                                                message = R.string.playback_report_unavailable
                                                focusTarget = browsing.selectedId ?: HistoryCategory.PLAYBACK
                                            }
                                        } finally {
                                            opening = false
                                        }
                                    }
                                }
                            }, Modifier.fillMaxWidth().focusRequester(viewFocus)
                                .trackTvFocus(PlaybackHistoryAction.VIEW_REPORT, enabled = !removing, afterPlacement = true),
                                enabled = !removing)
                        }
                        BenchmarkAction(stringResource(R.string.history_delete), { confirmation = PlaybackRemoval(record) },
                            Modifier.fillMaxWidth().focusRequester(deleteFocus), enabled = !removing && !opening,
                            focusId = PlaybackHistoryAction.DELETE, minHeight = 36.dp, destructive = mobile)
                    }
                }
            }
        }
        if (mobile) {
            if (mobileDetail && selected != null) summary(Modifier.fillMaxSize())
            else list(Modifier.fillMaxSize())
        } else if (wide) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(30.dp)) {
                list(Modifier.weight(0.83f))
                summary(Modifier.weight(1f).onPreviewKeyEvent { event ->
                    if (event.key != Key.DirectionLeft) return@onPreviewKeyEvent false
                    if (event.type == KeyEventType.KeyDown) focusTarget = browsing.selectedId
                    true
                })
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                list(Modifier.weight(0.85f))
                summary(Modifier.weight(1f))
            }
        }
    }

    confirmation?.let { removal ->
        BenchmarkConfirm(if (removal.record == null) R.string.playback_history_clear_title else removal.label, removal.message, removal.label,
            dismiss = { confirmation = null; focusTarget = removal.action },
            onConfirm = {
                confirmation = null
                removing = true
                scope.launch {
                    try {
                        val (deleted, remaining) = withContext(Dispatchers.IO) {
                            val success = store.removeHistory(removal.record)
                            success to store.readHistory()
                        }
                        val visible = remaining ?: entries.filterNot { deleted && (removal.record == null || it.id == removal.record.id) }
                        if (remaining != null || deleted) {
                            browsing.selectedId = playbackHistorySelection(browsing.selectedId, entries, visible)
                            records = visible
                            browsing.retainMobileDetail(visible.map { it.id })
                        }
                        readFailed = remaining == null
                        message = when {
                            !deleted -> R.string.playback_history_delete_failed
                            remaining == null -> R.string.history_read_failed
                            else -> null
                        }
                        focusTarget = if (deleted) browsing.selectedId ?: HistoryCategory.PLAYBACK
                            else if (visible.isEmpty()) HistoryCategory.PLAYBACK else removal.action
                    } finally {
                        removing = false
                    }
                }
            }, dismissLabel = removal.safeAction, destructive = true)
    }
}

private fun PlaybackReportStore.readHistory(): List<PlaybackHistoryRecord>? = try {
    history()
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

private fun PlaybackReportStore.removeHistory(record: PlaybackHistoryRecord?): Boolean = try {
    if (record == null) clear() else delete(record)
} catch (_: IOException) {
    false
} catch (_: SecurityException) {
    false
}

@Composable
private fun PlaybackHistoryDate(day: LocalDate?, zone: ZoneId) {
    val locale = LocalResources.current.configuration.locales[0]
    val today = LocalDate.now(zone)
    SmallResultNote(when (day) {
        null -> stringResource(R.string.history_unknown_date)
        today -> stringResource(R.string.history_today)
        today.minusDays(1) -> stringResource(R.string.history_yesterday)
        else -> remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(locale) }.format(day)
    })
}

@Composable
private fun PlaybackExperience(report: PlaybackReport, date: String?) {
    val unknown = stringResource(R.string.player_unknown)
    BenchmarkHeading(stringResource(R.string.playback_history_experience))
    Text(report.content.programme, style = MaterialTheme.typography.titleLarge)
    Text(report.content.trailer, style = MaterialTheme.typography.bodyMedium)
    SmallResultNote(listOf(date ?: unknown, stringResource(report.outcome.label())).joinToString(" · "))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        HistoryMetric(R.string.playback_history_start_up, report.facts.getValue(ReportField.START_UP),
            Modifier.weight(1f), HistoryMetricUnit.SECONDS)
        HistoryMetric(R.string.playback_history_rebuffering, report.facts.getValue(ReportField.REBUFFERING_EVENTS),
            Modifier.weight(1f), HistoryMetricUnit.EVENTS)
    }
    HistoryFact(R.string.playback_history_rebuffering_duration,
        reportFact(report.facts.getValue(ReportField.REBUFFERING_DURATION), HistoryMetricUnit.SECONDS))
    HistoryFact(R.string.player_dropped_frames,
        reportFact(report.facts.getValue(ReportField.DROPPED_FRAMES), HistoryMetricUnit.FRAMES))
    val width = report.facts.getValue(ReportField.VIDEO_WIDTH)
    val height = report.facts.getValue(ReportField.VIDEO_HEIGHT)
    val pixelsWide = (width.value as? ReportValue.Whole)?.number
    val pixelsHigh = (height.value as? ReportValue.Whole)?.number
    val resolution = if (pixelsWide != null && pixelsHigh != null && width.association != null && width.association == height.association) {
        stringResource(R.string.player_resolution_value, pixelsWide, pixelsHigh)
    } else null
    val quality = report.text(ReportField.VIDEO_QUALITY)
    val video = quality ?: resolution ?: report.text(ReportField.VIDEO_CODEC)
        ?.localisedVideoLabel(stringResource(R.string.playback_dolby_vision))
    val audio = report.text(ReportField.AUDIO_TRACK) ?: report.text(ReportField.AUDIO_CODEC) ?: report.text(ReportField.AUDIO_LAYOUT)
    HistoryFact(R.string.playback_history_last_video, video ?: unknown)
    HistoryFact(R.string.playback_history_last_audio, audio ?: unknown)
    val dnsService = report.network?.dnsService
    HistoryFact(R.string.player_dns_service, dnsService ?: if (report.network?.dnsTransport == ReportDnsTransport.SYSTEM)
        stringResource(R.string.player_dns_system) else unknown)
    PlaybackHistoryCdn(report)
}

private fun PlaybackReport.text(field: ReportField): String? = (facts.getValue(field).value as? ReportValue.Text)?.text

@Composable
private fun PlaybackHistoryCdn(report: PlaybackReport) {
    val providerUnknown = stringResource(R.string.player_unknown)
    val locationUnknown = stringResource(R.string.playback_history_location_unknown)
    val locale = LocalResources.current.configuration.locales[0]
    val pairs = report.cdnPairs()
    if (pairs.isEmpty()) {
        HistoryFact(R.string.player_cdn_provider, providerUnknown)
        HistoryFact(R.string.playback_history_cdn_location, locationUnknown)
        return
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.player_cdn_provider), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Text(stringResource(R.string.playback_history_cdn_location), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
    }
    for (pair in pairs) {
        val geography = pair.pop?.location(locale)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(cdnProviderLabel(pair.provider), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            Text(geography ?: locationUnknown, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun HistoryMetric(label: Int, fact: ReportFact, modifier: Modifier, unit: HistoryMetricUnit) {
    Column(modifier.background(LocalPrestoColours.current.surface, TvTokens.cardShape).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SmallResultNote(stringResource(label))
        Text(reportFact(fact, unit), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun reportFact(fact: ReportFact, unit: HistoryMetricUnit): String {
    val numbers = benchmarkNumbers()
    val locale = LocalResources.current.configuration.locales[0]
    val seconds = remember(locale) { NumberFormat.getNumberInstance(locale).apply {
        minimumFractionDigits = 1
        maximumFractionDigits = 1
    } }
    val value = (fact.value as? ReportValue.Whole)?.number
    return when (fact.state) {
        ReportState.UNKNOWN -> stringResource(R.string.player_unknown)
        ReportState.NOT_APPLICABLE -> stringResource(R.string.playback_history_not_applicable)
        ReportState.NOT_STARTED -> stringResource(R.string.playback_history_not_started)
        ReportState.INSUFFICIENT_DATA -> stringResource(R.string.player_insufficient)
        ReportState.EXACT, ReportState.LOWER_BOUND -> {
            if (value == null) return stringResource(R.string.player_unknown)
            val quantity = value.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val formatted = when (unit) {
                HistoryMetricUnit.SECONDS -> stringResource(R.string.player_seconds_value, seconds.format(value / 1_000_000.0))
                HistoryMetricUnit.EVENTS -> pluralStringResource(R.plurals.playback_history_event_count, quantity, numbers.number(value))
                HistoryMetricUnit.FRAMES -> pluralStringResource(R.plurals.playback_history_frame_count, quantity, numbers.number(value))
            }
            if (fact.state == ReportState.LOWER_BOUND) stringResource(R.string.playback_history_at_least, formatted) else formatted
        }
    }
}

internal fun PlaybackReportOutcome.label() = when (this) {
    PlaybackReportOutcome.COMPLETED -> R.string.player_event_completed
    PlaybackReportOutcome.STOPPED -> R.string.playback_history_stopped
    PlaybackReportOutcome.SKIPPED_TO_END -> R.string.playback_history_skipped
    PlaybackReportOutcome.FAILED -> R.string.playback_history_failed
    PlaybackReportOutcome.INTERRUPTED -> R.string.playback_history_interrupted
}
