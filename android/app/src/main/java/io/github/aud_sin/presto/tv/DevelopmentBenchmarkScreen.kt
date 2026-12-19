package io.github.aud_sin.presto.tv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.measurement.AssetSelection
import io.github.aud_sin.presto.tv.measurement.BenchmarkMode
import io.github.aud_sin.presto.tv.measurement.BenchmarkProgress
import io.github.aud_sin.presto.tv.measurement.BenchmarkResult
import io.github.aud_sin.presto.tv.measurement.BenchmarkSettings
import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.measurement.BudgetLedger
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DEFAULT_GROUP
import io.github.aud_sin.presto.tv.measurement.ExecutionPolicy
import io.github.aud_sin.presto.tv.measurement.LedgerBalance
import io.github.aud_sin.presto.tv.measurement.LedgerError
import io.github.aud_sin.presto.tv.measurement.MeasurementPlan
import io.github.aud_sin.presto.tv.measurement.PlanError
import io.github.aud_sin.presto.tv.measurement.ResolverGroup
import io.github.aud_sin.presto.tv.measurement.controlledDefaults
import io.github.aud_sin.presto.tv.measurement.runBenchmark
import io.github.aud_sin.presto.tv.measurement.runMeasurementPlan
import io.github.aud_sin.presto.tv.network.AndroidBenchmarkTransport
import io.github.aud_sin.presto.tv.network.AndroidNetworks
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.playback.CheckpointEntry
import io.github.aud_sin.presto.tv.ui.Destination
import io.github.aud_sin.presto.tv.ui.LegacyEvidenceLayout
import io.github.aud_sin.presto.tv.ui.LocalPrestoColours
import io.github.aud_sin.presto.tv.ui.PageTitle
import io.github.aud_sin.presto.tv.ui.PrestoButton
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class ManualExecution(val label: String, val mode: BenchmarkMode) {
    ORDINARY("Ordinary complete segment", BenchmarkMode.STANDARD),
    CONTROLLED_QUICK("Controlled Quick range", BenchmarkMode.QUICK),
    CONTROLLED_STANDARD("Controlled Standard complete segment", BenchmarkMode.STANDARD),
}

internal class BenchmarkUiSession {
    var networkHandle by mutableStateOf<Long?>(null)
    var programmeIndex by mutableStateOf(0)
    var execution by mutableStateOf(ManualExecution.ORDINARY)
    var mediaFamilies by mutableStateOf(listOf(4))
    var useCurrentNetworkDns by mutableStateOf(true)
    var result by mutableStateOf<BenchmarkResult?>(null)
    var reportMessage by mutableStateOf<String?>(null)
    var loadedPlan by mutableStateOf<MeasurementPlan?>(null)
    val selectedProfiles = mutableStateMapOf<String, String>()
}

