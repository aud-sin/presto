package io.github.aud_sin.presto.tv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.BenchmarkReportStore
import io.github.aud_sin.presto.tv.HistoryRecord
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.ReportProblem
import io.github.aud_sin.presto.tv.measurement.BenchmarkMode
import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.measurement.ReplayLimit
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportStore
import io.github.aud_sin.presto.tv.rememberBenchmarkDocuments
import io.github.aud_sin.presto.tv.tvResultScrolling
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class HistoryNavigation {
    var page by mutableStateOf<BenchmarkPageId?>(null)
        private set
    var details by mutableStateOf<ServiceDetails?>(null)
        private set

    fun results() { page = BenchmarkPageId.RESULTS }
    fun service(selection: ServiceDetails) {
        details = selection
        page = BenchmarkPageId.DETAILS
    }
    fun technical() { page = BenchmarkPageId.TECHNICAL }

    fun back() {
        page = when (page) {
            BenchmarkPageId.TECHNICAL -> BenchmarkPageId.DETAILS
            BenchmarkPageId.DETAILS -> BenchmarkPageId.RESULTS
            else -> null
        }
        if (page != BenchmarkPageId.DETAILS) details = null
    }
}

internal enum class HistoryRemoval(val label: Int, val message: Int, val title: Int = label) {
    RECORD(R.string.history_delete, R.string.history_delete_message),
    ALL(R.string.history_clear, R.string.history_clear_message, R.string.history_clear_title);

    val safeAction get() = R.string.bench_cancel_action
}

internal fun historySelection(previous: String?, before: List<HistoryRecord>, after: List<HistoryRecord>): String? {
    if (after.any { it.id == previous }) return previous
    val index = before.indexOfFirst { it.id == previous }.coerceAtLeast(0)
    return after.getOrNull(index)?.id ?: after.lastOrNull()?.id
}

internal fun historyGroups(records: List<HistoryRecord>, zone: ZoneId): Map<LocalDate?, List<HistoryRecord>> =
    records.groupBy { it.localTimestamp(zone)?.toLocalDate() }

private fun HistoryRecord.localTimestamp(zone: ZoneId): ZonedDateTime? =
    sequenceOf(result?.finished, result?.started).filterNotNull()
        .firstNotNullOfOrNull { runCatching { it.atZone(zone) }.getOrNull() }

private enum class HistoryAction { VIEW, REPLAY, EXPORT, DELETE, CLEAR, BENCHMARK, SUMMARY }

@Composable
internal fun HistoryScreen(
    catalogues: Catalogues?,
    navigation: HistoryNavigation,
    browsing: HistoryBrowsing,
    playbackReports: PlaybackReportStore,
    playbackReport: PlaybackReportNavigation,
    toBenchmark: () -> Unit,
    onReplay: (HistoryReplay.Ready) -> Int?,
) {
    LaunchedEffect(playbackReport.returnToSource) {
        if (playbackReport.returnToSource != null) browsing.select(HistoryCategory.PLAYBACK)
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (navigation.page == null && (!LocalMobileCompatibility.current || browsing.mobileDetailId == null)) {
            HistoryCategories(browsing)
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (browsing.category) {
                HistoryCategory.BENCHMARK -> BenchmarkHistoryScreen(catalogues, navigation, browsing.benchmark, toBenchmark, onReplay)
                HistoryCategory.PLAYBACK -> PlaybackHistoryScreen(playbackReports, browsing.playback, playbackReport)
            }
        }
    }
}

internal enum class HistoryCategory(val label: Int) {
    BENCHMARK(R.string.nav_benchmark), PLAYBACK(R.string.playback_history_category),
}

internal class HistoryBrowsePane {
    val list = LazyListState()
    var selectedId by mutableStateOf<String?>(null)
    var enterList by mutableStateOf(false)
    var mobileDetailId by mutableStateOf<String?>(null)
        private set

    fun selectRecord(id: String, mobile: Boolean) {
        selectedId = id
        if (mobile) mobileDetailId = id
    }

