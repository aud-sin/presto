package io.github.aud_sin.presto.tv.ui

import android.os.SystemClock
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.BenchmarkReportStore
import io.github.aud_sin.presto.tv.measurement.BenchmarkProgress
import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.PlanError
import io.github.aud_sin.presto.tv.measurement.runAutomaticBenchmark
import io.github.aud_sin.presto.tv.measurement.runBenchmark
import io.github.aud_sin.presto.tv.measurement.runMeasurementPlan
import io.github.aud_sin.presto.tv.network.AndroidBenchmarkTransport
import io.github.aud_sin.presto.tv.network.AndroidNetworks
import io.github.aud_sin.presto.tv.network.NetworkSnapshot
import io.github.aud_sin.presto.tv.network.PhysicalNetwork
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.ProbeFailure
import io.github.aud_sin.presto.tv.network.VPN_PRESENT
import io.github.aud_sin.presto.tv.rememberBenchmarkDocuments
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private class ActiveBenchmark(val request: BenchmarkRequest, val wake: BenchmarkScreenWake) {
    val control = ProbeControl()
    val startedMs = SystemClock.elapsedRealtime()
    val progress = Channel<BenchmarkProgress>(Channel.CONFLATED)
}

@Composable
internal fun BenchmarkScreen(
    networks: AndroidNetworks,
    lifecycle: Lifecycle,
    window: Window,
    catalogues: Catalogues?,
    store: BenchmarkConfigurationStore,
    session: BenchmarkSession,
    playback: io.github.aud_sin.presto.tv.playback.PlaybackFeature,
    onBusy: (Boolean) -> Unit,
    development: (@Composable ((Boolean) -> Unit) -> Unit)?,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val reports = remember(context) { BenchmarkReportStore(context.filesDir) }
    val scope = rememberCoroutineScope()
    val changes = remember { Channel<Unit>(Channel.CONFLATED) }
    var snapshot by remember(networks) { mutableStateOf(networks.snapshot()) }
    var monitorFailed by remember { mutableStateOf(false) }
    var active by remember { mutableStateOf<ActiveBenchmark?>(null) }
    var measuring by remember { mutableStateOf(false) }
    var cancelling by remember { mutableStateOf(false) }
    var confirmCancel by remember { mutableStateOf(false) }
    var confirmRestore by remember { mutableStateOf(false) }
    var documentMessage by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<Int?>(null) }
    var developmentBusy by remember { mutableStateOf(false) }
    val documents = rememberBenchmarkDocuments(catalogues, onPlan = { plan ->
        if (active != null || session.page != BenchmarkPageId.PLANS) throw PlanError("Measurement plans is closed.")
        session.previewPlan(plan.resolve(catalogues ?: throw PlanError("The resolver catalogue is unavailable.")))
    }, message = { documentMessage = it })
    val selected = selectedNetwork(snapshot, session.configuration.network, session.networkHandle)
    val page = session.page
    val pageFocus = remember(page) { FocusRequester() }
    val fallback = remember(page) { FocusRequester() }
    val homeFocus = LocalTvPageFocus.current
    val childFocus = remember { BenchmarkPageId.entries.associateWith { TvPageFocus() } }
    val controlsFocus = if (page == BenchmarkPageId.CONFIGURATION) homeFocus else childFocus.getValue(page)
    val scrollState = rememberSaveableStateHolder()
    val result = remember(session.completed, catalogues) {
        session.completed?.result?.let { ResultPresentation(it, catalogues) }
    }
    val initialResultFocus = remember(result) {
        result?.comparisons?.firstOrNull()?.let { comparison ->
            comparison.rows.firstOrNull()?.let(comparison::rowFocus)
        } ?: R.string.bench_rerun
    }

    fun open(target: BenchmarkPageId) {
        if (page in setOf(BenchmarkPageId.CONFIGURATION, BenchmarkPageId.ADVANCED, BenchmarkPageId.DNS)) controlsFocus?.record(target)
        pageFocus.saveFocusedChild()
        session.open(target)
    }

    fun update(configuration: BenchmarkConfiguration) {
        session.configuration = configuration
        if (catalogues != null) store.save(configuration)
    }

    fun requestCancellation() {
        if (measuring && !cancelling) confirmCancel = true
    }

    fun stop(reason: String) {
        val run = active ?: return
        if (!measuring || cancelling) return
        confirmCancel = false
        cancelling = true
        run.wake.close()
        run.control.stop(reason)
    }

    fun back() {
        if (page == BenchmarkPageId.PLAN_SUMMARY) documentMessage = null
        when (page.backAction()) {
            BenchmarkBack.ANDROID -> Unit
            BenchmarkBack.PARENT -> if (!developmentBusy) session.parent()
            BenchmarkBack.CONFIRM_CANCEL -> requestCancellation()
            BenchmarkBack.CONFIGURATION -> session.configurationPage()
        }
    }

    fun start(request: BenchmarkRequest) {
        if (active != null || catalogues == null || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val latest = networks.snapshot()
        snapshot = latest
        val current = request.network.takeIf { candidate ->
            latest.physical.any { it.network == candidate.network }
        }
        val physical = if (request.fromHistory && request.plan == null) {
            current?.takeIf { latest.physical.count { network -> network.transport == it.transport } == 1 }
        } else current
        val blocked = networkProblem(latest, physical, monitorFailed)
        if (blocked != null) {
            notice = if (request.fromHistory && blocked == R.string.bench_network_missing) {
                if (request.plan == null) R.string.history_transport_unavailable else R.string.history_network_unavailable
            } else blocked
            return
        }
        if (request.fromHistory && request.plan == null &&
            request.configuration.media.values.any { networks.unavailableFamily(request.network.network, it) != null }) {
            notice = R.string.history_family_unavailable
            return
        }
        if (request.plan == null && !request.configuration.canStart(catalogues, history = request.fromHistory)) return

        pageFocus.saveFocusedChild()
        if (request.plan == null && !request.fromHistory) store.save(request.configuration)
        val keepAwake = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val wake = BenchmarkScreenWake(window.attributes.flags and keepAwake != 0,
            request = { window.addFlags(keepAwake) }, release = { window.clearFlags(keepAwake) })
        val run = ActiveBenchmark(request, wake)
        active = run
        measuring = true
        cancelling = false
        notice = null
        documentMessage = null
        onBusy(true)
        scrollState.removeState(BenchmarkPageId.RESULTS.name)
        scrollState.removeState(BenchmarkPageId.DETAILS.name)
        scrollState.removeState(BenchmarkPageId.TECHNICAL.name)
        childFocus.getValue(BenchmarkPageId.RESULTS).reset()
        session.running()
        scope.launch {
            val hold = playback.holdPreparation()
            try {
                val (result, configuredDns) = try {
                    playback.awaitPreparationRelease(run.control)
                    withContext(Dispatchers.IO) {
                        val transport = AndroidBenchmarkTransport(networks, request.network)
                        val configuredDns = networks.configuredDns(request.network.network)
                        val publish: (BenchmarkProgress) -> Unit = { run.progress.trySend(it) }
                        val result = transport.monitored(run.control) {
                            val configuration = request.configuration
                            val plan = request.plan
                            if (plan != null) runMeasurementPlan(transport, plan, run.control, progress = publish)
                            else {
                                val profiles = configuration.resolveDns(catalogues, history = request.fromHistory)
                                val programme = configuration.programme?.let { id ->
                                    checkNotNull(catalogues.programmeCatalogue.find(id))
                                }
                                if (programme != null) runBenchmark(transport, programme, configuration.selection(), profiles,
                                    configuration.settings(), run.control, catalogueRevision = catalogues.dns.revision, progress = publish)
                                else runAutomaticBenchmark(transport, catalogues, configuration.selection(), profiles,
                                    configuration.settings(), run.control, progress = publish)
                            }
                        }
                        result to configuredDns
                    }
                } finally {
                    measuring = false
                    confirmCancel = false
                    run.wake.close()
                }
                val complete = withContext(Dispatchers.IO) {
                    val original = if (request.plan == null) request.configuration.originalRecord(result.profiles) else null
                    val report = try { reports.save(result, original, configuredDns) } catch (_: IOException) { null }
                    CompletedBenchmark(request, result, report, R.string.bench_save_failed.takeIf { report == null })
                }
                session.finished(complete)
            } catch (_: ProbeFailure) {
                session.finished(CompletedBenchmark(request, null, null, R.string.bench_run_failed))
            } finally {
                hold?.close()
                run.progress.close()
                confirmCancel = false
                active = null
                cancelling = false
                onBusy(false)
            }
        }
    }

    LaunchedEffect(session.historyReplay) {
        val request = session.historyReplay ?: return@LaunchedEffect
        session.historyReplay = null
        start(request)
    }
    LaunchedEffect(networks) {
        for (ignored in changes) snapshot = networks.snapshot()
    }
    DisposableEffect(networks, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) stop("Benchmark cancelled when the app left the foreground.")
            if (event == Lifecycle.Event.ON_START) changes.trySend(Unit)
        }
        lifecycle.addObserver(observer)
        val subscription = try {
            networks.observe(changed = { changes.trySend(Unit) })
        } catch (_: RuntimeException) {
            monitorFailed = true
            null
        }
        onDispose {
            active?.wake?.close()
            if (measuring) active?.control?.stop("Benchmark page closed.")
            lifecycle.removeObserver(observer)
            subscription?.close()
            changes.close()
        }
    }
    BackHandler(enabled = page != BenchmarkPageId.CONFIGURATION) { back() }
    if (confirmCancel) {
        BenchmarkConfirm(
            R.string.bench_cancel_title, R.string.bench_cancel_message, R.string.bench_cancel,
            dismiss = { confirmCancel = false }, onConfirm = { stop("Cancelled by the user.") },
            dismissLabel = R.string.bench_continue,
            destructive = true,
        )
    }
    if (confirmRestore && page == BenchmarkPageId.ADVANCED) {
        BenchmarkConfirm(
            R.string.bench_restore_title, R.string.bench_restore_message, R.string.bench_restore,
            dismiss = { confirmRestore = false }, dismissLabel = R.string.bench_cancel_action,
            onConfirm = {
                confirmRestore = false
                val unresolved = catalogues?.let(session.configuration::unresolvedDns).orEmpty()
                val unavailable = catalogues?.let(session.configuration::unavailableProgramme)
                update(BenchmarkConfiguration(dns = setOf(CurrentNetworkDns.id) + unresolved,
                    network = session.configuration.network, programme = unavailable,
                    preview = session.configuration.preview.takeIf { unavailable != null }))
            },
        )
    }

    key(page) {
        scrollState.SaveableStateProvider(page.name) {
            if (page == BenchmarkPageId.DEVELOPMENT && development != null) {
                DevelopmentEntry(development, ::back) { busy ->
                    developmentBusy = busy
                    onBusy(busy)
                }
            } else BenchmarkPage(
                page.title().takeUnless { page == BenchmarkPageId.CONFIGURATION || page.hasSetupLayout || page.hasResultLayout },
                fallback.takeUnless { page == BenchmarkPageId.CONFIGURATION || page.hasSetupLayout }, pageFocus, controlsFocus,
                preferredFocus = when (page) {
                    BenchmarkPageId.ADVANCED -> if (session.plan == null) BenchmarkPageId.PROGRAMME else BenchmarkPageId.PLANS
                    BenchmarkPageId.PROGRAMME -> session.configuration.programme
                        ?.takeIf { catalogues?.programmeCatalogue?.isActive(it) == true } ?: R.string.bench_automatic
                    BenchmarkPageId.PLAN_SUMMARY -> R.string.bench_plan_use
                    BenchmarkPageId.ROUNDS -> session.configuration.rounds
                    BenchmarkPageId.SEGMENTS -> session.configuration.segments
                    BenchmarkPageId.PACE -> session.configuration.paceMs
                    BenchmarkPageId.ORDER -> session.configuration.order
                    BenchmarkPageId.PREVIEW -> session.configuration.preview ?: R.string.bench_automatic
                    BenchmarkPageId.RESULTS -> initialResultFocus
                    BenchmarkPageId.DETAILS -> R.string.bench_technical
                    BenchmarkPageId.TECHNICAL -> R.string.bench_back
                    else -> null
                },
            ) {
                if (!LocalMobilePageBack.current && !page.hasSetupLayout && !page.isSettingChoice &&
                    !page.hasResultLayout && page != BenchmarkPageId.CONFIGURATION) {
                    BenchmarkAction(stringResource(R.string.bench_back), ::back, Modifier.focusRequester(fallback),
                        focusId = R.string.bench_back)
                }
                when (page) {
                    BenchmarkPageId.RUNNING -> active?.let { run ->
                        BenchmarkRunning(run.startedMs, run.progress, run.request, catalogues, measuring, cancelling,
                            fallback, ::requestCancellation)
                    }
                    BenchmarkPageId.RESULTS -> session.completed?.let { completed ->
                        BenchmarkResults(
                            result, { start(completed.request) }, {
                                completed.file?.let { file ->
                                    documentMessage = null
                                    documents.exportReport(file) { controlsFocus?.restoreControl(R.string.bench_export_report) }
                                }
                            }, ::back,
                            showDetails = { details ->
                                controlsFocus?.record(details.comparison.rowFocus(details.row))
                                pageFocus.saveFocusedChild()
                                scrollState.removeState(BenchmarkPageId.DETAILS.name)
                                scrollState.removeState(BenchmarkPageId.TECHNICAL.name)
                                childFocus.getValue(BenchmarkPageId.DETAILS).reset()
                                childFocus.getValue(BenchmarkPageId.TECHNICAL).reset()
                                session.showDetails(details)
                            },
                            notice = notice?.let { stringResource(it) },
                            documentMessage = documentMessage,
                            canExport = completed.file != null && !documents.exporting,
                            problem = completed.problem,
                        )
                    }
                    BenchmarkPageId.DETAILS, BenchmarkPageId.TECHNICAL -> {
                        val details = session.details
                        if (details != null && result != null) {
                            if (page == BenchmarkPageId.TECHNICAL) BenchmarkTechnical(result, details, ::back)
                            else BenchmarkDetails(result, details, technical = {
                                controlsFocus?.record(R.string.bench_technical)
                                open(BenchmarkPageId.TECHNICAL)
                            })
                        }
                    }
                    BenchmarkPageId.CONFIGURATION -> {
                        val blocked = networkProblem(snapshot, selected, monitorFailed)
                        val families = session.plan?.plan?.settings?.families ?: session.configuration.media.values
                        val unavailable = if (selected == null) emptyList()
                            else families.filter { networks.unavailableFamily(selected.network, it) != null }
                        BenchmarkSetup(session, catalogues, selected, blocked, unavailable, notice, ::open) {
                            if (selected != null) start(BenchmarkRequest(session.configuration, selected, session.plan))
                        }
                    }
                    BenchmarkPageId.DNS -> BenchmarkDnsSetup(
                        session.configuration, catalogues, ::update, { open(BenchmarkPageId.PROFILES) },
                    )
                    BenchmarkPageId.PROFILES -> AdvancedDnsSetup(session.configuration, catalogues, ::update)
                    BenchmarkPageId.ADVANCED -> AdvancedSettings(session, catalogues, ::open) { confirmRestore = true }
                    BenchmarkPageId.PROGRAMME -> BenchmarkMaterial(session, catalogues, ::open, ::update)
                    BenchmarkPageId.QUALITY -> BenchmarkQuality(session, { open(BenchmarkPageId.PLANS) }, ::update)
                    BenchmarkPageId.MEDIA -> {
                        val unavailable = if (selected == null) emptyList()
                            else MediaFamilies.BOTH.values.filter { networks.unavailableFamily(selected.network, it) != null }
                        BenchmarkMediaFamily(session.configuration, unavailable, networkProblem(snapshot, selected, monitorFailed),
                            ::update)
                    }
                    BenchmarkPageId.PARAMETERS -> BenchmarkParameters(session.configuration, ::open, ::update)
                    BenchmarkPageId.NETWORK -> {
                        BenchmarkNetworkSetup(
                            snapshot, selected, session.configuration.network == null,
                            networkProblem(snapshot, selected, monitorFailed),
                            select = { network ->
                                session.networkHandle = network?.network?.networkHandle
                                update(session.configuration.copy(network = PhysicalPreference.entries.firstOrNull { it.transport == network?.transport }))
                            },
                        )
                    }
                    BenchmarkPageId.PLANS -> {
                        val plan = session.plan
                        BenchmarkPlans(plan, session.completed?.result, development != null, documents.exporting, documentMessage,
                            onImport = {
                                documentMessage = null
                                controlsFocus?.record(R.string.bench_plan_import)
                                documents.importPlan()
                            },
                            onClear = { session.plan = null; documentMessage = null },
                            onFix = { round ->
                                try {
                                    val available = catalogues ?: throw PlanError("The resolver catalogue is unavailable.")
                                    val fixed = requireNotNull(plan).plan.fixedTo(round).resolve(available)
                                    controlsFocus?.record(R.string.bench_plan_fix)
                                    session.previewPlan(fixed)
                                } catch (_: PlanError) {
                                    documentMessage = resources.getString(R.string.bench_plan_invalid)
                                }
                            }, onSave = {
                                if (plan != null) {
                                    documentMessage = null
                                    documents.exportPlan(plan.plan) { controlsFocus?.restoreControl(R.string.bench_plan_save) }
                                }
                            }, onDevelopment = { open(BenchmarkPageId.DEVELOPMENT) }, back = ::back)
                    }
                    BenchmarkPageId.PLAN_SUMMARY -> session.pendingPlan?.let { pending ->
                        BenchmarkPlanPreview(pending, use = {
                            documentMessage = null
                            session.usePendingPlan()
                        }, back = ::back)
                    }
                    else -> {
                        BenchmarkSettingChoices(page, session, ::update)
                        if (page.isSettingChoice) SetupDone(::back)
                    }
                }
            }
        }
    }
}

