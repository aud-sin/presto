package io.github.aud_sin.presto.tv.playback

import android.content.res.Resources
import android.os.SystemClock
import android.view.Window
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import androidx.media3.common.util.UnstableApi
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.playback.setup.AutomaticSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.PlaybackMediaPolicy
import io.github.aud_sin.presto.tv.playback.setup.SetupAudioOption
import io.github.aud_sin.presto.tv.playback.setup.SetupMediaRequest
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoOption
import io.github.aud_sin.presto.tv.ui.DarkColours
import io.github.aud_sin.presto.tv.ui.LightColours
import io.github.aud_sin.presto.tv.ui.TvTokens
import io.github.aud_sin.presto.tv.ui.SetupMediaNumbers
import io.github.aud_sin.presto.tv.ui.LocalMobileCompatibility
import io.github.aud_sin.presto.tv.ui.mobileTap
import io.github.aud_sin.presto.tv.ui.audioRows
import io.github.aud_sin.presto.tv.ui.summary
import io.github.aud_sin.presto.tv.ui.videoRows
import java.util.IdentityHashMap
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal data class PlaybackUnits(val scale: Float) {
    fun dp(value: Float) = (value * scale).dp
    fun type(size: Float, line: Float, weight: FontWeight = FontWeight.Normal) =
        TvTokens.typography.bodySmall.copy(fontSize = (size * scale).sp, lineHeight = (line * scale).sp, fontWeight = weight)
}

@Composable
internal fun PreparingPlaybackPlayer(programme: String, preview: String, stop: () -> Unit) {
    MobilePlaybackFullscreen()
    val mobile = LocalMobileCompatibility.current
    BackHandler(onBack = stop)
    PlaybackPicture(null) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
            val units = PlaybackUnits(if (mobile) .85f else minOf(maxWidth.value / 960f, maxHeight.value / 540f))
            PlaybackPreparingLabel(units, Modifier.align(Alignment.Center))
            if (mobile) MobilePlaybackControl(units, MobilePlaybackIcon.CLOSE, R.string.mobile_stop,
                modifier = Modifier.align(Alignment.TopStart).padding(start = 8.dp), onClick = stop)
            PlaybackTitles(units, programme, preview, Modifier.align(Alignment.BottomStart)
                .fillMaxWidth().padding(horizontal = units.dp(40f), vertical = units.dp(25f)))
        }
    }
}

@Composable
internal fun PlaybackPreparingLabel(units: PlaybackUnits, modifier: Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(units.dp(10f)),
        verticalAlignment = Alignment.CenterVertically) {
        WaitingSpokes(units, 1f)
        Text(stringResource(R.string.player_preparing), color = playbackWhite, style = units.type(16f, 22f))
    }
}