    fun closeMobileDetail() {
        mobileDetailId = null
    }

    fun retainMobileDetail(available: Collection<String>) {
        if (mobileDetailId !in available) closeMobileDetail()
    }
}

internal class HistoryBrowsing {
    var category by mutableStateOf(HistoryCategory.BENCHMARK)
        private set
    val benchmark = HistoryBrowsePane()
    val playback = HistoryBrowsePane()
    val mobileDetailId get() = when (category) {
        HistoryCategory.BENCHMARK -> benchmark.mobileDetailId
        HistoryCategory.PLAYBACK -> playback.mobileDetailId
    }

    fun select(next: HistoryCategory) {
        if (next == category) return
        benchmark.enterList = false
        playback.enterList = false
        benchmark.closeMobileDetail()
        playback.closeMobileDetail()
        category = next
    }

    fun requestListFocus() {
        when (category) {
            HistoryCategory.BENCHMARK -> benchmark.enterList = true
            HistoryCategory.PLAYBACK -> playback.enterList = true
        }
    }
}

@Composable
private fun HistoryCategories(browsing: HistoryBrowsing) {
    val benchmark = remember { FocusRequester() }
    val playback = remember { FocusRequester() }
    val mobile = LocalMobileCompatibility.current
    val categories: @Composable () -> Unit = {
        Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            for (category in HistoryCategory.entries) {
                val first = category == HistoryCategory.BENCHMARK
                PrestoChoice(browsing.category == category, { browsing.select(category) },
                    modifier = Modifier.focusRequester(if (first) benchmark else playback)
                        .trackTvFocus(category)
                        .focusProperties {
                            if (!first) left = benchmark
                            right = if (first) playback else FocusRequester.Cancel
                        }
                        .onPreviewKeyEvent { event ->
                            if (event.key != Key.DirectionDown) return@onPreviewKeyEvent false
                            if (event.type == KeyEventType.KeyDown) browsing.requestListFocus()
                            true
                        },
                    role = Role.Tab,
                    selectedContainer = LocalPrestoColours.current.surface,
                ) {
                    Row(Modifier.align(Alignment.Center).padding(horizontal = TvTokens.rowSpacing, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(category.label), style = MaterialTheme.typography.labelLarge)
                        if (browsing.category == category) TvIcon(R.drawable.ic_selected)
                    }
                }
            }
        }
    }
    if (mobile) Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        PageTitle(R.string.nav_history)
        MobileSegments(HistoryCategory.entries, browsing.category, { it.label }, Role.Tab, choose = browsing::select)
    } else Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
        PageTitle(R.string.nav_history, Modifier.weight(1f))
        categories()
    }
}