internal val BenchmarkPageId.hasResultLayout: Boolean
    get() = when (this) {
        BenchmarkPageId.RUNNING, BenchmarkPageId.RESULTS, BenchmarkPageId.DETAILS, BenchmarkPageId.TECHNICAL -> true
        else -> false
    }

internal val BenchmarkPageId.hasSetupLayout: Boolean
    get() = when (this) {
        BenchmarkPageId.DNS, BenchmarkPageId.NETWORK, BenchmarkPageId.PROFILES, BenchmarkPageId.ADVANCED,
        BenchmarkPageId.PROGRAMME, BenchmarkPageId.QUALITY, BenchmarkPageId.MEDIA, BenchmarkPageId.PARAMETERS,
        BenchmarkPageId.PLANS, BenchmarkPageId.PLAN_SUMMARY -> true
        else -> false
    }

private val BenchmarkPageId.isSettingChoice: Boolean
    get() = when (this) {
        BenchmarkPageId.PREVIEW, BenchmarkPageId.ROUNDS, BenchmarkPageId.SEGMENTS,
        BenchmarkPageId.ORDER, BenchmarkPageId.PACE -> true
        else -> false
    }

private fun selectedNetwork(snapshot: NetworkSnapshot, preference: PhysicalPreference?, handle: Long?): PhysicalNetwork? =
    if (preference == null) snapshot.physical.firstOrNull { it.isDefault } ?: snapshot.physical.firstOrNull()
    else snapshot.physical.firstOrNull { it.network.networkHandle == handle && it.transport == preference.transport }
        ?: preference.uniqueConnection(snapshot.physical, PhysicalNetwork::transport).takeIf { handle == null }

