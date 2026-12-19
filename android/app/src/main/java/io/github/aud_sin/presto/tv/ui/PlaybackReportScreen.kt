package io.github.aud_sin.presto.tv.ui

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.playback.history.PlaybackReport
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportSave
import io.github.aud_sin.presto.tv.playback.CurrentPlaybackReport
import io.github.aud_sin.presto.tv.playback.FormalPlayRejection
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun PlaybackReportHost(navigation: PlaybackReportNavigation) {
    val id = navigation.recordId ?: return
    val removed by navigation.removedRecords.collectAsState()
    LaunchedEffect(id, removed) { navigation.retireRemovedRecord() }
    val scroll = remember(id) { ScrollState(0) }
    var reading by remember(id) { mutableStateOf(true) }
    val report = navigation.visibleReport.takeUnless { id in removed }

    BackHandler { navigation.leave() }
    if (report != null) {
        PlaybackReportScreen(report, scroll, reading, { reading = it }, navigation::leave)
    } else {
        val colours = LocalPrestoColours.current
        Column(Modifier.fillMaxSize().background(colours.background)) {}
    }
}

@Composable
internal fun CurrentPlaybackReportHost(current: CurrentPlaybackReport, againLabel: Int?, again: () -> Unit,
    rejection: FormalPlayRejection?, leave: () -> Unit) {
    val scroll = remember(current) { ScrollState(0) }
    var reading by remember(current) { mutableStateOf(true) }
    val save by current.saveResult.collectAsState()
    val evidence = current.cdnEvidence
    val cdn by produceState(evidence?.let(::currentReportCdnGroups), current) {
        val changes = evidence?.validityChanges ?: return@produceState
        while (true) {
            val revision = changes.value
            val nextExpiry = evidence.nextExpiryMs()
            value = currentReportCdnGroups(evidence)
            if (nextExpiry == null) changes.first { it != revision }
            else withTimeoutOrNull(nextExpiry.coerceIn(1L, 60_000L)) { changes.first { it != revision } }
        }
    }
    BackHandler(onBack = leave)
    PlaybackReportScreen(current.report, scroll, reading, { reading = it }, leave,
        backLabel = R.string.playback_session_back_to_setup,
        retrySaving = (current::retry).takeIf { save == PlaybackReportSave.FAILED },
        againLabel = againLabel, again = again, rejection = rejection, currentCdn = cdn)
}