/** Renders an existing Attempt. The host retains admission, creation, termination and terminal routing. */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun PlaybackPlayer(
    native: NativePlaybackAttempt,
    interaction: PlaybackInteraction,
    programme: String,
    preview: String,
    dns: DnsSelection,
    failureActions: (@Composable () -> Unit)? = null,
) {
    val mobile = LocalMobileCompatibility.current
    MobilePlaybackFullscreen()
    val state = native.attempt.state.collectAsState()
    val overlay by interaction.overlay.collectAsState()
    val selection by (native.runtimeSelection ?: noRuntimeSelection).collectAsState()
    val subtitles by (native.subtitles?.state ?: noSubtitles).collectAsState()
    val selectionNumbers = remember(native) { SetupMediaNumbers() }
    val live by remember(state) {
        derivedStateOf(structuralEqualityPolicy()) { state.value.let { it.terminal == null && it.failure == null } }
    }
    val preparing by remember(state) {
        derivedStateOf(structuralEqualityPolicy()) { state.value.let { it.firstFrame == null && it.intentPlaying } }
    }
    val interactive = failureActions == null && live
    val diagnostics = overlay.region == PlaybackRegion.DIAGNOSTICS
    val controls = overlay.region != PlaybackRegion.PICTURE && !diagnostics
    val selectionLayer = overlay.region in setOf(PlaybackRegion.SELECTOR, PlaybackRegion.RECOVERY)
    val focus = remember { FocusRequester() }
    val focusTarget = Modifier.focusRequester(focus).focusable()

    BackHandler(enabled = failureActions == null) {
        if (interactive) {
            if (mobile) interaction.touchBack() else interaction.systemBack()
        }
    }
    LaunchedEffect(interaction) { native.attempt.state.collect { interaction.observe() } }
    LaunchedEffect(interaction, native) { native.runtimeSelection?.collect { interaction.observe() } }
    LaunchedEffect(interaction, native) { native.subtitles?.state?.collect { interaction.observe() } }
    LaunchedEffect(native, interactive) {
        if (!interactive) return@LaunchedEffect
        while (true) {
            native.attempt.refreshPosition()
            delay(200)
        }
    }
    LaunchedEffect(interaction, overlay.hideAtMs, mobile) {
        if (mobile) return@LaunchedEffect
        val deadline = overlay.hideAtMs ?: return@LaunchedEffect
        delay((deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
        interaction.expire(deadline)
    }
    LaunchedEffect(interaction, overlay.region, interactive) {
        if (!interactive || overlay.region != PlaybackRegion.PREVIEW) return@LaunchedEffect
        while (true) {
            delay(50)
            interaction.advancePreview()
        }
    }
    val focusPage = overlay.page.takeIf { overlay.region in setOf(PlaybackRegion.ENTRIES, PlaybackRegion.DIAGNOSTICS) }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(interaction, overlay.region, focusPage, overlay.eventsVisit.card, overlay.circle,
        overlay.selectionVisit?.focused, overlay.keepPreviousFocused, interactive, windowFocused) {
        if (!mobile && interactive && windowFocused && overlay.region != PlaybackRegion.SELECTOR) focus.requestFocus()
    }

    var buffer by remember(native) { mutableStateOf<PlaybackBufferSample?>(null) }
    var speed by remember(native) { mutableStateOf<PlaybackDownloadSpeed?>(null) }
    val showMetrics = overlay.hud || (diagnostics && overlay.page == PlaybackPage.OVERVIEW)
    LaunchedEffect(native, interactive, showMetrics) {
        if (!interactive || !showMetrics) return@LaunchedEffect
        while (true) {
            val sample = native.attempt.state.value
            buffer = PlaybackBufferSample(sample.positionRevision, sample.bufferedDurationMs)
            speed = withContext(Dispatchers.Default) { native.downloadSpeed() }
            delay(1_000)
        }
    }
    // Withdraw an invalid sample immediately while keeping the ordinary one-second display cadence.
    val displayedBuffer by remember(state) { derivedStateOf(structuralEqualityPolicy()) { buffer?.current(state.value) } }
    var delivery by remember(native) { mutableStateOf<PlaybackNetworkReadout?>(null) }
    var lastNetworkPublication by remember(native) { mutableStateOf<Long?>(null) }
    val showNetwork = diagnostics && overlay.page == PlaybackPage.NETWORK
    LaunchedEffect(native, interactive, showNetwork) {
        if (!interactive || !showNetwork) return@LaunchedEffect
        while (true) {
            lastNetworkPublication?.let { delay((it + 1_000 - SystemClock.elapsedRealtime()).coerceAtLeast(0)) }
            delivery = withContext(Dispatchers.Default) { native.networkEvidence.networkReadout() }
            lastNetworkPublication = SystemClock.elapsedRealtime()
        }
    }

    if (mobile && failureActions == null) {
        val availableCircles = PlaybackCircleIcon.entries.filterTo(mutableSetOf(), interaction::circleEnabled)
        MobilePlaybackViewport(native, interaction, programme, preview, state, overlay, subtitles, availableCircles,
            interactive, preparing,
            diagnosticsContent = { units ->
                PlaybackDiagnostics(units, overlay.page, state, displayedBuffer, speed, dns, delivery, Modifier,
                    false, overlay.eventsVisit, showTabs = false)
            },
            hud = { units, modifier -> PlaybackHud(units, state, displayedBuffer, speed, modifier) },
            trackSelection = { units ->
                if (interactive && selectionLayer) PlaybackSelectionLayer(units, native, interaction, overlay,
                    selection, subtitles, selectionNumbers, focus, Modifier, Modifier, dismiss = interaction::touchBack)
            },
        )
        return
    }

    val timelineAlpha = remember { Animatable(0f) }
    val controlsAlpha = remember { Animatable(0f) }
    val diagnosticAlpha = remember { Animatable(0f) }
    val ordinaryScrim = remember { Animatable(0f) }
    val expandedScrim = remember { Animatable(0f) }
    val diagnosticOffset = remember { Animatable(32f) }
    val fadingControls by remember { derivedStateOf(structuralEqualityPolicy()) { timelineAlpha.value > 0f || controlsAlpha.value > 0f } }
    val fadingDiagnostics by remember { derivedStateOf(structuralEqualityPolicy()) { diagnosticAlpha.value > 0f } }
    var lastControls by remember { mutableStateOf(overlay) }
    var lastDiagnostics by remember { mutableStateOf(overlay) }
    SideEffect {
        if (controls) lastControls = overlay
        if (diagnostics) lastDiagnostics = overlay
    }
    LaunchedEffect(controls, diagnostics, interactive) {
        if (!interactive) return@LaunchedEffect
        coroutineScope {
            when {
                diagnostics -> {
                    launch { timelineAlpha.animateTo(0f, tween(100)) }
                    launch { controlsAlpha.animateTo(0f, tween(100)) }
                    launch { ordinaryScrim.animateTo(0f, tween(550, easing = LinearEasing)) }
                    launch { expandedScrim.animateTo(1f, tween(550, easing = LinearEasing)) }
                    launch { diagnosticAlpha.animateTo(1f, tween(180, delayMillis = 70)) }
                    launch { diagnosticOffset.animateTo(0f, tween(480, delayMillis = 70, easing = LinearOutSlowInEasing)) }
                }
                controls && (diagnosticAlpha.value > 0f || expandedScrim.value > 0f) -> {
                    launch { diagnosticAlpha.animateTo(0f, tween(300)) }
                    launch { diagnosticOffset.animateTo(32f, tween(300)) }
                    launch { expandedScrim.animateTo(0f, tween(300)) }
                    launch { ordinaryScrim.animateTo(1f, tween(300)) }
                    launch { timelineAlpha.animateTo(1f, tween(300)) }
                    launch { controlsAlpha.animateTo(1f, tween(300)) }
                }
                controls -> {
                    val time = (300 * (1f - timelineAlpha.value)).roundToInt()
                    launch { ordinaryScrim.animateTo(1f, tween(time, easing = playbackEase)) }
                    timelineAlpha.animateTo(1f, tween(time, easing = playbackEase))
                    val gap = if (controlsAlpha.value == 0f) 50 else 0
                    controlsAlpha.animateTo(1f, tween((250 * (1f - controlsAlpha.value)).roundToInt(),
                        delayMillis = gap, easing = LinearEasing))
                }
                else -> {
                    val time = (300 * maxOf(ordinaryScrim.value, expandedScrim.value, controlsAlpha.value,
                        timelineAlpha.value, diagnosticAlpha.value)).roundToInt()
                    launch { timelineAlpha.animateTo(0f, tween(time, easing = playbackEase)) }
                    launch { controlsAlpha.animateTo(0f, tween(time, easing = playbackEase)) }
                    launch { diagnosticAlpha.animateTo(0f, tween(time, easing = playbackEase)) }
                    launch { ordinaryScrim.animateTo(0f, tween(time, easing = playbackEase)) }
                    launch { expandedScrim.animateTo(0f, tween(time, easing = playbackEase)) }
                    launch { diagnosticOffset.snapTo(32f) }
                }
            }
        }
    }

    PlaybackPicture(native.presentation, subtitleCues = native.subtitles?.cues,
        subtitleControlsInset = if (controls) .25f else 0f) {
        PlaybackScrim(ordinaryScrim.asState(), expandedScrim.asState())
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
            val units = PlaybackUnits(if (mobile) .85f else minOf(maxWidth.value / 960f, maxHeight.value / 540f))
            val margin = if (mobile) 12.dp else units.dp(40f)
            val density = LocalDensity.current
            var controlsHeight by remember { mutableStateOf(0.dp) }
            if (interactive && !diagnostics && preparing) {
                PlaybackPreparingLabel(units, Modifier.align(Alignment.Center))
            }
            if (overlay.region == PlaybackRegion.PICTURE && interactive) {
                val showControls = stringResource(R.string.mobile_show_controls)
                Box(Modifier.fillMaxSize().then(if (mobile) Modifier.mobileTap(interaction::showTouchControls)
                    .semantics { contentDescription = showControls; role = Role.Button } else focusTarget))
            }
            if (controls || fadingControls) {
                val actionable = controls && interactive && !selectionLayer
                val presented = if (controls) overlay else lastControls
                val controlsAccessible = actionable && overlay.region != PlaybackRegion.PREVIEW
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .then(if (mobile) Modifier.heightIn(max = maxHeight).verticalScroll(rememberScrollState()) else Modifier)
                    .onSizeChanged { controlsHeight = with(density) { it.height.toDp() } }.padding(horizontal = margin)
                    .padding(bottom = units.dp(25f)).then(if (actionable) Modifier else playbackSemanticsHidden)) {
                    val leading = if (overlay.region == PlaybackRegion.CIRCLES && actionable) focusTarget else Modifier
                    PlaybackControlTop(units, programme, preview, presented, leading, interaction::circleEnabled,
                        subtitles,
                        interaction::activateCircle.takeIf { controlsAccessible },
                        Modifier.graphicsLayer { alpha = controlsAlpha.value }
                            .then(if (controlsAccessible) Modifier else playbackSemanticsHidden))
                    Spacer(Modifier.height(units.dp(11f)))
                    val timelineFocused = overlay.region == PlaybackRegion.TIMELINE || overlay.region == PlaybackRegion.PREVIEW
                    PlaybackTimeline(units, state, presented.previewLevel,
                        dimmed = presented.region in setOf(PlaybackRegion.CIRCLES, PlaybackRegion.ENTRIES, PlaybackRegion.SELECTOR),
                        onActivate = interaction::activateTimeline.takeIf { actionable },
                        onTouchSeek = interaction::touchSeek.takeIf { mobile && actionable },
                        modifier = (if (actionable && timelineFocused) focusTarget else Modifier)
                            .graphicsLayer { alpha = timelineAlpha.value })
                    Spacer(Modifier.height(units.dp(8f)))
                    PlaybackEntries(units, presented, focusTarget.takeIf { actionable } ?: Modifier,
                        interaction::activateEntry.takeIf { controlsAccessible },
                        Modifier.graphicsLayer { alpha = controlsAlpha.value }
                            .then(if (controlsAccessible) Modifier else playbackSemanticsHidden))
                }
            }
            if (diagnostics || fadingDiagnostics) {
                val focusActive = diagnostics && interactive
                val presented = if (diagnostics) overlay else lastDiagnostics
                PlaybackDiagnostics(units, presented.page, state, displayedBuffer, speed, dns, delivery,
                    focusTarget.takeIf { focusActive } ?: Modifier, focusActive || (diagnostics && failureActions != null),
                    presented.eventsVisit, Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .padding(bottom = if (mobile) 8.dp else units.dp(36.5f))
                        .then(if (mobile) Modifier.heightIn(max = maxHeight * .9f).verticalScroll(rememberScrollState()) else Modifier)
                        .offset { IntOffset(0, units.dp(diagnosticOffset.value).roundToPx()) }
                        .graphicsLayer { alpha = diagnosticAlpha.value }
                        .then(if (focusActive) Modifier else playbackSemanticsHidden),
                    onTab = interaction::touchDiagnosticPage.takeIf { mobile && focusActive })
            }
            if (overlay.hud) PlaybackHud(units, state, displayedBuffer, speed,
                Modifier.align(Alignment.TopEnd).padding(top = units.dp(28f), end = margin)
                    .then(if (interactive) Modifier else playbackSemanticsHidden))
            if (interactive && selectionLayer) {
                val visit = overlay.selectionVisit
                val textVisit = overlay.subtitleVisit
                val source = if (textVisit != null) PlaybackCircleIcon.SUBTITLES else visit?.source
                val fromEnd = source?.let { PlaybackCircleIcon.entries.lastIndex - it.ordinal } ?: 0
                val end = margin + units.dp(fromEnd * 45.5f)
                val panel = if (mobile) Modifier.align(Alignment.Center).padding(16.dp)
                    else Modifier.align(Alignment.BottomEnd).padding(end = end, bottom = maxOf(controlsHeight, units.dp(128f)))
                PlaybackSelectionLayer(units, native, interaction, overlay, selection, subtitles, selectionNumbers,
                    focus, focusTarget, panel)
            }
        }
        if (failureActions != null) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .50f)).safeDrawingPadding(),
                contentAlignment = Alignment.Center) {
                Column(Modifier.widthIn(max = 420.dp).background(DarkColours.background, TvTokens.dialogueShape)
                    .padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.player_unable), color = DarkColours.text, style = TvTokens.typography.titleLarge)
                    Text(stringResource(R.string.player_error_body), color = DarkColours.secondaryText, style = TvTokens.typography.bodyMedium)
                    failureActions()
                }
            }
        }
    }
}