internal fun NetworkSnapshot.recordedNetwork(route: String) =
    physical.singleOrNull { "selected_android_network · ${it.label}" == route }

internal fun networkProblem(snapshot: NetworkSnapshot, selected: PhysicalNetwork?, monitorFailed: Boolean): Int? = when {
    snapshot.blockedReason == VPN_PRESENT -> R.string.bench_vpn
    monitorFailed -> R.string.bench_monitor_failed
    snapshot.physical.isEmpty() -> R.string.bench_no_network
    snapshot.blockedReason != null -> R.string.bench_no_default_network
    selected == null -> R.string.bench_network_missing
    else -> null
}

private fun BenchmarkPageId.title() = when (this) {
    BenchmarkPageId.CONFIGURATION -> R.string.nav_benchmark
    BenchmarkPageId.DNS -> R.string.bench_dns
    BenchmarkPageId.NETWORK -> R.string.bench_network
    BenchmarkPageId.ADVANCED -> R.string.bench_advanced
    BenchmarkPageId.PROFILES -> R.string.bench_profiles
    BenchmarkPageId.PROGRAMME -> R.string.bench_material
    BenchmarkPageId.PREVIEW -> R.string.bench_preview
    BenchmarkPageId.QUALITY -> R.string.bench_quality
    BenchmarkPageId.MEDIA -> R.string.bench_media_family
    BenchmarkPageId.PARAMETERS -> R.string.bench_parameters
    BenchmarkPageId.ROUNDS -> R.string.bench_rounds
    BenchmarkPageId.SEGMENTS -> R.string.bench_segments
    BenchmarkPageId.ORDER -> R.string.bench_order
    BenchmarkPageId.PACE -> R.string.bench_pacing
    BenchmarkPageId.PLANS -> R.string.bench_plans
    BenchmarkPageId.PLAN_SUMMARY -> R.string.bench_plan_preview
    BenchmarkPageId.DEVELOPMENT -> R.string.bench_development
    BenchmarkPageId.RUNNING -> R.string.bench_running
    BenchmarkPageId.RESULTS -> R.string.bench_results
    BenchmarkPageId.DETAILS -> R.string.bench_details
    BenchmarkPageId.TECHNICAL -> R.string.bench_technical
}