@Composable
private fun PlaybackReportScreen(
    report: PlaybackReport,
    scroll: ScrollState,
    reading: Boolean,
    onFocus: (reading: Boolean) -> Unit,
    leave: () -> Unit,
    backLabel: Int = R.string.playback_report_back,
    retrySaving: (() -> Unit)? = null,
    againLabel: Int? = null,
    again: () -> Unit = {},
    rejection: FormalPlayRejection? = null,
    currentCdn: List<CurrentReportCdnGroup>? = null,
) {
    val colours = LocalPrestoColours.current
    val reader = remember { FocusRequester() }
    val footer = remember { FocusRequester() }
    val retry = remember { FocusRequester() }
    val restart = remember { FocusRequester() }
    val initialReading = remember { reading }
    val input = remember { PlaybackReportInput() }
    var readerFocused by remember { mutableStateOf(false) }
    var footerFocused by remember { mutableStateOf(false) }
    var retryFocused by remember { mutableStateOf(false) }
    var restartFocused by remember { mutableStateOf(false) }
    val step = with(LocalDensity.current) { 128.dp.toPx() }
    val readingLabel = stringResource(R.string.playback_report_reading)
    val borderColour = if (readerFocused) colours.secondaryText else Color.Transparent
    BoxWithConstraints(Modifier.fillMaxSize().background(colours.background).safeDrawingPadding()) {
        val horizontal = (maxWidth * .06f).coerceIn(16.dp, 72.dp)
        val vertical = (maxHeight * .052f).coerceIn(12.dp, 44.dp)
        Column(
            Modifier.fillMaxSize().padding(horizontal = horizontal, vertical = vertical)
                .onPreviewKeyEvent { event ->
                    val native = event.nativeKeyEvent
                    val key = native.reportKey() ?: return@onPreviewKeyEvent false
                    val button = PlaybackReportInput.Button(native.deviceId, native.keyCode, key)
                    val delegate = retryFocused || restartFocused && key != PlaybackReportKey.BACK ||
                        footerFocused && (retrySaving != null && key == PlaybackReportKey.UP ||
                            againLabel != null && key == PlaybackReportKey.RIGHT)
                    if (delegate && !input.owns(button, native.downTime)) {
                        return@onPreviewKeyEvent false
                    }
                    val fromReading = !footerFocused
                    val command = when (native.action) {
                        KeyEvent.ACTION_DOWN -> input.down(button, native.downTime, native.repeatCount > 0,
                            fromReading, atBottom = !scroll.canScrollForward)
                        KeyEvent.ACTION_UP -> input.up(button, native.downTime, native.isCanceled, fromReading)
                        else -> null
                    }
                    when (command) {
                        PlaybackReportCommand.SCROLL_UP -> scroll.dispatchRawDelta(-step)
                        PlaybackReportCommand.SCROLL_DOWN -> scroll.dispatchRawDelta(step)
                        PlaybackReportCommand.READING -> reader.requestFocus()
                        PlaybackReportCommand.FOOTER -> if (retrySaving == null) footer.requestFocus() else retry.requestFocus()
                        PlaybackReportCommand.LEAVE -> leave()
                        null -> Unit
                    }
                    true
                },
            verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
        ) {
            PageTitle(R.string.playback_report_title)
            Column(Modifier.weight(1f).fillMaxWidth()
                .reportScrollIndicator(scroll, colours)
                .border(2.dp, borderColour, TvTokens.cardShape)
                .focusRequester(reader)
                .then(if (initialReading) Modifier.focusOnFirstPlacement(reader) else Modifier)
                .onFocusChanged {
                    readerFocused = it.isFocused
                    if (it.isFocused) onFocus(true)
                }
                .focusProperties {
                    left = FocusRequester.Cancel
                    right = FocusRequester.Cancel
                }
                .semantics { contentDescription = readingLabel; isTraversalGroup = true }
                .focusable()
                .padding(6.dp)
                .verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
            ) { PlaybackReportContent(report, currentCdn) }
            if (retrySaving != null) {
                Text(stringResource(R.string.playback_session_save_failed), color = colours.secondaryText)
                PrestoButton({
                    footer.requestFocus()
                    retrySaving()
                }, Modifier.fillMaxWidth().focusRequester(retry)
                    .onFocusChanged { retryFocused = it.isFocused }
                    .focusProperties { up = reader; down = footer }) {
                    Text(stringResource(R.string.playback_session_retry_saving))
                }
            }
            if (rejection != null) Text(stringResource(formalPlayRejectionLabel(rejection)), color = colours.secondaryText)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
                PrestoButton(leave, Modifier.weight(1f).focusRequester(footer)
                    .focusProperties {
                        if (retrySaving != null) up = retry
                        if (againLabel != null) right = restart
                    }
                    .then(if (!initialReading) Modifier.focusOnFirstPlacement(footer) else Modifier)
                    .onFocusChanged {
                        footerFocused = it.isFocused
                        if (it.isFocused) onFocus(false)
                    },
                    minHeight = 41.dp, followFocusTarget = true) {
                    Text(stringResource(backLabel))
                }
                if (againLabel != null) PrestoButton(again, Modifier.weight(1f).focusRequester(restart)
                    .focusProperties { left = footer; up = if (retrySaving == null) reader else retry }
                    .onFocusChanged { restartFocused = it.isFocused }, minHeight = 41.dp, followFocusTarget = true) {
                    Text(stringResource(againLabel))
                }
            }
        }
    }
}

private fun Modifier.reportScrollIndicator(scroll: ScrollState, colours: PrestoColours) = drawBehind {
    val extent = scroll.maxValue
    if (extent <= 0 || extent == Int.MAX_VALUE || size.height <= 0f) return@drawBehind
    val width = 3.dp.toPx()
    val corner = CornerRadius(width / 2)
    val height = (size.height * size.height / (size.height + extent)).coerceIn(minOf(22.dp.toPx(), size.height), size.height)
    val x = size.width + 5.dp.toPx()
    val y = (size.height - height) * (scroll.value.toFloat() / extent)
    drawRoundRect(colours.secondaryText.copy(alpha = .20f), Offset(x, 0f), Size(width, size.height), corner)
    drawRoundRect(colours.secondaryText.copy(alpha = .70f), Offset(x, y), Size(width, height), corner)
}

private fun KeyEvent.reportKey() = when (keyCode) {
    KeyEvent.KEYCODE_DPAD_UP -> PlaybackReportKey.UP
    KeyEvent.KEYCODE_DPAD_DOWN -> PlaybackReportKey.DOWN
    KeyEvent.KEYCODE_DPAD_LEFT -> PlaybackReportKey.LEFT
    KeyEvent.KEYCODE_DPAD_RIGHT -> PlaybackReportKey.RIGHT
    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> PlaybackReportKey.OK
    KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> PlaybackReportKey.BACK
    else -> null
}