@Composable
internal fun DevelopmentBenchmarkScreen(
    networks: AndroidNetworks,
    lifecycle: Lifecycle,
    catalogues: Catalogues?,
    fixed: Result<FixedBenchmarkInput?>,
    session: BenchmarkUiSession,
    playback: io.github.aud_sin.presto.tv.playback.PlaybackFeature,
    onBusy: (Boolean) -> Unit,
) = with(session) {
    val context = LocalContext.current
    val reportStore = remember(context) { BenchmarkReportStore(context.filesDir) }
    val ledgerStore = remember(context) { AndroidLedgerStore(context.filesDir) }
    val scope = rememberCoroutineScope()
    val changes = remember { Channel<Unit>(Channel.CONFLATED) }
    val updates = remember { Channel<BenchmarkProgress>(Channel.CONFLATED) }
    var snapshot by remember(networks) { mutableStateOf(networks.snapshot()) }
    var monitorFailed by remember { mutableStateOf(false) }
    var active by remember { mutableStateOf<ProbeControl?>(null) }
    var cancelling by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<BenchmarkProgress?>(null) }
    var latestReport by remember { mutableStateOf<File?>(null) }
    var ledgers by remember { mutableStateOf(emptyList<File>()) }
    var ledgerName by rememberSaveable { mutableStateOf<String?>(null) }
    var balance by remember { mutableStateOf<LedgerBalance?>(null) }
    var ledgerProblem by remember { mutableStateOf<String?>(null) }
    var ledgerRefresh by remember { mutableStateOf(0) }
    var editingFiles by remember { mutableStateOf(false) }
    val documents = rememberBenchmarkDocuments(catalogues, onPlan = {
        if (active != null) throw PlanError("Finish the active run before loading another plan.")
        it.resolve(catalogues ?: throw PlanError("The resolver catalogue is unavailable."))
        loadedPlan = it
    }, message = { reportMessage = it }, technicalErrors = true)
    val fixedInput = fixed.getOrNull()
    val selected = snapshot.physical.firstOrNull { it.network.networkHandle == networkHandle }
        ?: snapshot.physical.firstOrNull()
    val programmeCatalogue = catalogues?.programmeCatalogue
    val programmes = programmeCatalogue?.automaticCandidates().orEmpty()
    val programme = if (fixedInput == null) programmes.getOrNull(programmeIndex)
        else programmeCatalogue?.find(fixedInput.programme)?.takeIf {
            execution != ManualExecution.ORDINARY || programmeCatalogue.isActive(it.id)
        }
    val manualProfiles = if (execution == ManualExecution.ORDINARY) catalogues?.activeProfiles?.values?.flatten()
        else catalogues?.profiles
    val resolverChoices = listOf("chongqing", "hinet", "alidns").mapNotNull { id ->
        manualProfiles.orEmpty().filter { it.resolver == id }.takeIf { it.isNotEmpty() }?.let { id to it }
    }.toMap()
    val profiles = resolverChoices.mapNotNull { (id, options) -> options.find { it.id == selectedProfiles[id] } }
    val dnsSelections = if (useCurrentNetworkDns) profiles + CurrentNetworkDns else profiles
    val selection = fixedInput?.selection ?: AssetSelection()
    val manualSettings = remember(execution, mediaFamilies) {
        val policy = if (execution == ManualExecution.ORDINARY) ExecutionPolicy.Ordinary else controlledDefaults(execution.mode)
        BenchmarkSettings(execution.mode, execution = policy, families = mediaFamilies)
    }
    val ordinary = manualSettings.execution == ExecutionPolicy.Ordinary
    val manualRun = loadedPlan == null && programme != null && dnsSelections.isNotEmpty() &&
        (ordinary || useCurrentNetworkDns)
    val draft = remember(programme, selection, profiles, manualSettings, useCurrentNetworkDns) {
        runCatching {
            if (programme == null || profiles.isEmpty() || useCurrentNetworkDns || ordinary) null
            else MeasurementPlan(programme.id, selection,
                listOf(ResolverGroup(DEFAULT_GROUP, profiles.map { it.id })), emptyList(),
                manualSettings)
        }
    }
    val plan = loadedPlan ?: draft.getOrNull()
    val resolved = remember(plan, catalogues) { if (plan != null && catalogues != null) plan.resolve(catalogues) else null }
    val limits = plan?.limits ?: manualSettings.controlled?.takeIf { manualRun }
    val ledger = ledgers.firstOrNull { limits != null && it.name == ledgerName }
    val block = snapshot.blockedReason ?: when {
        monitorFailed -> "Network monitoring is unavailable."
        loadedPlan == null && fixed.isFailure -> "The development selection is invalid."
        loadedPlan == null && fixedInput != null && programme == null -> "The fixed programme is unavailable for this execution."
        loadedPlan == null && draft.isFailure -> draft.exceptionOrNull()?.message
        resolved == null && !manualRun -> "Choose a programme and at least one DNS option."
        limits != null && ledgerName != null && balance == null -> ledgerProblem ?: "Reading the shared budget ledger…"
        else -> null
    }
    val editable = active == null && !editingFiles && !documents.exporting

    LaunchedEffect(networks) {
        for (ignored in changes) snapshot = networks.snapshot()
    }
    LaunchedEffect(updates) {
        for (update in updates) progress = update
    }
    LaunchedEffect(reportStore) {
        latestReport = withContext(Dispatchers.IO) { reportStore.latest() }
    }
    LaunchedEffect(ledgerStore) {
        ledgers = withContext(Dispatchers.IO) { ledgerStore.list() }
        if (ledgers.none { it.name == ledgerName }) ledgerName = null
    }
    LaunchedEffect(ledger, ledgerRefresh) {
        balance = null
        ledgerProblem = null
        if (ledger != null) {
            try {
                balance = withContext(Dispatchers.IO) { ledgerStore.balance(ledger) }
            } catch (error: LedgerError) {
                ledgerProblem = error.message
            }
        }
    }
    DisposableEffect(networks, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) active?.stop("Benchmark cancelled when the app left the foreground.")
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
            active?.stop("Benchmark page closed.")
            lifecycle.removeObserver(observer)
            subscription?.close()
            changes.close()
            updates.close()
        }
    }

    LegacyEvidenceLayout(
        controls = {
            PageTitle(Destination.BENCHMARK.label)
            CheckpointEntry(editable)
            PrestoButton(enabled = editable && latestReport != null,
                onClick = { latestReport?.let { documents.exportReport(it) {} } }) { Text("Export latest JSON") }
            if (snapshot.physical.size > 1) {
                PrestoButton(enabled = active == null, onClick = {
                    val next = (snapshot.physical.indexOfFirst { it == selected } + 1) % snapshot.physical.size
                    networkHandle = snapshot.physical[next].network.networkHandle
                }) { Text(selected?.label ?: "Select network") }
            } else Text(selected?.transport ?: "No Wi-Fi or Ethernet")
            if (loadedPlan == null) {
                PrestoButton(enabled = editable && fixedInput == null && programmes.size > 1, onClick = {
                    programmeIndex = (programmeIndex + 1) % programmes.size
                }) { Text(programme?.title ?: "Programme unavailable") }
                PrestoButton(enabled = editable, onClick = {
                    execution = ManualExecution.entries[(execution.ordinal + 1) % ManualExecution.entries.size]
                }) { Text(execution.label) }
                PrestoButton(enabled = editable, onClick = {
                    mediaFamilies = when (mediaFamilies) {
                        listOf(4) -> listOf(6)
                        listOf(6) -> listOf(4, 6)
                        else -> listOf(4)
                    }
                }) { Text("Media · ${mediaFamilies.joinToString(" + ") { "IPv$it" }}") }
                PrestoButton(enabled = editable, onClick = { useCurrentNetworkDns = !useCurrentNetworkDns }) {
                    val state = if (useCurrentNetworkDns) "On" else "Off"
                    Text("${stringResource(R.string.current_network_dns)} · $state")
                }
                for ((id, options) in resolverChoices) {
                    val index = options.indexOfFirst { it.id == selectedProfiles[id] }
                    val profile = options.getOrNull(index)
                    PrestoButton(enabled = editable, onClick = {
                        val next = options.getOrNull(index + 1)
                        if (next == null) selectedProfiles.remove(id) else selectedProfiles[id] = next.id
                    }) {
                        Text("${options.first().name} · " + (profile?.let { "${it.protocol.name} · DNS IPv${it.family}" } ?: "Off"))
                    }
                }
            } else {
                PrestoButton(enabled = editable, onClick = { loadedPlan = null }) { Text("Use manual selection") }
            }
            PrestoButton(enabled = editable, onClick = documents.importPlan) { Text("Import plan JSON") }
            PrestoButton(enabled = editable && plan != null, onClick = {
                if (plan != null) documents.exportPlan(plan) {}
            }) { Text("Save plan JSON") }
            val measured = result?.takeIf { it.plan != null }?.rounds
                ?.lastOrNull { it.comparable && it.asset != null && it.segments.isNotEmpty() }
            PrestoButton(enabled = editable && measured != null, onClick = {
                if (measured != null) {
                    try {
                        loadedPlan = result?.plan?.fixedTo(measured)
                        reportMessage = "The measured preview, rendition and sequences are fixed in the active plan."
                    } catch (error: PlanError) {
                        reportMessage = error.message
                    }
                }
            }) { Text("Use measured selection") }
            if (limits != null) {
                PrestoButton(enabled = editable && ledgers.isNotEmpty(), onClick = {
                    val index = ledgers.indexOf(ledger)
                    balance = null
                    ledgerName = ledgers.getOrNull(index + 1)?.name
                }) { Text(if (ledger == null) "No shared ledger" else "Ledger ${ledgers.indexOf(ledger) + 1} of ${ledgers.size}") }
                PrestoButton(enabled = editable, onClick = {
                    editingFiles = true
                    onBusy(true)
                    scope.launch {
                        try {
                            val (file, available) = withContext(Dispatchers.IO) {
                                ledgerStore.create(limits.maxBytes, limits.maxRequests) to ledgerStore.list()
                            }
                            ledgers = available
                            balance = null
                            ledgerName = file.name
                        } catch (_: IOException) {
                            reportMessage = "Could not create the shared budget ledger."
                        } finally {
                            editingFiles = false
                            onBusy(false)
                        }
                    }
                }) { Text(if (manualRun) "Create ledger from run limits" else "Create ledger from plan limits") }
            }
            block?.let { Text(it, color = LocalPrestoColours.current.warning) }
            PrestoButton(enabled = if (active != null) !cancelling else editable && block == null && selected != null, onClick = {
                val running = active
                if (running != null) {
                    cancelling = true
                    running.stop("Cancelled by the user.")
                } else if (selected != null && (resolved != null || manualRun)) {
                    val control = ProbeControl()
                    val transport = AndroidBenchmarkTransport(networks, selected)
                    active = control
                    onBusy(true)
                    result = null
                    progress = null
                    reportMessage = null
                    scope.launch {
                        val hold = playback.holdPreparation()
                        try {
                            playback.awaitPreparationRelease(control)
                            val (measured, saved) = withContext(Dispatchers.IO) {
                                val configuredDns = networks.configuredDns(selected.network)
                                val measured = transport.monitored(control) {
                                    val run = { shared: BudgetLedger? ->
                                        if (resolved != null) {
                                            runMeasurementPlan(transport, resolved, control, shared) { updates.trySend(it) }
                                        } else {
                                            runBenchmark(transport, requireNotNull(programme), selection,
                                                dnsSelections, manualSettings, control, shared, catalogues?.dns?.revision) { updates.trySend(it) }
                                        }
                                    }
                                    if (ledger == null) run(null) else ledgerStore.run(ledger, run)
                                }
                                val saved = try {
                                    reportStore.save(measured, configuredDns = configuredDns)
                                } catch (_: IOException) { null }
                                measured to saved
                            }
                            result = measured
                            if (saved != null) latestReport = saved
                            reportMessage = if (saved == null) "Could not save the benchmark JSON." else "Benchmark JSON saved."
                        } catch (error: io.github.aud_sin.presto.tv.network.ProbeFailure) {
                            reportMessage = error.message
                        } catch (error: LedgerError) {
                            reportMessage = error.message
                        } catch (_: IOException) {
                            reportMessage = "Could not access the shared budget ledger."
                        } finally {
                            hold?.close()
                            if (ledger != null) balance = null
                            ledgerRefresh++
                            active = null
                            cancelling = false
                            onBusy(false)
                        }
                    }
                }
            }) { Text(if (active == null) "Start benchmark" else if (cancelling) "Cancelling…" else "Cancel") }
        },
        evidence = { modifier ->
            TvResultPanel(modifier, result) {
                if (plan != null) PlanEvidence(plan, balance, ledgerName != null)
                if (manualRun && ordinary) Text("Ordinary execution cannot be exported as a version 1 measurement plan.")
                if (manualRun && !ordinary && limits != null) {
                    Text("Current network DNS cannot be exported as a version 1 measurement plan.")
                    Text("Budget ${limits.maxBytes} B · ${limits.maxRequests} attempts · ${limits.runTimeoutMs / 1000.0} s for the run")
                }
                balance?.takeIf { ledger != null }?.let {
                    Text("Ledger remaining ${it.remainingBytes}/${it.maxBytes} B · " +
                        "${it.remainingRequests}/${it.maxRequests} attempts")
                    if (it.uncertainBytes > 0) Text("Unsettled reservations ${it.uncertainBytes} B")
                }
                if (active != null) Text(progress?.step ?: "Preparing benchmark…")
                reportMessage?.let { Text(it) }
                val usage = result?.budget ?: progress?.budget?.takeIf { active != null }
                if (usage != null) {
                    val maximum = usage.maxRequests?.let { "/$it" }.orEmpty()
                    Text("Used ${usage.bytesReceived} B · ${usage.requestsUsed}$maximum attempts")
                }
                result?.let { BenchmarkEvidence(it) }
            }
        },
    )
}