@Composable
private fun PlaybackSelectionLayer(units: PlaybackUnits, native: NativePlaybackAttempt, interaction: PlaybackInteraction,
    overlay: PlaybackOverlay, selection: RuntimeSelection?, subtitles: PlaybackSubtitles, selectionNumbers: SetupMediaNumbers,
    focus: FocusRequester, focusTarget: Modifier, panel: Modifier, dismiss: (() -> Unit)? = null) {
    val visit = overlay.selectionVisit
    val textVisit = overlay.subtitleVisit
    when {
        textVisit != null -> {
            val resources = LocalResources.current
            val locale = resources.configuration.locales[0]
            val labels = remember(subtitles.tracks, resources, locale) {
                subtitles.choices.associateWith { subtitleLabel(it, locale, resources) }
            }
            PlaybackSelector(units, R.string.player_subtitles, subtitles.choices, textVisit.focused, subtitles.selected,
                focus, panel, label = labels::getValue, dismiss = dismiss) {
                interaction.confirmSubtitle(it, textVisit)
            }
        }
        visit != null && selection != null -> PlaybackMediaSelector(units, native, interaction,
            selection, visit, focus, panel, selectionNumbers, dismiss)
        overlay.region == PlaybackRegion.RECOVERY && selection != null ->
            PlaybackSelectionRecovery(interaction, units, selection, overlay.keepPreviousFocused, focusTarget)
    }
}

