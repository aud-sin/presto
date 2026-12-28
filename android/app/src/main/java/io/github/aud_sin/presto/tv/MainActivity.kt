package io.github.aud_sin.presto.tv

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.compose.runtime.CompositionLocalProvider
import io.github.aud_sin.presto.tv.ui.LocalMobileCompatibility
import android.net.ConnectivityManager
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.geoip.GeoIpFoundation
import io.github.aud_sin.presto.tv.network.AndroidNetworks
import io.github.aud_sin.presto.tv.playback.FormalPlaybackPage
import io.github.aud_sin.presto.tv.playback.PlaybackRemote
import io.github.aud_sin.presto.tv.playback.openSupplementaryCheckpoint
import io.github.aud_sin.presto.tv.ui.BenchmarkConfigurationStore
import io.github.aud_sin.presto.tv.ui.BenchmarkRequest
import io.github.aud_sin.presto.tv.ui.BenchmarkScreen
import io.github.aud_sin.presto.tv.ui.BenchmarkSession
import io.github.aud_sin.presto.tv.ui.DiagnosticsPage
import io.github.aud_sin.presto.tv.ui.HistoryNavigation
import io.github.aud_sin.presto.tv.ui.HistoryReplay
import io.github.aud_sin.presto.tv.ui.HistoryScreen
import io.github.aud_sin.presto.tv.ui.PlaybackReportNavigation
import io.github.aud_sin.presto.tv.ui.LocalPrestoColours
import io.github.aud_sin.presto.tv.ui.NetworkDiagnosticsScreen
import io.github.aud_sin.presto.tv.ui.PrestoApp
import io.github.aud_sin.presto.tv.ui.TvTokens
import io.github.aud_sin.presto.tv.ui.networkProblem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var userLeavingPlaybackHost = false
    private val playbackRemote = PlaybackRemote()
    private val mobile by lazy { !packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }

    override fun onPause() {
        val playback = (application as PrestoApplication).playback
        if (playback.formal?.pauseHost(this) == true) playback.currentSetup?.let(playback::cancelFormalPlay)
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        (application as PrestoApplication).playback.preparationForeground(this, true)
    }

    override fun onStop() {
        (application as PrestoApplication).playback.preparationForeground(this, false)
        val departed = userLeavingPlaybackHost || isFinishing || window.decorView.windowVisibility != android.view.View.VISIBLE
        (application as PrestoApplication).playback.formal?.hostStopped(this, isChangingConfigurations, departed)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        userLeavingPlaybackHost = false
        (application as PrestoApplication).playback.formal?.resumeHost(this)
    }

    override fun onUserLeaveHint() {
        userLeavingPlaybackHost = true
        super.onUserLeaveHint()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (receiveFormalQualificationKey(event)) return true
        if (mobile && event.keyCode == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
        val page = (application as PrestoApplication).playback.formal?.page?.value
        return playbackRemote.dispatch(event, (page as? FormalPlaybackPage.Player)?.interaction) || super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val networks = AndroidNetworks(requireNotNull(getSystemService(ConnectivityManager::class.java)))
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val catalogues = runCatching {
            Catalogues.loadBenchmark { path -> assets.open(path).bufferedReader().use { it.readText() } }
        }.getOrNull()
        val fixed = runCatching { fixedBenchmarkInput(filesDir, debuggable) }
        val configuration = BenchmarkConfigurationStore(this)
        val presto = application as PrestoApplication
        openSupplementaryCheckpoint(allowSetupEntry = savedInstanceState == null)
        setContent {
            val geoIp by produceState<GeoIpFoundation?>(null, presto) {
                value = withContext(Dispatchers.IO) { runCatching { AndroidGeoIp.open(presto) }.getOrNull() }
            }
            val benchmarkSession = remember { BenchmarkSession(configuration.load()) }
            val history = remember { HistoryNavigation() }
            val playbackReport = remember(presto) { PlaybackReportNavigation(presto.playbackReports) }
            var diagnosticsPage by remember { mutableStateOf(DiagnosticsPage.SUMMARY) }
            val developmentSession = remember { BenchmarkUiSession() }
            CompositionLocalProvider(LocalMobileCompatibility provides mobile) {
                PrestoApp(
                    store = presto.preferences,
                    geoIp = geoIp,
                    benchmarkPage = benchmarkSession.page,
                    historyPage = history.page,
                    mobileHistoryDetailOpen = mobile && presto.historyBrowsing.mobileDetailId != null,
                    playbackReport = playbackReport,
                    playbackSetup = presto.playbackSetup,
                    formalPlayback = checkNotNull(presto.playback.formal),
                    enterPlaybackSetup = presto::enterPlaybackSetup,
                    leavePlaybackSetup = presto::leavePlaybackSetup,
                    diagnosticsPage = diagnosticsPage,
                    benchmark = { onBusy ->
                        BenchmarkScreen(networks, lifecycle, window, catalogues, configuration, benchmarkSession, presto.playback, onBusy,
                            development = if (debuggable) { entryBusy ->
                                DevelopmentBenchmarkScreen(networks, lifecycle, catalogues, fixed, developmentSession, presto.playback, entryBusy)
                            } else null,
                        )
                    },
                    history = { toBenchmark ->
                        HistoryScreen(catalogues, history, presto.historyBrowsing, presto.playbackReports, playbackReport,
                            toBenchmark, onReplay = replay@{ replay ->
                            val snapshot = networks.snapshot()
                            val network = replay.connection(snapshot)
                            val problem = networkProblem(snapshot, network, monitorFailed = false)
                            if (problem != null) return@replay if (problem == R.string.bench_network_missing) {
                                if (replay is HistoryReplay.Ready.Ordinary) R.string.history_transport_unavailable
                                else R.string.history_network_unavailable
                            } else problem
                            checkNotNull(network)
                            val request = when (replay) {
                                is HistoryReplay.Ready.Ordinary -> {
                                    if (replay.configuration.media.values.any {
                                        networks.unavailableFamily(network.network, it) != null
                                    }) return@replay R.string.history_family_unavailable
                                    BenchmarkRequest(replay.configuration, network, null, fromHistory = true)
                                }
                                is HistoryReplay.Ready.Controlled -> BenchmarkRequest(
                                    benchmarkSession.configuration, network, replay.saved.plan, fromHistory = true,
                                )
                            }
                            benchmarkSession.configurationPage()
                            benchmarkSession.historyReplay = request
                            toBenchmark()
                            null
                        })
                    },
                    diagnostics = {
                        NetworkDiagnosticsScreen(networks, lifecycle, diagnosticsPage) { diagnosticsPage = it }
                    },
                )
            }
        }
    }
}