@Composable
private fun PlanEvidence(plan: MeasurementPlan, balance: LedgerBalance?, shared: Boolean) {
    val settings = plan.settings
    val limits = plan.limits
    val selection = plan.selection
    val workload = selection.sequences.joinToString().ifEmpty { "${settings.segments} automatic per round" }
    Text("${settings.mode.name.label()} · ${settings.families.joinToString(" + ") { "IPv$it" }} media · " +
        "${settings.rounds} round(s) · ${settings.order.name.label()} · Seed ${settings.seed}",
        style = MaterialTheme.typography.titleMedium)
    Text("DNS questions ${settings.recordTypes.joinToString()}")
    Text("Programme ${plan.programmeId}")
    Text("Preview ${selection.preview ?: "automatic"} · Variant ${selection.variant ?: "automatic"} · Pathway ${selection.pathway ?: "automatic"}")
    Text("Sequences $workload")
    val constraints = listOfNotNull(selection.resolution?.let { "${it.first}×${it.second}" },
        selection.requiredCodecs, selection.videoRange)
    if (constraints.isNotEmpty()) Text(constraints.joinToString(" · "))
    for (group in plan.groups) Text("${group.id} · ${group.profiles.joinToString()}")
    if (plan.controls.isNotEmpty()) Text("Controls ${plan.controls.joinToString()}")
    Text("Budget ${limits.maxBytes} B · ${limits.maxRequests} attempts · ${limits.runTimeoutMs / 1000.0} s for the run")
    Text("Object cap ${settings.objectCap} B" + if (settings.mode == BenchmarkMode.QUICK) " · Range ${settings.quickRange} B" else "")
    Text("HTTPS ${settings.httpsTimeoutMs / 1000.0} s · DNS ${settings.dnsTimeoutMs / 1000.0} s · Pace ${settings.paceMs / 1000.0} s")
    if (!shared || balance != null) {
        Text("Available to run ${minOf(limits.maxBytes, balance?.remainingBytes ?: limits.maxBytes)} B · " +
            "${minOf(limits.maxRequests, balance?.remainingRequests ?: limits.maxRequests)} attempts")
    }
}

