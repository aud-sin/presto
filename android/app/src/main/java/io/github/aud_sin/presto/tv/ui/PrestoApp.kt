package io.github.aud_sin.presto.tv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.tv.material3.DrawerState
import androidx.tv.material3.DrawerValue
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.ModalNavigationDrawer
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.geoip.GeoIpConsentState
import io.github.aud_sin.presto.tv.geoip.GeoIpFoundation
import io.github.aud_sin.presto.tv.playback.FormalPlayback
import io.github.aud_sin.presto.tv.playback.FormalPlaybackPage
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun PrestoApp(
    store: UiPreferencesStore,
    geoIp: GeoIpFoundation?,
    benchmarkPage: BenchmarkPageId,
    historyPage: BenchmarkPageId?,
    mobileHistoryDetailOpen: Boolean,
    playbackReport: PlaybackReportNavigation,
    playbackSetup: PlaybackSetupHost?,
    formalPlayback: FormalPlayback,
    enterPlaybackSetup: () -> Boolean,
    leavePlaybackSetup: (PlaybackSetupHost) -> Boolean,
    diagnosticsPage: DiagnosticsPage,
    benchmark: @Composable ((Boolean) -> Unit) -> Unit,
    history: @Composable (() -> Unit) -> Unit,
    diagnostics: @Composable () -> Unit,
) {
    var preferences by remember(store) { mutableStateOf(store.load()) }
    val destinationSaver = Saver<Destination, Any>(
        save = { playbackReport.destinationForStateSave(it).name },
        restore = { saved ->
            val restored = when (saved) {
                is String -> Destination.entries.firstOrNull { it.name == saved }
                is Destination -> saved
                else -> null
            }
            restored?.takeUnless { it == Destination.PLAYBACK && playbackSetup == null }
        },
    )
    var destination by rememberSaveable(stateSaver = destinationSaver) { mutableStateOf(Destination.BENCHMARK) }
    var playbackSource by rememberSaveable { mutableStateOf(Destination.BENCHMARK.name) }
    var settingsPage by rememberSaveable { mutableStateOf(SettingsPage.HOME) }
    var controlsLocked by remember { mutableStateOf(false) }
    var skippedGeoIpNotice by rememberSaveable { mutableStateOf(false) }
    var requestedGeoIpNotice by rememberSaveable { mutableStateOf(false) }
    val geoIpConsent = geoIp?.let { authority ->
        val revision by authority.consentChanges.collectAsState()
        remember(authority, revision) { authority.consentState() }
    }
    val mobile = LocalMobileCompatibility.current
    val drawer = remember { DrawerState() }
    val historyOpen = destination == Destination.HISTORY
    val diagnosticsOpen = destination == Destination.DIAGNOSTICS
    val settingsOpen = destination == Destination.SETTINGS
    val fullscreen = (destination == Destination.BENCHMARK && benchmarkPage != BenchmarkPageId.CONFIGURATION) ||
        (historyOpen && (historyPage != null || mobile && mobileHistoryDetailOpen)) || (diagnosticsOpen && diagnosticsPage == DiagnosticsPage.DETAILS) ||
        (settingsOpen && settingsPage != SettingsPage.HOME)
    val open = !fullscreen && drawer.currentValue == DrawerValue.Open
    val stateHolder = rememberSaveableStateHolder()
    val pageFocus = remember(destination) { FocusRequester() }
    val destinationsFocus = remember { Destination.entries.associateWith { TvPageFocus() } }
    val controlsFocus = destinationsFocus.getValue(destination)
    val railFocus = remember { Destination.entries.associateWith { FocusRequester() } }
    val focusManager = LocalFocusManager.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val formalPage by formalPlayback.page.collectAsState()
    DisposableEffect(lifecycle, playbackReport) {
        var resume: Job? = null
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resume = scope.launch { playbackReport.resume() }
                Lifecycle.Event.ON_PAUSE -> {
                    resume?.cancel()
                    playbackReport.pause()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            resume?.cancel()
            playbackReport.pause()
        }
    }

    fun restorePageFocus() {
        if (mobile) return
        if (!controlsFocus.restore()) pageFocus.restoreFocusedChild()
    }

    fun dismiss(confirmed: Destination? = null) {
        val next = drawerExit(drawer.currentValue == DrawerValue.Open, confirmed, destination, controlsLocked,
            allowCollapsedSelection = mobile) ?: return
        drawer.setValue(DrawerValue.Closed)
        if (next == Destination.PLAYBACK && next != destination) {
            if (!enterPlaybackSetup()) {
                restorePageFocus()
                return
            }
            playbackSource = destination.name
        }
        if (next == destination) restorePageFocus() else destination = next
    }

    BackHandler(enabled = open) { dismiss() }
    PrestoTheme(preferences, controlsLocked) {
        if (formalPage != FormalPlaybackPage.Setup && playbackSetup != null) {
            FormalPlaybackScreen(formalPlayback, formalPage, playbackSetup)
            return@PrestoTheme
        }
        if (geoIp != null && shouldShowGeoIpNotice(geoIpConsent, skippedGeoIpNotice, requestedGeoIpNotice) &&
            !controlsLocked && destination != Destination.PLAYBACK && playbackReport.recordId == null &&
            !(settingsOpen && settingsPage == SettingsPage.PRIVACY_POLICY)) {
            val closeNotice = {
                skippedGeoIpNotice = true
                requestedGeoIpNotice = false
            }
            GeoIpConsentDialogue(
                dismiss = closeNotice,
                decline = { geoIp.withdrawConsent(); closeNotice() },
                agree = { geoIp.grantConsent(); closeNotice() },
                policy = {
                    requestedGeoIpNotice = true
                    destination = Destination.SETTINGS
                    settingsPage = SettingsPage.PRIVACY_POLICY
                },
            )
        }
        if (historyOpen && playbackReport.recordId != null) {
            PlaybackReportHost(playbackReport)
            return@PrestoTheme
        }
        if (destination == Destination.PLAYBACK && playbackSetup != null) {
            val exit: () -> Unit = {
                if (leavePlaybackSetup(playbackSetup)) {
                    destination = Destination.entries.firstOrNull { it.name == playbackSource && it != Destination.PLAYBACK }
                        ?: Destination.BENCHMARK
                }
            }
            val preparing by playbackSetup.preparingFormalPlay.collectAsState()
            if (mobile && !preparing) {
                MobileShell(Destination.PLAYBACK, playbackSetup.page == PlaybackSetupPage.SETUP, false, onNavigate = { target ->
                    if (target != Destination.PLAYBACK && leavePlaybackSetup(playbackSetup)) destination = target
                }) { PlaybackSetupScreen(playbackSetup, preferences.language, exit) }
            } else PlaybackSetupScreen(playbackSetup, preferences.language, exit)
            return@PrestoTheme
        }
        val pageContent: @Composable () -> Unit = {
            CompositionLocalProvider(LocalTvPageFocus provides controlsFocus) {
                when (destination) {
                    Destination.BENCHMARK -> benchmark { controlsLocked = it }
                    Destination.PLAYBACK -> Unit
                    Destination.DIAGNOSTICS -> diagnostics()
                    Destination.HISTORY -> history { destination = Destination.BENCHMARK }
                    Destination.SETTINGS -> SettingsScreen(
                        settingsPage, preferences, enabled = !controlsLocked,
                        geoIpConsent = geoIpConsent,
                        geoIpWithdrawalStorageFailed = geoIp?.withdrawalStorageFailed?.collectAsState()?.value == true,
                        changeGeoIp = {
                            if (geoIpConsent == GeoIpConsentState.GRANTED) geoIp?.withdrawConsent()
                            else requestedGeoIpNotice = true
                        },
                        navigate = { settingsPage = it },
                        onChange = { selection ->
                            if (store.save(selection, controlsLocked)) {
                                preferences = selection
                            }
                        },
                    )
                }
            }
        }
        if (mobile) {
            MobileShell(destination, showNavigation = !fullscreen, controlsLocked = controlsLocked, onNavigate = { dismiss(it) }) {
                key(destination) {
                    stateHolder.SaveableStateProvider(destination.name) { pageContent() }
                }
            }
            return@PrestoTheme
        }
        val colours = LocalPrestoColours.current
        val supportingLayout = historyOpen || diagnosticsOpen || settingsOpen
        val background = if (supportingLayout || fullscreen && (benchmarkPage.hasSetupLayout || benchmarkPage.hasResultLayout)) {
            Modifier.background(Brush.linearGradient(listOf(colours.gradientStart, colours.background)))
        } else Modifier.background(colours.background)
        BoxWithConstraints(Modifier.fillMaxSize().then(background).safeDrawingPadding()) {
            val horizontal = (maxWidth * 0.06f).coerceIn(16.dp, 72.dp)
            val vertical = (maxHeight * 0.052f).coerceIn(12.dp, 44.dp)
            val railWidth = minOf(TvTokens.railWidth, maxWidth * 0.18f)
            val drawerWidth = minOf(TvTokens.drawerWidth, (maxWidth - horizontal).coerceAtLeast(railWidth))
            val railTop = minOf(58.dp, maxHeight * 0.105f)
            val railInset = minOf(18.dp, railWidth * 0.18f)
            val screenWidth = maxWidth.coerceAtLeast(1.dp)
            val scrimStart = (drawerWidth / screenWidth).coerceAtMost(1f) * 0.65f
            val scrimEnd = (drawerWidth / screenWidth).coerceAtMost(1f)
            ModalNavigationDrawer(
                modifier = Modifier.fillMaxSize(),
                drawerState = drawer,
                scrimBrush = Brush.horizontalGradient(
                    0f to colours.scrim,
                    scrimStart to colours.scrim,
                    scrimEnd to colours.scrim.copy(alpha = 0.12f),
                    1f to colours.scrim.copy(alpha = 0.12f),
                    endX = constraints.maxWidth.toFloat(),
                ),
                drawerContent = { value ->
                    if (fullscreen) return@ModalNavigationDrawer
                    val expanded = value == DrawerValue.Open
                    val available = Destination.entries.filter { !controlsLocked || it == destination }
                    Column(
                        Modifier.fillMaxHeight()
                            .width(if (expanded) drawerWidth else railWidth)
                            .onPreviewKeyEvent { event ->
                                if (expanded && event.key == Key.DirectionRight) {
                                    if (event.type == KeyEventType.KeyDown) dismiss()
                                    true
                                } else false
                            }
                            .focusProperties {
                                onEnter = {
                                    if (requestedFocusDirection in listOf(FocusDirection.Up, FocusDirection.Down, FocusDirection.Right)) {
                                        cancelFocusChange()
                                    }
                                }
                            }
                            .focusGroup()
                            .verticalScroll(rememberScrollState())
                            .padding(start = railInset, end = railInset, top = railTop, bottom = vertical)
                            .selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = if (expanded) TvTokens.railInset else 0.dp),
                            horizontalArrangement = if (expanded) Arrangement.Start else Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Image(
                                painterResource(if (colours == DarkColours) R.drawable.presto_logo else R.drawable.presto_logo_light),
                                contentDescription = null,
                                modifier = Modifier.size(TvTokens.drawerLogo),
                            )
                            if (expanded) {
                                Spacer(Modifier.width(TvTokens.railInset))
                                Text("Presto", style = MaterialTheme.typography.titleLarge)
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        for (target in Destination.entries) {
                            val label = stringResource(target.label)
                            val index = available.indexOf(target)
                            PrestoChoice(
                                selected = target == destination,
                                enabled = index >= 0,
                                onClick = { dismiss(target) },
                                role = Role.Tab,
                                minHeight = TvTokens.rowHeight,
                                transparentWhenUnselected = true,
                                modifier = Modifier.fillMaxWidth()
                                    .focusRequester(railFocus.getValue(target))
                                    .focusProperties {
                                        canFocus = index >= 0 && (expanded || target == destination)
                                        left = FocusRequester.Cancel
                                        up = available.getOrNull(index - 1)?.let(railFocus::getValue) ?: FocusRequester.Cancel
                                        down = available.getOrNull(index + 1)?.let(railFocus::getValue) ?: FocusRequester.Cancel
                                    }
                                    .semantics { if (!expanded) contentDescription = label },
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().align(Alignment.CenterStart)
                                        .padding(horizontal = if (expanded) TvTokens.gutter else 0.dp, vertical = 6.dp),
                                    horizontalArrangement = if (expanded) Arrangement.Start else Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TvIcon(target.icon)
                                    if (expanded) {
                                        Spacer(Modifier.width(TvTokens.rowSpacing))
                                        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                    }
                                }
                            }
                        }
                    }
                },
            ) {
                key(destination) {
                    stateHolder.SaveableStateProvider(destination.name) {
                        var awaitingFirstLayout by remember { mutableStateOf(true) }
                        Box(
                            Modifier.fillMaxSize()
                                .padding(
                                    start = when {
                                        fullscreen -> horizontal
                                        destination == Destination.BENCHMARK -> railWidth + (horizontal * 0.45f)
                                        supportingLayout -> railWidth + (horizontal * 0.42f)
                                        else -> horizontal + railWidth
                                    },
                                    end = if (supportingLayout && !fullscreen) horizontal * 0.76f else horizontal,
                                    top = vertical,
                                    bottom = vertical,
                                )
                                .focusRequester(pageFocus)
                                .focusProperties {
                                    onEnter = { if (drawer.currentValue == DrawerValue.Open) cancelFocusChange() }
                                    onExit = { pageFocus.saveFocusedChild() }
                                }
                                .semantics { if (open) hideFromAccessibility() }
                                .onKeyEvent { event ->
                                    if (!fullscreen && event.key == Key.DirectionLeft) {
                                        if (event.type == KeyEventType.KeyDown) {
                                            if (destination == Destination.BENCHMARK || !focusManager.moveFocus(FocusDirection.Left)) {
                                                railFocus.getValue(destination).requestFocus()
                                            }
                                        }
                                        true
                                    } else false
                                }
                                .onGloballyPositioned {
                                    if (awaitingFirstLayout) {
                                        awaitingFirstLayout = false
                                        val returningFromReport = historyOpen && playbackReport.returnToSource != null
                                        if (destination != Destination.BENCHMARK && !returningFromReport) restorePageFocus()
                                    }
                                }
                                .focusGroup(),
                        ) {
                            pageContent()
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PageTitle(title: Int, modifier: Modifier = Modifier) {
    Text(
        stringResource(title),
        modifier.semantics { heading() },
        style = MaterialTheme.typography.headlineLarge,
    )
}