@Composable
internal fun TvResultPanel(
    modifier: Modifier,
    result: Any?,
    flat: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    var displayedResult by remember { mutableStateOf(result) }
    val colours = LocalPrestoColours.current
    LaunchedEffect(result) {
        if (displayedResult != result) {
            scroll.scrollTo(0)
            displayedResult = result
        }
    }
    Column(
        modifier.background(if (flat) Color.Transparent else colours.surface, TvTokens.cardShape).fillMaxHeight()
            .tvResultScrolling(scroll, focusWhenContentFits = !flat).padding(TvTokens.gutter).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp), content = content,
    )
}

@Composable
internal fun Modifier.tvResultScrolling(scroll: ScrollState, focusWhenContentFits: Boolean): Modifier {
    if (LocalMobileCompatibility.current) return focusable(enabled = focusWhenContentFits || scroll.canScrollForward || scroll.canScrollBackward).verticalScroll(scroll)
    var focused by remember { mutableStateOf(false) }
    val colours = LocalPrestoColours.current
    return border(2.dp, if (focused) colours.focus else Color.Transparent, TvTokens.cardShape)
        .onFocusChanged { focused = it.hasFocus }
        .tvScrollKeys(scroll)
        .focusable(enabled = focusWhenContentFits || scroll.canScrollForward || scroll.canScrollBackward)
        .verticalScroll(scroll)
}

@Composable
internal fun Modifier.tvScrollKeys(scroll: ScrollState): Modifier {
    val scope = rememberCoroutineScope()
    val scrollStep = with(LocalDensity.current) { 72.dp.toPx() }
    return onPreviewKeyEvent { event ->
        val direction = when (event.key) {
            Key.DirectionDown -> 1
            Key.DirectionUp -> -1
            else -> 0
        }
        val canScroll = (direction < 0 && scroll.canScrollBackward) || (direction > 0 && scroll.canScrollForward)
        if (event.type != KeyEventType.KeyDown || !canScroll) false
        else {
            scope.launch { scroll.scrollBy(direction * scrollStep) }
            true
        }
    }
}