@Composable
private fun BenchmarkHistoryScreen(
    catalogues: Catalogues?,
    navigation: HistoryNavigation,
    browsing: HistoryBrowsePane,
    toBenchmark: () -> Unit,
    onReplay: (HistoryReplay.Ready) -> Int?,
) {
    val mobile = LocalMobileCompatibility.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val store = remember(context) { BenchmarkReportStore(context.filesDir) }
    val scope = rememberCoroutineScope()
    val listFocus = LocalTvPageFocus.current
    val childFocus = remember { historyResultPages.associateWith { TvPageFocus() } }
    val state = rememberSaveableStateHolder()
    val listState = browsing.list
    var records by remember { mutableStateOf<List<HistoryRecord>?>(null) }
    var selectedId by browsing::selectedId
    var focusTarget by remember { mutableStateOf<Any?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var removal by remember { mutableStateOf<HistoryRemoval?>(null) }
    var removing by remember { mutableStateOf(false) }
    var readFailed by remember { mutableStateOf(false) }
    var hasHistoryData by remember { mutableStateOf(false) }
    var confirmReplay by remember { mutableStateOf(false) }
    val documents = rememberBenchmarkDocuments(catalogues, onPlan = {}, message = { message = it })
    val entries = records.orEmpty()
    val selected = entries.firstOrNull { it.id == selectedId }
    val saved = selected?.result
    val result = remember(saved, catalogues) { saved?.let { ResultPresentation(it, catalogues) } }
    val replay = remember(selected, catalogues) { selected?.replay(catalogues) }
    val page = navigation.page
    val mobileDetail = mobile && browsing.mobileDetailId != null
    BackHandler(enabled = mobileDetail && page == null) { browsing.closeMobileDetail() }

    fun back() {
        navigation.back()
        if (!mobile && navigation.page == null) focusTarget = HistoryAction.VIEW
    }

    fun restoreAction(action: HistoryAction) {
        if (mobile) return
        if (page == null) focusTarget = action
        else scope.launch {
            withFrameNanos { }
            if (action == HistoryAction.EXPORT) childFocus.getValue(page).restoreControl(R.string.bench_export_report)
            else childFocus.getValue(page).restorePrevious()
        }
    }

    fun export() {
        selected?.let {
            message = null
            documents.exportReport(it.file) { restoreAction(HistoryAction.EXPORT) }
        }
    }

    LaunchedEffect(store) {
        try {
            val loaded = withContext(Dispatchers.IO) { store.history() }
            selectedId = historySelection(selectedId, emptyList(), loaded)
            records = loaded
            browsing.retainMobileDetail(loaded.map { it.id })
        } catch (_: IOException) {
            readFailed = true
            records = emptyList()
            browsing.closeMobileDetail()
        }
        hasHistoryData = records.orEmpty().isNotEmpty() || withContext(Dispatchers.IO) { store.hasHistoryData() }
        focusTarget = listFocus?.previousId ?: selectedId ?: HistoryAction.BENCHMARK
    }

    if (page == null) {
        val zone = ZoneId.systemDefault()
        val groups = remember(entries, zone) { historyGroups(entries, zone) }
        val indices = remember(groups) {
            groups.flatMap { (date, group) -> listOf(date) + group.map(HistoryRecord::id) }
                .mapIndexedNotNull { index, id -> (id as? String)?.let { it to index } }.toMap()
        }
        LaunchedEffect(focusTarget, entries) {
            val target = focusTarget ?: return@LaunchedEffect
            if (mobile) {
                focusTarget = null
                return@LaunchedEffect
            }
            val index = (target as? String)?.let(indices::get)
            if (index != null) {
                if (listState.layoutInfo.visibleItemsInfo.none { it.index == index }) listState.scrollToItem(index)
                snapshotFlow { listState.layoutInfo.visibleItemsInfo.any { it.index == index } }.first { it }
            }
            withFrameNanos { }
            if (listFocus?.restoreControl(target) != true) listFocus?.restore(selectedId)
            focusTarget = null
        }
        LaunchedEffect(browsing.enterList, records) {
            if (browsing.enterList && records != null) {
                browsing.enterList = false
                focusTarget = selectedId ?: HistoryAction.BENCHMARK
            }
        }
        state.SaveableStateProvider("history-list") {
            HistoryLayout(
                records = records, readFailed = readFailed, groups = groups, listState = listState, selected = selected,
                result = result, replay = replay, message = message, removing = removing || documents.exporting,
                hasHistoryData = hasHistoryData, mobileDetail = mobileDetail,
                select = { browsing.selectRecord(it.id, mobile); message = null },
                focusRecord = { focusTarget = selected?.id ?: entries.firstOrNull()?.id ?: HistoryAction.BENCHMARK },
                toBenchmark = toBenchmark,
                view = {
                    for (child in historyResultPages) {
                        state.removeState(child.name)
                        childFocus.getValue(child).reset()
                    }
                    navigation.results()
                },
                rerun = { confirmReplay = true },
                export = ::export,
                delete = { removal = HistoryRemoval.RECORD },
                clear = { removal = HistoryRemoval.ALL },
            )
        }
    } else if (result != null) {
        BackHandler { back() }
        key(page) {
            state.SaveableStateProvider(page.name) {
                val controls = childFocus.getValue(page)
                BenchmarkPage(null, null, remember { FocusRequester() }, controls, preferredFocus = when (page) {
                    BenchmarkPageId.RESULTS -> result.comparisons.firstOrNull()?.let { comparison ->
                        comparison.rows.firstOrNull()?.let(comparison::rowFocus)
                    } ?: R.string.bench_export_report
                    BenchmarkPageId.DETAILS -> R.string.bench_technical
                    else -> R.string.bench_back
                }) {
                    when (page) {
                        BenchmarkPageId.RESULTS -> BenchmarkResults(
                            result, { confirmReplay = true }, ::export, ::back,
                            showDetails = { details ->
                                controls.record(details.comparison.rowFocus(details.row))
                                for (child in historyResultPages.drop(1)) {
                                    state.removeState(child.name)
                                    childFocus.getValue(child).reset()
                                }
                                navigation.service(details)
                            },
                            notice = (replay as? HistoryReplay.Unavailable)?.let { stringResource(replayLimit(it.limit)) },
                            documentMessage = message, canRerun = replay is HistoryReplay.Ready, canExport = !documents.exporting,
                        )
                        BenchmarkPageId.DETAILS -> navigation.details?.let { details ->
                            BenchmarkDetails(result, details, technical = {
                                controls.record(R.string.bench_technical)
                                navigation.technical()
                            })
                        }
                        BenchmarkPageId.TECHNICAL -> navigation.details?.let { BenchmarkTechnical(result, it, ::back) }
                        else -> Unit
                    }
                }
            }
        }
    } else {
        LaunchedEffect(page) { navigation.back() }
    }

    removal?.let { action ->
        val clear = action == HistoryRemoval.ALL
        val invoke = if (clear) HistoryAction.CLEAR else HistoryAction.DELETE
        BenchmarkConfirm(
            action.title, action.message, action.label,
            dismiss = { removal = null; restoreAction(invoke) },
            onConfirm = {
                removal = null
                removing = true
                scope.launch {
                    try {
                        val (deleted, remaining, hasData) = withContext(Dispatchers.IO) {
                            val deleted = if (clear) store.clearHistory() else store.delete(listOfNotNull(selected))
                            Triple(deleted, store.history(), store.hasHistoryData())
                        }
                        selectedId = historySelection(selectedId, entries, remaining)
                        records = remaining
                        browsing.retainMobileDetail(remaining.map { it.id })
                        hasHistoryData = hasData
                        readFailed = false
                        message = if (deleted) null else resources.getString(R.string.history_delete_failed)
                        focusTarget = selectedId ?: HistoryAction.BENCHMARK
                    } catch (_: IOException) {
                        message = resources.getString(R.string.history_delete_failed)
                        focusTarget = invoke
                    } finally {
                        removing = false
                    }
                }
            },
            dismissLabel = action.safeAction, destructive = true,
        )
    }
    if (confirmReplay && replay is HistoryReplay.Ready) {
        val ordinary = replay as? HistoryReplay.Ready.Ordinary
        val transport = when (ordinary?.transport) {
            PhysicalPreference.WIFI -> stringResource(R.string.bench_wifi)
            PhysicalPreference.ETHERNET -> stringResource(R.string.bench_ethernet)
            null -> null
        }
        BenchmarkConfirm(
            R.string.history_rerun,
            if (ordinary == null) R.string.history_rerun_message else R.string.history_ordinary_rerun_message,
            R.string.bench_rerun,
            dismiss = { confirmReplay = false; restoreAction(HistoryAction.REPLAY) },
            onConfirm = {
                confirmReplay = false
                onReplay(replay)?.let {
                    message = resources.getString(it)
                    restoreAction(HistoryAction.REPLAY)
                }
            },
            dismissLabel = R.string.bench_cancel_action,
            messageArgument = transport,
            preferHorizontalActions = ordinary != null,
        )
    }
}

private val historyResultPages = listOf(BenchmarkPageId.RESULTS, BenchmarkPageId.DETAILS, BenchmarkPageId.TECHNICAL)

@Composable
private fun HistoryLayout(
    records: List<HistoryRecord>?,
    readFailed: Boolean,
    groups: Map<LocalDate?, List<HistoryRecord>>,
    listState: LazyListState,
    selected: HistoryRecord?,
    result: ResultPresentation?,
    replay: HistoryReplay?,
    message: String?,
    removing: Boolean,
    hasHistoryData: Boolean,
    mobileDetail: Boolean,
    select: (HistoryRecord) -> Unit,
    focusRecord: () -> Unit,
    toBenchmark: () -> Unit,
    view: () -> Unit,
    rerun: () -> Unit,
    export: () -> Unit,
    delete: () -> Unit,
    clear: () -> Unit,
) {
    if (records.isNullOrEmpty()) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(TvTokens.gutter),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvIcon(R.drawable.ic_history, Modifier.size(76.dp))
                    BenchmarkHeading(stringResource(when {
                        readFailed -> R.string.history_read_failed
                        records == null -> R.string.history_loading
                        else -> R.string.history_empty
                    }))
                    if (records != null && !readFailed) SmallResultNote(stringResource(R.string.history_empty_message))
                    message?.let { BenchmarkNote(it, warning = true) }
                    BenchmarkAction(stringResource(R.string.history_to_benchmark), toBenchmark, focusId = HistoryAction.BENCHMARK)
                    if (hasHistoryData) HistoryButton(
                        R.string.history_clear, HistoryAction.CLEAR, clear, enabled = !removing, height = 36,
                    )
                }
            }
        }
        return
    }
    val mobile = LocalMobileCompatibility.current
    val action = remember { FocusRequester() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 650.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val list: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (mobile) message?.let { BenchmarkNote(it, warning = true) }
                HistoryList(groups, listState, selected?.id, select, action.takeIf { wide && !removing }, Modifier.weight(1f),
                    enabled = !removing)
                HistoryButton(R.string.history_clear, HistoryAction.CLEAR, clear, enabled = !removing, height = 36)
            }
        }
        val summary: @Composable (Modifier) -> Unit = { modifier ->
            selected?.let {
                key(it.id) {
                    val actions: @Composable () -> Unit = {
                        if (result != null) {
                            HistoryButton(R.string.history_view, HistoryAction.VIEW, view, Modifier.focusRequester(action),
                                enabled = !removing)
                            HistoryButton(R.string.history_rerun, HistoryAction.REPLAY, rerun,
                                enabled = replay is HistoryReplay.Ready && !removing)
                            HistoryButton(R.string.bench_export_report, HistoryAction.EXPORT, export, enabled = !removing, height = 36)
                        }
                        HistoryButton(R.string.history_delete, HistoryAction.DELETE, delete,
                            if (result == null) Modifier.focusRequester(action) else Modifier,
                            enabled = !removing, height = 36)
                    }
                    if (mobile) {
                        Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            MobileFacts { HistorySummary(it, result, replay, message) }
                            actions()
                        }
                    } else {
                        val scroll = rememberScrollState()
                        BoxWithConstraints(modifier.padding(horizontal = 8.dp)) {
                            val actionsLimit = maxHeight * 0.62f
                            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f).fillMaxWidth()
                                    .trackTvFocus(HistoryAction.SUMMARY)
                                    .tvResultScrolling(scroll, focusWhenContentFits = false).padding(4.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    HistorySummary(it, result, replay, message)
                                }
                                Column(Modifier.fillMaxWidth().heightIn(max = actionsLimit).verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
                            }
                        }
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
                    if (event.type == KeyEventType.KeyDown) focusRecord()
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
}

@Composable
private fun HistoryList(
    groups: Map<LocalDate?, List<HistoryRecord>>,
    state: LazyListState,
    selected: String?,
    select: (HistoryRecord) -> Unit,
    right: FocusRequester?,
    modifier: Modifier,
    enabled: Boolean,
) {
    val mobile = LocalMobileCompatibility.current
    val locale = LocalResources.current.configuration.locales[0]
    val zone = ZoneId.systemDefault()
    val dateFormat = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(locale) }
    val timeFormat = remember(locale) { DateTimeFormatter.ofPattern("HH:mm", locale) }
    val today = LocalDate.now(zone)
    LazyColumn(modifier.fillMaxWidth().selectableGroup(), state = state,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = if (mobile) 0.dp else 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((date, records) in groups) {
            item(key = "day:$date") {
                val caption = when (date) {
                    null -> stringResource(R.string.history_unknown_date)
                    today -> stringResource(R.string.history_today)
                    today.minusDays(1) -> stringResource(R.string.history_yesterday)
                    else -> dateFormat.format(date)
                }
                SmallResultNote(caption)
            }
            for (record in records) {
                item(key = record.id) {
                    val timestamp = record.localTimestamp(zone)
                    val label = timestamp?.let(timeFormat::format) ?: stringResource(record.problem?.label() ?: R.string.bench_unknown)
                    val direction = if (right == null) Modifier else Modifier.focusProperties { this.right = right }
                    val caption = if (record.result == null) record.id else historyRecordCaption(record)
                    if (mobile) PrestoSettingsRow(label, null, record.id, description = caption, enabled = enabled) { select(record) }
                    else PrestoOption(label, record.id == selected, { select(record) },
                        description = caption, modifier = direction.trackTvFocus(record.id), minHeight = 58.dp, showSelectionIndicator = false)
                }
            }
        }
    }
}