private val playbackSemanticsHidden = Modifier.semantics { hideFromAccessibility() }

@Composable
private fun PlaybackTitles(units: PlaybackUnits, programme: String, preview: String, modifier: Modifier) {
    Column(modifier.padding(start = units.dp(3f))) {
        Text(preview, style = units.type(12f, 16f), color = playbackWhite, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(programme, style = units.type(28f, 36f, FontWeight.SemiBold), color = playbackWhite,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun PlaybackControlTop(units: PlaybackUnits, programme: String, preview: String, overlay: PlaybackOverlay,
    focus: Modifier, enabled: (PlaybackCircleIcon) -> Boolean, subtitles: PlaybackSubtitles,
    activate: ((PlaybackCircleIcon) -> Unit)?, modifier: Modifier) {
    val mobile = LocalMobileCompatibility.current
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (mobile) 6.dp else units.dp(18f)),
        verticalAlignment = if (mobile) Alignment.CenterVertically else Alignment.Bottom) {
        PlaybackTitles(units, programme, preview, Modifier.weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(if (mobile) 0.dp else units.dp(12.5f))) {
            for (circle in PlaybackCircleIcon.entries) {
                val focused = !mobile && overlay.region == PlaybackRegion.CIRCLES && overlay.circle == circle
                val label = when (circle) {
                    PlaybackCircleIcon.VIDEO -> R.string.player_quality
                    PlaybackCircleIcon.AUDIO -> R.string.player_audio_track
                    PlaybackCircleIcon.SUBTITLES -> R.string.player_subtitles
                    PlaybackCircleIcon.HUD -> if (overlay.hud) R.string.player_hide_hud else R.string.player_show_hud
                }
                val checked = (overlay.hud && circle == PlaybackCircleIcon.HUD) ||
                    (circle == PlaybackCircleIcon.SUBTITLES && subtitles.selected is SubtitleChoice.Track)
                val available = enabled(circle)
                PlaybackCircle(units, circle, label, focused, available, checked,
                    if (focused) focus else Modifier, activate?.takeIf { available }?.let { { it(circle) } })
            }
        }
    }
}

private val noRuntimeSelection = MutableStateFlow<RuntimeSelection?>(null)
private val noSubtitles = MutableStateFlow(PlaybackSubtitles())

@Composable
private fun PlaybackMediaSelector(units: PlaybackUnits, native: NativePlaybackAttempt, interaction: PlaybackInteraction,
    current: RuntimeSelection, visit: PlaybackSelectionVisit, focus: FocusRequester, panel: Modifier,
    numbers: SetupMediaNumbers, dismiss: (() -> Unit)?) {
    val resources = LocalResources.current
    val locale = resources.configuration.locales[0]
    val labels = remember(native, current.optionsRevision, current.requested, visit.source, resources, locale) {
        selectionLabels(native, current.requested, visit.source, locale, numbers, resources)
    }
    val title = when (visit.source) {
        PlaybackCircleIcon.VIDEO -> R.string.player_quality
        PlaybackCircleIcon.AUDIO -> R.string.player_audio_track
        else -> R.string.player_choose_another
    }
    PlaybackSelector(units, title, interaction.selectionChoices(current, visit.source), visit.focused, current.applied,
        focus, panel, native::selectionId, labels, dismiss) { interaction.confirmCandidate(it, visit) }
}

@Composable
private fun <T> PlaybackSelector(units: PlaybackUnits, title: Int, choices: List<T>, focusedChoice: T, selectedChoice: T?,
    focus: FocusRequester, modifier: Modifier, key: ((T) -> Any)? = null, label: (T) -> String,
    dismiss: (() -> Unit)? = null, confirm: (T) -> Unit) {
    val mobile = dismiss != null
    val initial = if (mobile && selectedChoice in choices) selectedChoice else focusedChoice
    val list = rememberLazyListState(choices.indexOf(initial).coerceAtLeast(0))
    LaunchedEffect(initial, choices) {
        val index = choices.indexOf(initial)
        if (index >= 0 && list.layoutInfo.visibleItemsInfo.none {
                it.index == index && it.offset >= list.layoutInfo.viewportStartOffset &&
                    it.offset + it.size <= list.layoutInfo.viewportEndOffset
            }
        ) list.scrollToItem(index)
    }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val options: @Composable (Modifier) -> Unit = { listModifier ->
        LazyColumn(state = list, modifier = listModifier.fillMaxWidth().padding(top = units.dp(6f)),
            verticalArrangement = Arrangement.spacedBy(units.dp(4f))) {
            items(choices, key = key) { candidate ->
                val current = candidate == selectedChoice
                val focused = !mobile && candidate == focusedChoice
                LaunchedEffect(focused, windowFocused) {
                    if (focused && windowFocused) focus.requestFocus()
                }
                PlaybackSelectionRow(units, label(candidate), focused, current,
                    if (focused) Modifier.focusRequester(focus).focusable() else Modifier) {
                    confirm(candidate)
                }
            }
        }
    }
    if (dismiss != null) {
        MobilePlaybackTrackSheet(units, title, dismiss, options)
    } else {
        Column(modifier.width(units.dp(270f)).heightIn(max = units.dp(280f))
            .background(DarkColours.surface.copy(alpha = .94f), RoundedCornerShape(units.dp(26f))).padding(units.dp(14f))) {
            Text(stringResource(title), color = playbackWhite, style = units.type(16f, 22f, FontWeight.SemiBold))
            options(Modifier)
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private fun subtitleLabel(choice: SubtitleChoice, locale: Locale, resources: Resources): String = when (choice) {
    SubtitleChoice.Automatic -> resources.getString(R.string.bench_automatic)
    SubtitleChoice.Off -> resources.getString(R.string.player_subtitles_off)
    is SubtitleChoice.Track -> {
        val format = choice.group.getFormat(choice.index)
        val language = subtitleLanguageName(format.language, locale) ?: resources.getString(R.string.player_unknown)
        val roles = subtitleRoles(format)
        val markers = listOfNotNull(
            if (roles.forced) resources.getString(R.string.player_subtitles_forced) else null,
            if (roles.sdh) resources.getString(R.string.player_subtitles_sdh) else null,
            if (roles.cc) resources.getString(R.string.player_subtitles_cc) else null,
        )
        (listOf(language) + markers).joinToString(" · ")
    }
}

private fun selectionLabels(native: NativePlaybackAttempt, requested: PlaybackMediaPolicy, source: PlaybackCircleIcon?,
    locale: Locale, numbers: SetupMediaNumbers, resources: Resources): (PlaybackMediaPolicy) -> String {
    val display = if (locale.language == "zh") Locale.SIMPLIFIED_CHINESE else Locale.UK
    val unknown = resources.getString(R.string.playback_media_unknown)
    val videoRowsByOptions = IdentityHashMap<List<SetupVideoOption>, Map<SetupMediaRequest, String>>()
    val audioRowsByOptions = IdentityHashMap<List<SetupAudioOption>, Map<SetupMediaRequest, String>>()
    val labels = mutableMapOf<PlaybackMediaPolicy, String>()
    return { candidate ->
        labels.getOrPut(candidate) {
            val video = if (source != PlaybackCircleIcon.AUDIO || candidate.video != requested.video) {
                if (candidate.video == AutomaticSetupVideo) {
                    if (native.selectionAutomaticVideo(candidate)) resources.getString(R.string.playback_automatic_video) else unknown
                } else {
                    val options = native.selectionVideoOptions(candidate)
                    videoRowsByOptions.getOrPut(options) {
                        videoRows(options, resources).associate { it.request to it.summary() }
                    }[candidate.video] ?: unknown
                }
            } else null
            val audio = if (source != PlaybackCircleIcon.VIDEO || candidate.audio != requested.audio) {
                if (candidate.audio == null) resources.getString(R.string.bench_automatic)
                else {
                    val options = native.selectionAudioOptions(candidate)
                    audioRowsByOptions.getOrPut(options) {
                        audioRows(options, requested.audio, display, numbers, resources).associate { it.request to it.summary() }
                    }[candidate.audio] ?: unknown
                }
            } else null
            listOfNotNull(video, audio).joinToString("\n")
        }
    }
}

@Composable
private fun PlaybackSelectionRecovery(interaction: PlaybackInteraction, units: PlaybackUnits,
    selection: RuntimeSelection, keepFocused: Boolean, focus: Modifier) {
    val keep = selection.keepPrevious != null
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .55f)), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = units.dp(350f)).background(DarkColours.surface, TvTokens.pillShape)
            .padding(units.dp(20f)), verticalArrangement = Arrangement.spacedBy(units.dp(8f))) {
            Text(stringResource(R.string.player_selection_unavailable), color = playbackWhite,
                style = units.type(16f, 22f, FontWeight.SemiBold))
            if (keep) PlaybackSelectionRow(units, stringResource(R.string.player_keep_previous), keepFocused, false,
                if (keepFocused) focus else Modifier, interaction::keepPrevious)
            PlaybackSelectionRow(units, stringResource(R.string.player_choose_another), !keepFocused || !keep, false,
                if (!keepFocused || !keep) focus else Modifier, interaction::chooseAnother)
        }
    }
}