@Composable
private fun BenchmarkEvidence(result: BenchmarkResult) {
    Text("${result.settings.mode.name.label()} result", style = MaterialTheme.typography.titleLarge)
    Text("Upstream path unverified", color = LocalPrestoColours.current.warning)
    result.stopped?.let { Text(it.reason) }
    for ((group, families) in result.groupRankings) {
        for ((family, rows) in families) {
            Text("$group · IPv$family media", style = MaterialTheme.typography.titleMedium)
            for (row in rows) {
                val rank = row.rank?.let { "Rank $it" } ?: "Unranked"
                val provisional = if (row.provisional) " · Provisional" else ""
                val source = if (row.profile == CurrentNetworkDns.id) stringResource(R.string.current_network_dns) else row.profile
                Text("$source · $rank$provisional", style = MaterialTheme.typography.titleMedium)
                val onTime = if (result.settings.mode == BenchmarkMode.STANDARD) "On time ${row.onTimeRate.percent()} · " else ""
                Text("${onTime}HTTP completion ${row.successRate.percent()}")
                val ratio = row.roundMedianDeliveryRatio.median?.decimal() ?: "unknown"
                Text("Median round ratio $ratio · Median E2E ${row.endToEndMbps.median.speed()}")
            }
        }
    }
    for (step in result.discovery) {
        Text("Discovery · ${step.transfer.hostname} · ${step.transfer.outcome.name.label()} · ${step.transfer.bytes} B")
        step.transfer.detail?.let { Text(it) }
    }
    for (round in result.rounds) {
        Text("Round ${round.number} · ${round.group} · IPv${round.family} media · ${round.status.name.label()}",
            style = MaterialTheme.typography.titleMedium)
        round.error?.let { Text(it) }
        round.asset?.let { asset ->
            val rendition = asset.rendition
            Text("${asset.previewTitle} · ${rendition.width}×${rendition.height}")
            Text("Pathway ${rendition.pathway ?: "unlabelled"} · Variant ${rendition.stableVariant ?: "unknown"}")
        }
        for (lookup in round.dns.takeIf { round.family == result.settings.families.first() }.orEmpty()) {
            val platform = lookup.platform
            val source = if (platform == null) lookup.profile else stringResource(R.string.current_network_dns)
            val question = lookup.recordType?.name ?: "Address lookup"
            val elapsed = lookup.targetElapsedMs?.let { " · $it ms" }.orEmpty()
            Text("DNS $question · $source · ${lookup.status.name.label()}$elapsed")
            if (lookup.addresses.isNotEmpty()) Text("Addresses · ${lookup.addresses.joinToString()}")
            platform?.result?.detail?.let { Text(it) }
            for (attempt in lookup.attempts) {
                val fallback = attempt.fallbackCause?.let { " · Fallback after ${it.name.label()}" }.orEmpty()
                Text("${attempt.protocol.name} · ${attempt.status.name.label()} · ${attempt.elapsedMs} ms$fallback")
                if (attempt.tlsVerified) Text("TLS verified · ${attempt.tlsVersion ?: "unknown"}")
                if (attempt.local != null || attempt.peer != null) {
                    Text("Socket ${attempt.local ?: "unknown"} → ${attempt.peer ?: "unknown"}")
                }
                attempt.detail?.let { Text(it) }
            }
        }
        round.admission?.let { admission ->
            Text("Admission · ${admission.requiredRequests} requests · ${admission.requiredBytes} B")
            round.allowance?.let { Text("Available · ${it.requests} requests · ${it.bytes} B") }
        }
        for (sample in round.samples) {
            val transfer = sample.transfer
            val status = transfer.status?.let { " · HTTP $it" }.orEmpty()
            Text("Download · ${sample.job.address} · ${transfer.outcome.name.label()}$status · ${transfer.bytes} B")
            Text(sample.job.profiles.joinToString())
            if (transfer.route.local != null || transfer.route.peer != null) {
                Text("Socket ${transfer.route.local ?: "unknown"} → ${transfer.route.peer ?: "unknown"}")
            }
            if (transfer.tlsVerified) {
                Text("TLS verified · ${transfer.route.tlsVersion ?: "unknown"}")
                Text("Host ${transfer.route.httpHost ?: "unknown"} · SNI ${transfer.route.sni ?: "unknown"}")
            }
            transfer.expectedBytes?.let { Text("Expected $it B · Elapsed ${transfer.totalSeconds.decimal()} s") }
            transfer.detail?.let { Text(it) }
            if (transfer.bytes > 0) {
                Text("E2E ${transfer.e2eMbps.speed()} · After headers ${transfer.payloadMbpsAfterHeaders.speed()}")
            }
            for (segment in sample.segments) {
                val delivery = when (segment.onTime) { true -> "On time"; false -> "Missed deadline"; null -> "Range probe" }
                val ratio = segment.downloadToDuration?.let { " · Ratio ${it.decimal()}" }.orEmpty()
                Text("Sequence ${segment.sequence} · EXTINF ${segment.durationSeconds.decimal()} s$ratio · $delivery")
            }
        }
    }
}

private fun String.label(): String = lowercase().replace('_', ' ').replaceFirstChar { it.titlecase() }
private fun Double?.speed(): String = this?.let { String.format(Locale.UK, "%.2f Mbit/s", it) } ?: "unknown"
private fun Double?.percent(): String = this?.let { String.format(Locale.UK, "%.1f%%", it * 100) } ?: "unknown"
private fun Double.decimal(): String = String.format(Locale.UK, "%.3f", this)