@Composable
private fun historyRecordCaption(record: HistoryRecord): String {
    val result = requireNotNull(record.result)
    val count = result.profiles.size
    return listOf(
        pluralStringResource(R.plurals.history_dns_count, count, benchmarkNumbers().number(count)),
        result.families.joinToString("/") { "IPv$it" },
        stringResource(when (result.mode) {
            BenchmarkMode.STANDARD -> R.string.history_standard
            BenchmarkMode.QUICK -> R.string.bench_quick_mode
            null -> R.string.bench_unknown
        }),
        stringResource(savedStatus(result.status)),
    ).joinToString(" · ")
}

@Composable
private fun HistorySummary(record: HistoryRecord, result: ResultPresentation?, replay: HistoryReplay?, message: String?) {
    val report = record.result
    if (report == null || result == null) {
        BenchmarkHeading(stringResource(record.problem?.label() ?: R.string.bench_unknown))
        SmallResultNote(record.id)
        SmallResultNote(stringResource(R.string.history_unavailable_record))
        message?.let { BenchmarkNote(it, warning = true) }
        return
    }
    val locale = LocalResources.current.configuration.locales[0]
    val dateFormat = remember(locale) { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.LONG, FormatStyle.SHORT).withLocale(locale) }
    val unknown = stringResource(R.string.bench_unknown)
    val numbers = benchmarkNumbers()
    SmallResultNote(record.localTimestamp(ZoneId.systemDefault())?.let(dateFormat::format) ?: unknown)
    SmallResultNote(stringResource(savedStatus(report.status)))
    if (result.comparisons.size > 1) {
        SmallResultNote(stringResource(R.string.history_multiple_comparisons))
    }
    for (comparison in result.comparisons) {
        if (result.comparisons.size > 1) SmallResultNote(comparisonLabel(comparison.group, comparison.family))
        val leaders = comparison.leaders
        val caption = when {
            leaders.isEmpty() -> R.string.bench_no_comparable_result
            comparison.tiedFirst -> R.string.bench_joint_first
            comparison.rankedCount == 1 -> R.string.bench_one_service
            else -> R.string.bench_best_observed
        }
        val provisional = leaders.any { it.provisional }
        Text(listOfNotNull(stringResource(caption), stringResource(R.string.bench_provisional).takeIf { provisional })
            .joinToString(" · "), color = LocalPrestoColours.current.accent, style = MaterialTheme.typography.bodyMedium)
        if (leaders.isNotEmpty()) {
            for (leader in leaders) {
                val profile = result.profile(leader.profile)
                Text(serviceLabel(profile, leader.profile), style = MaterialTheme.typography.headlineMedium)
                comparisonProfileSuffix(result, profile, leader.profile)?.let { SmallResultNote(it) }
                val quick = report.mode == BenchmarkMode.QUICK
                val rateLabel = when (report.mode) {
                    BenchmarkMode.QUICK -> R.string.bench_range_completion
                    BenchmarkMode.STANDARD -> R.string.bench_on_time
                    null -> R.string.bench_unknown
                }
                val rate = when (report.mode) {
                    BenchmarkMode.QUICK -> leader.successRate
                    BenchmarkMode.STANDARD -> leader.onTimeRate
                    null -> null
                }
                MetricPair(stringResource(rateLabel), resultRate(rate),
                    stringResource(if (quick) R.string.bench_quick_goodput else R.string.bench_speed), resultSpeed(leader))
            }
        }
    }
    if (result.comparisons.isEmpty()) SmallResultNote(stringResource(R.string.bench_no_comparable_result))
    HistoryFact(R.string.bench_elapsed, report.elapsedSeconds?.let {
        stringResource(R.string.bench_elapsed_value, numbers.number(it))
    } ?: unknown)
    HistoryFact(R.string.history_http_bodies_read, report.bytes?.let(numbers::bytes) ?: unknown)
    val material = result.materialTitles(programmeUsesChinese())
    if (material.isNotEmpty()) HistoryFact(R.string.bench_material, material.joinToString(" · "))
    HistoryFact(R.string.bench_network, report.route?.let { route ->
        when (route.substringAfter("selected_android_network · ").substringBefore(" · ")) {
            "Wi-Fi" -> stringResource(R.string.bench_wifi)
            "Ethernet" -> stringResource(R.string.bench_ethernet)
            else -> route
        }
    } ?: unknown)
    (replay as? HistoryReplay.Unavailable)?.let { SmallResultNote(stringResource(replayLimit(it.limit))) }
    message?.let { BenchmarkNote(it, warning = true) }
}