@Composable
private fun PlaybackSelectionRow(units: PlaybackUnits, label: String, focused: Boolean, current: Boolean,
    modifier: Modifier, confirm: () -> Unit) {
    val mobile = LocalMobileCompatibility.current
    val surface = when {
        focused -> DarkColours.focus
        mobile && current -> DarkColours.accent.copy(alpha = .25f)
        else -> Color.Transparent
    }
    Row(modifier.fillMaxWidth().then(if (mobile) Modifier.heightIn(min = 48.dp) else Modifier)
        .mobileTap(confirm).background(surface, TvTokens.pillShape)
        .semantics {
            role = Role.RadioButton
            selected = current
            onClick { confirm(); true }
        }.padding(horizontal = units.dp(10f), vertical = units.dp(6f)), verticalAlignment = Alignment.CenterVertically) {
        val ink = if (focused) DarkColours.onFocus else playbackWhite
        Text(if (current) "✓" else "", Modifier.widthIn(min = units.dp(18f)), color = ink, style = units.type(13f, 18f))
        Text(label, color = ink, style = units.type(13f, 18f))
    }
}

@Composable
private fun PlaybackCircle(units: PlaybackUnits, image: PlaybackCircleIcon, label: Int, focused: Boolean = false,
    enabled: Boolean = false, checked: Boolean = false, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val mobile = LocalMobileCompatibility.current
    PlaybackCircleControl(units, label, focused, enabled, checked, modifier, onClick,
        visualInset = if (mobile) 5.dp else 0.dp) { ink ->
        Canvas(Modifier.size(if (mobile) 17.dp else units.dp(15f))) {
            val stroke = size.width / 12
            fun point(x: Float, y: Float) = Offset(x * size.width, y * size.height)
            fun line(x: Float, y: Float, x2: Float, y2: Float) =
                drawLine(ink, point(x, y), point(x2, y2), stroke, StrokeCap.Round)
            when (image) {
                PlaybackCircleIcon.VIDEO -> {
                    drawRoundRect(ink, point(.06f, .13f), Size(size.width * .88f, size.height * .74f),
                        CornerRadius(stroke), style = Stroke(stroke))
                    for ((i, x) in listOf(.4f, .65f, .48f).withIndex()) {
                        val y = .32f + .18f * i
                        line(.24f, y, .76f, y)
                        line(x, y - .05f, x, y + .05f)
                    }
                }
                PlaybackCircleIcon.AUDIO -> {
                    drawCircle(ink, size.minDimension / 2 - stroke / 2, style = Stroke(stroke))
                    for ((i, top) in listOf(.4f, .3f, .25f, .38f).withIndex()) {
                        val x = .27f + i * .15f
                        line(x, top, x, 1f - top)
                    }
                }
                PlaybackCircleIcon.SUBTITLES -> {
                    drawRoundRect(ink, point(.06f, .16f), Size(size.width * .88f, size.height * .68f),
                        CornerRadius(stroke), style = Stroke(stroke))
                    line(.23f, .46f, .42f, .46f)
                    line(.56f, .46f, .77f, .46f)
                    line(.23f, .63f, .77f, .63f)
                }
                PlaybackCircleIcon.HUD -> drawPath(Path().apply {
                    moveTo(0f, size.height / 2)
                    lineTo(size.width * .28f, size.height / 2)
                    lineTo(size.width * .43f, size.height * .13f)
                    lineTo(size.width * .61f, size.height * .86f)
                    lineTo(size.width * .74f, size.height / 2)
                    lineTo(size.width, size.height / 2)
                }, ink, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

@Composable
internal fun PlaybackCircleControl(units: PlaybackUnits, label: Int, focused: Boolean = false, enabled: Boolean = true,
    checked: Boolean = false, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null,
    diameter: Dp = if (LocalMobileCompatibility.current) 48.dp else units.dp(33f),
    visualInset: Dp = 0.dp, icon: @Composable (Color) -> Unit) {
    val name = stringResource(label)
    val fill = if (focused) Color(0xFFE4E4E4) else Color.White.copy(alpha = if (enabled) .102f else .05f)
    val ink = when {
        !enabled -> Color(0xFF77777B)
        checked && focused -> LightColours.accent
        checked -> DarkColours.accent
        focused -> DarkColours.onFocus
        else -> playbackWhite
    }
    Box(modifier.mobileTap(onClick).size(diameter).graphicsLayer { scaleX = if (focused) 1.15f else 1f; scaleY = scaleX }
        .semantics {
            contentDescription = name
            role = Role.Button
            if (!enabled) disabled()
            if (onClick != null) onClick { onClick(); true }
        }.padding(visualInset).background(fill, CircleShape)
        .border(units.dp(.5f), Color.White.copy(alpha = if (enabled) .225f else .025f), CircleShape),
        contentAlignment = Alignment.Center) {
        icon(ink)
    }
}

@Composable
internal fun PlaybackEntries(units: PlaybackUnits, overlay: PlaybackOverlay, focus: Modifier,
    onEntry: ((PlaybackPage) -> Unit)?, modifier: Modifier, selectedPage: PlaybackPage? = null) {
    val mobile = LocalMobileCompatibility.current
    Row(modifier.then(if (mobile) Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()) else Modifier),
        horizontalArrangement = Arrangement.spacedBy(if (mobile) 6.dp else units.dp(12f))) {
        for (page in PlaybackPage.entries) {
            val focused = !mobile && overlay.region == PlaybackRegion.ENTRIES && overlay.page == page
            val chosen = page == selectedPage
            val label = stringResource(page.label)
            val surface = when {
                focused -> DarkColours.focus
                chosen -> DarkColours.accent.copy(alpha = .25f)
                else -> Color.White.copy(alpha = .102f)
            }
            Box((if (focused) focus else Modifier).graphicsLayer {
                scaleX = if (focused) TvTokens.rowFocusScale else 1f
                scaleY = scaleX
            }.mobileTap(onEntry?.let { { it(page) } }).heightIn(min = if (mobile) 48.dp else units.dp(33f))
                .background(surface, TvTokens.pillShape)
                .padding(horizontal = if (mobile) 8.dp else units.dp(12f)).semantics {
                    role = if (selectedPage != null) Role.Tab else Role.Button
                    if (selectedPage != null) selected = chosen
                    if (onEntry != null) onClick { onEntry(page); true }
                }, contentAlignment = Alignment.Center) {
                Text(label, color = if (focused) DarkColours.onFocus else playbackWhite,
                    style = units.type(14f, 20f), maxLines = 1)
            }
        }
    }
}

private val scrimRows = listOf(0, 185, 225, 250, 300, 310, 350, 353, 388, 405, 430, 460, 540)
private val ordinaryCurve = listOf(225 to 0f, 300 to .07f, 350 to .16f, 405 to .28f, 460 to .42f, 540 to .42f)
private val expandedCurve = listOf(185 to 0f, 250 to .15f, 310 to .38f, 353 to .60f, 388 to .78f, 430 to .88f, 540 to .88f)
private val scrimStops = scrimRows.map { Triple(it / 540f, scrimAt(ordinaryCurve, it), scrimAt(expandedCurve, it)) }

@Composable
internal fun PlaybackScrim(ordinary: State<Float>, expanded: State<Float>) {
    Canvas(Modifier.fillMaxSize()) {
        val ordinaryAlpha = ordinary.value
        val expandedAlpha = expanded.value
        if (ordinaryAlpha == 0f && expandedAlpha == 0f) return@Canvas
        val stops = scrimStops.map { (position, ordinaryStop, expandedStop) ->
            val alpha = (ordinaryAlpha * ordinaryStop + expandedAlpha * expandedStop).coerceIn(0f, 1f)
            position to Color.Black.copy(alpha = alpha)
        }
        drawRect(Brush.verticalGradient(*stops.toTypedArray()))
    }
}

private fun scrimAt(curve: List<Pair<Int, Float>>, row: Int): Float {
    if (row <= curve.first().first) return 0f
    val (start, end) = curve.zipWithNext().first { row <= it.second.first }
    return start.second + (end.second - start.second) * (row - start.first) / (end.first - start.first)
}

@Composable
internal fun MobilePlaybackFullscreen(window: Window? = LocalActivity.current?.window) {
    val mobile = LocalMobileCompatibility.current
    val landscape = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
    if (!mobile || window == null) return
    DisposableEffect(window, landscape) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        val previousBehaviour = controller.systemBarsBehavior
        val lightStatus = controller.isAppearanceLightStatusBars
        val lightNavigation = controller.isAppearanceLightNavigationBars
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        if (landscape) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (landscape) controller.show(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior = previousBehaviour
            controller.isAppearanceLightStatusBars = lightStatus
            controller.isAppearanceLightNavigationBars = lightNavigation
        }
    }
}