@Composable
internal fun HistoryFact(label: Int, value: String) {
    if (LocalMobileCompatibility.current) {
        MobilePair(
            { Text(stringResource(label), color = LocalPrestoColours.current.secondaryText,
                style = MaterialTheme.typography.bodySmall) },
            { Text(value, style = MaterialTheme.typography.bodyMedium) },
        )
        return
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(label), Modifier.weight(1f), color = LocalPrestoColours.current.secondaryText,
            style = MaterialTheme.typography.bodySmall)
        Text(value, Modifier.weight(1f), textAlign = TextAlign.End, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun HistoryButton(
    label: Int,
    id: HistoryAction,
    action: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    height: Int = 46,
) {
    BenchmarkAction(stringResource(label), action, modifier.fillMaxWidth(), enabled, id, minHeight = height.dp,
        destructive = LocalMobileCompatibility.current && (id == HistoryAction.DELETE || id == HistoryAction.CLEAR))
}

internal fun ReportProblem.label() = when (this) {
    ReportProblem.CORRUPT -> R.string.history_corrupt
    ReportProblem.UNSUPPORTED -> R.string.history_unsupported
    ReportProblem.UNREADABLE -> R.string.history_read_failed
}

private fun replayLimit(limit: ReplayLimit) = when (limit) {
    ReplayLimit.ORDINARY_SELECTION -> R.string.history_ordinary_unrecoverable
    ReplayLimit.NO_PLAN -> R.string.history_plan_missing
    ReplayLimit.SETTINGS -> R.string.history_settings_incompatible
    ReplayLimit.SHARED_BUDGET -> R.string.history_shared_budget_unavailable
    ReplayLimit.PROFILES -> R.string.history_profiles_incompatible
    ReplayLimit.NETWORK -> R.string.history_network_unavailable
    ReplayLimit.PROGRAMME -> R.string.history_programme_unavailable
}
