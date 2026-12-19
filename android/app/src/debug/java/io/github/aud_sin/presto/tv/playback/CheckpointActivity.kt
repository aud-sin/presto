package io.github.aud_sin.presto.tv.playback

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.media3.exoplayer.upstream.BandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.parseAddress
import io.github.aud_sin.presto.tv.measurement.parseHlsManifest
import io.github.aud_sin.presto.tv.measurement.parseIpv4
import io.github.aud_sin.presto.tv.network.AndroidNetworks
import io.github.aud_sin.presto.tv.playback.setup.At2Initialisation
import io.github.aud_sin.presto.tv.playback.setup.AutomaticSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.ExactSetupAudio
import io.github.aud_sin.presto.tv.playback.setup.NativeAt2Assessment
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence
import io.github.aud_sin.presto.tv.playback.setup.assessPlaybackCompatibility
import io.github.aud_sin.presto.tv.ui.LocalPrestoColours
import io.github.aud_sin.presto.tv.ui.PlaybackSetupScreen
import io.github.aud_sin.presto.tv.ui.PrestoButton
import io.github.aud_sin.presto.tv.ui.PrestoTheme
import io.github.aud_sin.presto.tv.ui.UiLanguage
import io.github.aud_sin.presto.tv.ui.UiPreferences
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl

private const val CHECKPOINT_TAG = "PrestoCheckpointV"
private const val TRANSITION = "native-transition"
private fun directory(context: Context) = File(context.noBackupFilesDir, "checkpoint-v")

@Composable
internal fun CheckpointEntry(enabled: Boolean) {
    val context = LocalContext.current
    val configured = remember(context) { File(directory(context), "peer.txt").isFile }
    if (configured) PrestoButton(enabled = enabled, onClick = {
        context.startActivity(Intent(context, CheckpointActivity::class.java))
    }) { Text(stringResource(R.string.checkpoint_open)) }
}

internal fun ComponentActivity.openSupplementaryCheckpoint(allowSetupEntry: Boolean) {
    if (intent.action == CONTROLLED_PLAYBACK_ACTION) {
        if (allowSetupEntry) startActivity(Intent(this, ControlledPlaybackActivity::class.java))
        return
    }
    if (allowSetupEntry && intent.action == PLAYBACK_SETUP_CHECKPOINT_ACTION) {
        val request = intent
        request.action = null
        val assessmentInput = consumeAt2CheckpointInput(this)
        if (assessmentInput != null) {
            startActivity(Intent(this, CheckpointActivity::class.java).apply {
                putExtra(AT2_CHECKPOINT_INPUT, assessmentInput)
            })
            finish()
            return
        }
        startActivity(Intent(this, CheckpointActivity::class.java).apply {
            action = PLAYBACK_SETUP_CHECKPOINT_ACTION
            putExtra("language", request.getStringExtra("language"))
            putExtra("appearance", request.getStringExtra("appearance"))
            putExtra("material_failure", request.getBooleanExtra("material_failure", false))
            request.playbackSetupFixtureControls().write(
                putString = { name, value -> putExtra(name, value) },
                putInt = { name, value -> putExtra(name, value) },
            )
        })
        return
    }
    if (intent.action != "io.github.aud_sin.presto.tv.SUPPLEMENTARY_CHECKPOINT") return
    if (intent.getBooleanExtra(TRANSITION, false)) {
        if (File(noBackupFilesDir, "$TRANSITION/run").isFile) {
            startActivity(Intent(this, CheckpointActivity::class.java).putExtra(TRANSITION, true))
        }
        return
    }
    if (intent.getBooleanExtra(PQ_ENTRY, false)) {
        if (File(noBackupFilesDir, "$PQ_VERSION/go.json").isFile) {
            startActivity(Intent(this, CheckpointActivity::class.java).putExtra(PQ_ENTRY, true))
        }
        return
    }
    if (intent.getBooleanExtra("q5_runtime", false)) {
        if (File(noBackupFilesDir, "$Q5_DIRECTORY/open.json").isFile) {
            startActivity(Intent(this, CheckpointActivity::class.java).putExtra("q5_runtime", true))
        }
        return
    }
    val marker = File(noBackupFilesDir, "$SUPPLEMENTARY_DIRECTORY/open.json")
    if (marker.isFile) startActivity(Intent(this, CheckpointActivity::class.java).putExtra("supplementary", true))
}

class CheckpointActivity : ComponentActivity() {
    private class Running(val native: NativePlaybackAttempt, val admission: CheckpointAdmission,
        val supplementary: SupplementaryAttempt? = null, val resources: SupplementaryResources? = null,
        val q5: Q5RuntimeObservation? = null)

    private var running by mutableStateOf<Running?>(null)
    private var supplementaryMode = false
    private var q5Mode = false
    private var transitionMode = false
    private var busy by mutableStateOf(false)
    private var setupFailed by mutableStateOf(false)
    private var unresolvedRetirement by mutableStateOf(false)
    private var meterAdmission: PlaybackMeterAdmission<DefaultBandwidthMeter>? = null
    private var pqJob: kotlinx.coroutines.Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getBooleanExtra(PQ_ENTRY, false)) {
            if (savedInstanceState != null) finish()
            else pqJob = lifecycleScope.launch { runPqCheckpoint() }
            return
        }
        val assessmentInput = intent.getStringExtra(AT2_CHECKPOINT_INPUT)
        if (assessmentInput != null || intent.getBooleanExtra("at2_checkpoint_started", false)) {
            intent.removeExtra(AT2_CHECKPOINT_INPUT)
            intent.putExtra("at2_checkpoint_started", true)
            if (savedInstanceState != null || assessmentInput == null) {
                finish()
                return
            }
            lifecycleScope.launch {
                try {
                    runAt2Checkpoint(applicationContext, assessmentInput)
                } finally {
                    finish()
                }
            }
            return
        }
        if (intent.action == PLAYBACK_SETUP_CHECKPOINT_ACTION) {
            val model = ViewModelProvider(this)[PlaybackSetupCheckpoint::class.java]
            if (savedInstanceState == null) model.enter(this, intent.getBooleanExtra("material_failure", false))
            val host = model.host
            if (host == null) {
                finish()
                return
            }
            val preferences = playbackSetupCheckpointPreferences(this)
            setContent {
                PrestoTheme(preferences, controlsLocked = false) {
                    PlaybackSetupScreen(host, preferences.language) {
                        model.leave()
                        finish()
                    }
                }
            }
            return
        }
        supplementaryMode = intent.getBooleanExtra("supplementary", false)
        q5Mode = intent.getBooleanExtra("q5_runtime", false)
        transitionMode = intent.getBooleanExtra(TRANSITION, false)
        setContent {
            PrestoTheme(UiPreferences(language = UiLanguage.BRITISH_ENGLISH), controlsLocked = false) { Validation() }
        }
        if (supplementaryMode) lifecycleScope.launch { receiveSupplementary() }
        if (q5Mode) lifecycleScope.launch { receiveQ5() }
        if (transitionMode && savedInstanceState == null) pqJob = lifecycleScope.launch { receiveTransition() }
    }

    override fun onStop() {
        pqJob?.cancel()
        meterAdmission?.cancel()
        running?.native?.attempt?.hostStopped(this, isChangingConfigurations, confirmedDeparture = true)
        super.onStop()
    }

    override fun onDestroy() {
        meterAdmission?.cancel()
        running?.native?.attempt?.stop()
        super.onDestroy()
    }

    private fun start(scenario: CheckpointScenario) {
        if (busy || unresolvedRetirement || running != null) return
        busy = true
        setupFailed = false
        lifecycleScope.launch(Dispatchers.IO) {
            val prepared = runCatching { open(scenario) }
            withContext(NonCancellable + Dispatchers.Main) {
                try {
                    val opened = prepared.getOrNull()
                    if (opened == null) {
                        setupFailed = true
                        Log.i(CHECKPOINT_TAG, "setup=${prepared.exceptionOrNull()?.javaClass?.simpleName}")
                        return@withContext
                    }
                    val (transport, admission) = opened
                    if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                        transport.close()
                        return@withContext
                    }
                    prepare(transport, admission, scenario)
                } finally {
                    busy = false
                }
            }
        }
    }

    private suspend fun prepare(transport: PlaybackSessionTransport, admission: CheckpointAdmission, scenario: CheckpointScenario,
        identity: SupplementaryAttempt? = null, resources: SupplementaryResources? = null,
        q5: Q5RuntimeObservation? = null,
        stillAuthorised: suspend () -> Boolean = { true }) {
        val meter = try {
            receiveCheckpointMeter(
                request = {
                    check(meterAdmission?.retired() != false)
                    playbackMeterAdmission(this, admission.deadline, q5?.let { it::meterConstructed })
                },
                qualified = {
                    stillAuthorised() && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && transport.isCurrent()
                },
                register = { meterAdmission = it },
                settled = {
                    if (it.retired()) meterAdmission = null
                },
                closeTransport = transport::close,
            )
        } catch (failure: PlaybackMeterAdmissionException) {
            Log.i(CHECKPOINT_TAG, "${admission.id} meterAdmissionFailed reason=${failure.reason}")
            null
        }
        if (meter == null) {
            setupFailed = true
            unresolvedRetirement = true
            return
        }
        val manifest = Uri.parse("https://${checkpointHosts.first()}:$CHECKPOINT_PORT/${scenario.path}/entry.m3u8")
        val attempt = runCatching {
            q5?.meterAdmitted(meter)
            NativePlaybackAttempt.create(this, transport, manifest, meter, true, identity != null || q5 != null,
                observation = q5)
        }
        val native = attempt.getOrNull()
        if (native == null) {
            transport.close()
            q5?.releasing()
            setupFailed = true
            unresolvedRetirement = true
            Log.i(CHECKPOINT_TAG, "${admission.id} player=${attempt.exceptionOrNull()?.javaClass?.simpleName}")
            return
        }
        running = Running(native, admission, identity, resources, q5)
        native.attempt.attachHost(this)
        val scope = native.networkEvidence.snapshot().scope
        if (q5 == null) Log.i(CHECKPOINT_TAG, "${admission.id} scenario=${scenario.path} player=${System.identityHashCode(native.presentation.player.value)} " +
            "main=${Looper.myLooper() === Looper.getMainLooper()} prepare=true " +
            "dns=${if (scenario == CheckpointScenario.DNS) "explicit-tcp" else "local-mapping"} " +
            "session=${identity?.session} transport=${scope.session} network=${scope.networkHandle}")
        native.attempt.prepare()
    }

    private fun open(scenario: CheckpointScenario, folder: File = directory(this),
        resources: SupplementaryResources? = null,
        transition: Boolean = false,
        reserve: ((java.net.Inet4Address, File) -> CheckpointAdmission)? = null): Pair<PlaybackSessionTransport, CheckpointAdmission> {
        val peer = File(folder, "peer.txt").readBounded(32).decodeToString().trim()
        val address = parseIpv4(peer)?.takeIf { it.isSiteLocalAddress }
            ?: throw IOException("A private fixture address is required.")
        val trust = fixtureTrust(File(folder, "ca.pem"))
        val networks = AndroidNetworks(requireNotNull(getSystemService(ConnectivityManager::class.java)))
        val wireDns = scenario == CheckpointScenario.DNS
        val answer = if (transition && wireDns) {
            parseAddress(File(folder, "answer.txt").readBounded(64).decodeToString().trim())
                ?.takeIf { it != address && !it.isMulticastAddress && !it.isLoopbackAddress && !it.isAnyLocalAddress }
                ?: throw IOException("A distinct fixture DNS answer is required.")
        } else null
        val admission = if (transition) {
            CheckpointAdmission(scenario, address, 200, 24 * 1024 * 1024L, 65_000,
                transition = true, transitionAnswer = answer) { _, _, _ -> }
        } else reserve?.invoke(address, File(folder, "ca.pem"))
            ?: CheckpointBudget.reserve(File(folder, "budget.json"), scenario, address)
        val profile = if (wireDns) ResolverProfile("checkpoint", "Controlled fixture", address, DnsProtocol.TCP)
            else CurrentNetworkDns
        val route = PlaybackTransportRoute(
            resolve = if (wireDns) null else { host, _ -> admission.resolve(host) }, tls = trust, admission = admission,
            eligible = { link ->
                val onLink = link.addresses.any {
                    it.family == 4 && it.address != address && IpPrefix(it.address, it.prefixLength).contains(address)
                }
                val plainDnsAllowed = link.privateDns.active == false && link.privateDns.serverName == null
                if (wireDns) Log.i(CHECKPOINT_TAG, "${admission.id} privateDns=${link.privateDns.state} " +
                    "onLink=$onLink plainDnsAllowed=$plainDnsAllowed")
                val answerOnLink = answer == null || link.addresses.any {
                    it.address != answer && IpPrefix(it.address, it.prefixLength).contains(answer)
                }
                onLink && answerOnLink && (!wireDns || plainDnsAllowed)
            }, inlineRead = { Log.i(CHECKPOINT_TAG, "${admission.id} inlineSteeringBytes=$it") },
            dnsFixturePeer = address.takeIf { wireDns },
            retirement = resources,
            dnsFixtureAnswer = answer,
            onDnsReceipt = if (transition && wireDns) { host, work, resolution ->
                Log.i(CHECKPOINT_TAG, "${admission.id} dnsCall=${work.identity} host=$host " +
                    "answers=${resolution.addresses.map { it.hostAddress }} elapsed=${SystemClock.elapsedRealtime()}")
            } else null,
        )
        return try {
            PlaybackSessionTransport.open(this, networks, profile, route) to admission
        } catch (failure: Exception) {
            admission.closeAdmission()
            admission.retired()
            throw failure
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun receiveTransition() {
        val folder = File(noBackupFilesDir, TRANSITION)
        val grant = File(folder, "run")
        val scenario = when (runCatching { grant.readBounded(16).decodeToString().trim() }.getOrNull()) {
            "multipath" -> CheckpointScenario.MULTIPATH
            "dns" -> CheckpointScenario.DNS
            else -> return
        }
        if (!grant.delete()) return
        val resources = SupplementaryResources()
        var bound: PlaybackSessionTransport? = null
        var run: Running? = null
        var cleanupMeter: (() -> Unit)? = null
        try {
            val (transport, admission) = withContext(NonCancellable + Dispatchers.IO) {
                open(scenario, folder, resources, transition = true).also { bound = it.first }
            }
            val master = "https://${checkpointHosts.first()}:$CHECKPOINT_PORT/${scenario.path}/entry.m3u8".toHttpUrl()
            val text = withContext(Dispatchers.IO) {
                File(folder, "master.m3u8").readBounded(8192).decodeToString(throwOnInvalidSequence = true)
            }
            val declarations = parseHlsManifest(text, master, debugFixtureResource = { address ->
                address.isHttps && address.port == CHECKPOINT_PORT && address.host in checkpointHosts &&
                    address.encodedPath.startsWith("/${scenario.path}/") && address.encodedQuery == null &&
                    address.username.isEmpty() && address.password.isEmpty() && address.fragment == null
            })
            val material = SetupMaterialEvidence(master, declarations, text)
            val compatibility = withTimeout(5_000) { assessPlaybackCompatibility(text, declarations, NativeAt2Assessment(this@CheckpointActivity)) }
            val initialAudio = compatibility.initialAudio()
            check(initialAudio is At2Initialisation.ExactRequest) { "Fixture audio assessment returned $initialAudio." }
            val selection = checkNotNull(compatibility.exactSelection(material, AutomaticSetupVideo,
                ExactSetupAudio(initialAudio.identity)))
            check(selection.videoIdentities.size == 2)
            val meter = receiveCheckpointMeter(
                request = { playbackMeterAdmission(this, admission.deadline) },
                qualified = { lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && transport.isCurrent() },
                register = { meterAdmission = it }, settled = { }, closeTransport = transport::close,
            ) ?: error("The fixture Meter was not admitted.")
            val meterId = System.identityHashCode(meter)
            val scope = transport.evidence.snapshot().scope
            fun emit(message: String) {
                Log.i(CHECKPOINT_TAG, "${admission.id} transport=${scope.session} network=${scope.networkHandle} " +
                    "meter=$meterId elapsed=${SystemClock.elapsedRealtime()} $message")
            }
            val samples = Q5NativeSamples()
            val listener = BandwidthMeter.EventListener { elapsed, transferred, estimate ->
                val informed = samples.record(SystemClock.elapsedRealtime(), admission.cutOffAt(), elapsed, transferred)
                if (informed != null) emit("sample=${samples.count} durationMs=$elapsed bytes=$transferred " +
                    "estimateBps=$estimate cumulativeBytes=${samples.bytes} percentileUpdated=$informed")
            }
            meter.addEventListener(Handler(Looper.getMainLooper()), listener)
            samples.install { meter.removeEventListener(listener) }
            cleanupMeter = samples::seal
            val native = NativePlaybackAttempt.create(this, transport, Uri.parse(master.toString()), meter,
                initiallyPlaying = true, observeRetirement = true, preparedMaterial = material, selection = selection,
                logEvidence = ::emit)
            run = Running(native, admission, resources = resources).also { running = it }
            emit("scenario=${scenario.path} player=${System.identityHashCode(native.presentation.player.value)} " +
                "meterPriorBps=${meter.bitrateEstimate} dnsRequest=${if (scenario == CheckpointScenario.DNS) "checkpoint" else "current"}")
            native.attempt.attachHost(this)
            native.attempt.prepare()
            native.attempt.state.first { it.terminal != null }
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException && failure !is kotlinx.coroutines.TimeoutCancellationException) throw failure
            Log.i(CHECKPOINT_TAG, "transitionIncomplete=${failure.javaClass.simpleName} " +
                "at=${failure.stackTrace.firstOrNull()} message=${failure.message}")
            unresolvedRetirement = true
        } finally {
            cleanupMeter?.invoke()
            run?.native?.attempt?.stop()
            bound?.close()
            meterAdmission?.cancel()
        }
    }

    private suspend fun receiveSupplementary() {
        val folder = File(noBackupFilesDir, SUPPLEMENTARY_DIRECTORY)
        val window = SupplementaryWindow(folder)
        val seen = mutableSetOf<String>()
        Log.i(CHECKPOINT_TAG, "supplementaryReady pid=${android.os.Process.myPid()}")
        while (!unresolvedRetirement) {
            delay(50)
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || running != null) continue
            val identity = try {
                withContext(Dispatchers.IO) { window.control("request")?.let(SupplementaryAttempt::read) }
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                Log.i(CHECKPOINT_TAG, "supplementarySetupRefused invalidRequest=true")
                unresolvedRetirement = true
                return
            } ?: continue
            if (!seen.add(identity.attempt)) continue
            val emit = { message: String -> Log.i(CHECKPOINT_TAG, "${identity.attempt} $message"); Unit }
            val resources = SupplementaryResources()
            val opened = withContext(Dispatchers.IO) {
                runCatching {
                    open(CheckpointScenario.DNS, folder, resources) { address, ca ->
                        window.reserve(identity, address, File(applicationInfo.sourceDir).sha256(), ca.sha256(), emit)
                    }
                }
            }.getOrElse {
                emit("supplementarySetupRefused error=${it.javaClass.simpleName}")
                unresolvedRetirement = true
                return
            }
            val (transport, admission) = opened
            try {
                while (SystemClock.elapsedRealtime() < admission.deadline &&
                    lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    if (withContext(Dispatchers.IO) { window.control("stop") }?.let(identity::matches) == true) break
                    if (withContext(Dispatchers.IO) { window.control("go") }?.let(identity::matches) == true) {
                        prepare(transport, admission, CheckpointScenario.DNS, identity, resources) {
                            withContext(Dispatchers.IO) { window.control("stop") }?.let(identity::matches) != true
                        }
                        break
                    }
                    delay(50)
                }
            } finally {
                if (running == null) {
                    transport.close()
                    unresolvedRetirement = true
                }
            }
        }
    }

    private suspend fun receiveQ5() {
        val folder = File(noBackupFilesDir, Q5_DIRECTORY)
        val window = Q5CheckpointWindow(folder)
        var seen: Q5Input? = null
        Log.i(CHECKPOINT_TAG, "q5Ready process=$q5Process")
        try {
            while (!unresolvedRetirement) {
                delay(50)
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) continue
                val input = withContext(Dispatchers.IO) { window.control("request")?.let(Q5Input::read) } ?: continue
                if (input == seen) continue
                seen = input
                val emit = { message: String -> Log.i(CHECKPOINT_TAG, "${input.attempt} $message"); Unit }
                val cutOff = runQ5(folder, window, input, emit)
                if (cutOff == null) {
                    unresolvedRetirement = true
                    return
                }
                val retirementDeadline = cutOff + input.limits.retirementMs
                var acknowledged = false
                while (SystemClock.elapsedRealtime() < retirementDeadline) {
                    if (withContext(Dispatchers.IO) { window.acknowledge(input, retirementDeadline) }) {
                        acknowledged = true
                        emit("dualSettlement=true slot=${input.slot}")
                        break
                    }
                    delay(50)
                }
                if (!acknowledged) {
                    unresolvedRetirement = true
                    emit("dualSettlement=unverified slot=${input.slot}")
                    return
                }
                if (input.slot == Q5Slot.C) return
            }
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            unresolvedRetirement = true
            Log.i(CHECKPOINT_TAG, "q5SetupRefused error=${failure.javaClass.simpleName}")
        }
    }

    private suspend fun runQ5(folder: File, window: Q5CheckpointWindow, input: Q5Input,
        emit: (String) -> Unit): Long? {
        val resources = SupplementaryResources()
        val scenario = input.slot.scenario
        val (transport, admission) = withContext(NonCancellable + Dispatchers.IO) {
            open(scenario, folder, resources) { address, ca ->
                window.reserve(input, address, File(applicationInfo.sourceDir).sha256(), ca.sha256(), emit)
            }
        }
        val observation = Q5RuntimeObservation(input, admission, emit)
        suspend fun control(name: String) = withContext(Dispatchers.IO) { window.control(name) }?.let(input::matches) == true
        try {
            while (SystemClock.elapsedRealtime() < admission.deadline &&
                lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !control("stop")) {
                if (control("go")) {
                    prepare(transport, admission, scenario, resources = resources, q5 = observation) {
                        !control("stop") && control("go")
                    }
                    break
                }
                delay(50)
            }
            val run = running
            val attempt = run?.native?.attempt
            var partialTargetObserved = false
            while (attempt != null && attempt.state.value.terminal == null) {
                if (SystemClock.elapsedRealtime() >= admission.deadline || admission.cutOffAt() != null ||
                    !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) || control("stop")) {
                    transport.seal(admission.cutOffAt() ?: minOf(SystemClock.elapsedRealtime(), admission.deadline))
                    attempt.stop()
                    break
                }
                if (!partialTargetObserved) admission.blockedTargetExchange?.let { target ->
                    val body = transport.evidence.snapshot().exchanges.firstOrNull { it.id == target }?.bodyBytes
                    if (body != null && body in 1..4096) {
                        partialTargetObserved = true
                        emit("partialTargetClientBody=$body exchange=$target elapsed=${SystemClock.elapsedRealtime()}")
                    }
                }
                attempt.state.value.failure?.let(attempt::confirmUnrecoverable)
                delay(50)
            }
            transport.close()
            observation.releasing()
            val cutOff = checkNotNull(admission.cutOffAt())
            val retirementDeadline = cutOff + admission.retirementMs
            val seal = transport.evidence.snapshot()
            val terminal = attempt?.state?.value
            var last = "resourceObservation=unavailable"
            while (SystemClock.elapsedRealtime() < retirementDeadline) {
                val meterRetired = meterAdmission?.retired() != false
                val resourcesRetired = resources.retired()
                val socketsClosed = admission.ownedSocketsRetired()
                val callsSettled = admission.retirement.value == "HTTP Calls retired; client balance settled."
                val workerAlive = run?.native?.playbackWorker?.isAlive
                last = "${resources.status()} meterAdmissionRetired=$meterRetired socketsClosed=$socketsClosed " +
                    "callsSettled=$callsSettled playbackWorkerAlive=$workerAlive"
                if (meterRetired && resourcesRetired && socketsClosed && callsSettled && (run == null || workerAlive == false)) {
                    meterAdmission = null
                    val stable = observation.reportSeal(seal, transport.evidence.snapshot())
                    val physical = run != null && terminal?.release == PlayerRelease.RETURNED &&
                        observation.playerReleased && run.native.presentation.player.value == null && stable &&
                        SystemClock.elapsedRealtime() < retirementDeadline
                    if (run != null) logTransport(run)
                    emit("physicalRetirement=$physical $last " +
                        "outcome=${terminal?.terminal?.outcome} elapsed=${SystemClock.elapsedRealtime()}")
                    return cutOff.takeIf { physical }
                }
                delay((retirementDeadline - SystemClock.elapsedRealtime()).coerceIn(0, 50))
            }
            if (run != null) logTransport(run)
            emit("physicalRetirement=unverified $last release=${terminal?.release} ${admission.status()}")
            return null
        } finally {
            try {
                running?.native?.attempt?.stop()
                transport.close()
            } finally {
                observation.releasing()
                admission.finishSocketObservation()
                running = null
            }
        }
    }

    @Composable
    private fun Validation() {
        val colours = LocalPrestoColours.current
        val current = running
        var scenario by remember { mutableStateOf(CheckpointScenario.BASIC) }
        BackHandler(current != null && (!supplementaryMode || current.native.attempt.state.collectAsState().value.terminal == null)) {
            current?.native?.attempt?.stop()
        }
        Box(Modifier.fillMaxSize().background(colours.background)) {
            if (current != null) PlaybackPicture(current.native.presentation)
            Column(Modifier.align(Alignment.BottomStart).windowInsetsPadding(WindowInsets.safeDrawing)
                .background(colours.surface).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (current == null && (supplementaryMode || q5Mode || transitionMode)) {
                    Text(stringResource(if (unresolvedRetirement) R.string.checkpoint_setup_failed else R.string.checkpoint_waiting))
                    PrestoButton(onClick = ::finish) { Text(stringResource(R.string.checkpoint_exit)) }
                } else if (current == null) {
                    val label = when (scenario) {
                        CheckpointScenario.BASIC -> R.string.checkpoint_basic
                        CheckpointScenario.MULTIPATH -> R.string.checkpoint_multipath
                        CheckpointScenario.BLOCKED -> R.string.checkpoint_blocked
                        CheckpointScenario.DNS -> R.string.checkpoint_dns
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        PrestoButton(enabled = !busy, onClick = {
                            scenario = CheckpointScenario.entries[(scenario.ordinal + 1) % CheckpointScenario.entries.size]
                        }) { Text(stringResource(label)) }
                        PrestoButton(enabled = !busy && !unresolvedRetirement, onClick = { start(scenario) }) {
                            Text(stringResource(R.string.checkpoint_start))
                        }
                        PrestoButton(onClick = ::finish) { Text(stringResource(R.string.checkpoint_exit)) }
                    }
                    if (setupFailed) Text(stringResource(R.string.checkpoint_setup_failed))
                } else Active(current)
            }
        }
    }

    @Composable
    private fun Active(run: Running) {
        val attempt = run.native.attempt
        val state by attempt.state.collectAsState()
        val retired by run.admission.retirement.collectAsState()
        if (run.supplementary != null) {
            LaunchedEffect(run) { observeSupplementary(run) }
            Text(stringResource(if (state.firstFrame == null) R.string.checkpoint_waiting else R.string.checkpoint_frame))
            if (state.terminal == null) PrestoButton(onClick = attempt::stop) { Text(stringResource(R.string.checkpoint_stop)) }
        }
        LaunchedEffect(run) {
            if (run.supplementary != null || run.q5 != null) return@LaunchedEffect
            delay((run.admission.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            if (attempt.state.value.terminal == null) {
                Log.i(CHECKPOINT_TAG, "${run.admission.id} reason=scenario-deadline")
                attempt.stop()
            }
        }
        LaunchedEffect(run) {
            if (run.supplementary != null) return@LaunchedEffect
            while (attempt.state.value.terminal == null) {
                delay(1_000)
                run.native.presentation.player.value?.let { player ->
                    Log.i(CHECKPOINT_TAG, "${run.admission.id} samplePosition=${player.currentPosition} " +
                        "geometry=${player.videoSize.width}x${player.videoSize.height}")
                }
                if (transitionMode) {
                    val selection = run.native.runtimeSelection?.value
                    val evidence = run.native.exactSelection?.value
                    Log.i(CHECKPOINT_TAG, "${run.admission.id} selectionElapsed=${SystemClock.elapsedRealtime()} " +
                        "revision=${selection?.revision} currentRequestApplied=${selection?.requested == selection?.applied} " +
                        "waiting=${selection?.recovery} revalidating=${selection?.revalidating} " +
                        "video=${evidence?.effectiveVideoSample} audio=${evidence?.effectiveAudioSample}")
                }
            }
        }
        LaunchedEffect(run, state) {
            val engine = state.engine
            Log.i(CHECKPOINT_TAG, "${run.admission.id} phase=${engine.phase} intent=${state.intentPlaying} " +
                "playing=${engine.playing} position=${engine.positionMs} duration=${engine.durationMs} " +
                "firstFrame=${state.firstFrame?.renderedAtMs} qualifiedFrame=${state.firstFrame != null} " +
                "seek=${state.committedSeekMs} seekPosition=${state.discontinuity?.positionMs} " +
                "seekReason=${state.discontinuity?.reason} video=${state.videoInput} audio=${state.audioInput} " +
                "error=${state.failure?.code} terminal=${state.terminal} release=${state.release}")
            state.failure?.let(attempt::confirmUnrecoverable)
            if (state.terminal != null && run.q5 == null) logTransport(run)
        }
        LaunchedEffect(run, retired) {
            retired?.let { Log.i(CHECKPOINT_TAG, "${run.admission.id} $it ${run.admission.status()}") }
        }
        if (run.supplementary != null) return
        Text(stringResource(if (state.firstFrame == null) R.string.checkpoint_waiting else R.string.checkpoint_frame))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (state.terminal == null) {
                PrestoButton(enabled = state.engine.canPlayPause, onClick = {
                    if (run.q5 == null) attempt.setPlaying(!state.intentPlaying)
                    else run.q5.command(if (state.intentPlaying) "pause" else "resume") {
                        attempt.setPlaying(!state.intentPlaying)
                    }
                }) {
                    Text(stringResource(if (state.intentPlaying) R.string.checkpoint_pause else R.string.checkpoint_resume))
                }
                PrestoButton(enabled = state.engine.canSeek, onClick = {
                    state.engine.durationMs?.let {
                        Log.i(CHECKPOINT_TAG, "${run.admission.id} command=seek requested=$it")
                        if (run.q5 == null) attempt.commitSeek(it)
                        else run.q5.command("seek-end") { attempt.commitSeek(it) }
                    }
                }) { Text(stringResource(R.string.checkpoint_seek_end)) }
                PrestoButton(enabled = state.engine.canSeek, onClick = {
                    Log.i(CHECKPOINT_TAG, "${run.admission.id} command=seek requested=0")
                    if (run.q5 == null) attempt.commitSeek(0)
                    else run.q5.command("seek-start") { attempt.commitSeek(0) }
                }) { Text(stringResource(R.string.checkpoint_seek_start)) }
                PrestoButton(onClick = attempt::stop) { Text(stringResource(R.string.checkpoint_stop)) }
            } else {
                val returned = state.release == PlayerRelease.RETURNED && meterAdmission?.retired() != false &&
                    retired == "HTTP Calls retired; client balance settled."
                Text(stringResource(if (returned) R.string.checkpoint_stopped else R.string.checkpoint_retiring))
                if (run.q5 == null) PrestoButton(onClick = {
                    unresolvedRetirement = !returned
                    running = null
                    finish()
                }) { Text(stringResource(R.string.checkpoint_exit)) }
            }
        }
    }

    private suspend fun observeSupplementary(run: Running) {
        val identity = checkNotNull(run.supplementary)
        val window = SupplementaryWindow(File(noBackupFilesDir, SUPPLEMENTARY_DIRECTORY))
        val attempt = run.native.attempt
        var firstPosition: Long? = null
        suspend fun control(name: String) = withContext(Dispatchers.IO) { window.control(name) }?.let(identity::matches) == true
        while (attempt.state.value.terminal == null) {
            delay(50)
            if (SystemClock.elapsedRealtime() >= run.admission.deadline || run.admission.cutOffAt() != null || control("stop")) {
                attempt.stop()
                break
            }
            val position = run.native.presentation.player.value?.currentPosition
            if (attempt.state.value.firstFrame == null || position == null || identity.scene == SupplementaryScene.S2) continue
            val first = firstPosition
            if (first == null) {
                firstPosition = position
                continue
            }
            if (position <= first || run.native.networkEvidence.snapshot().qualified.isEmpty()) continue
            Log.i(CHECKPOINT_TAG, "${identity.attempt} sufficientMedia firstFrame=true positionFrom=$first positionTo=$position")
            attempt.stop()
        }
        val stopped = run.admission.cutOffAt() ?: return
        while (SystemClock.elapsedRealtime() - stopped < 15_000) {
            val terminal = attempt.state.value
            if (terminal.release == PlayerRelease.RETURNED && run.native.presentation.player.value == null &&
                run.native.playbackWorker?.isAlive == false && meterAdmission?.retired() != false && checkNotNull(run.resources).retired() &&
                run.admission.ownedSocketsRetired() && run.admission.retirement.value == "HTTP Calls retired; client balance settled.") {
                Log.i(CHECKPOINT_TAG, "${identity.attempt} physicalRetirement=true worker=false sources=0 sockets=0 " +
                    "observerClosed=true elapsed=${SystemClock.elapsedRealtime()}")
                while (!control("ack")) delay(50)
                running = null
                return
            }
            delay(50)
        }
        unresolvedRetirement = true
        Log.i(CHECKPOINT_TAG, "${identity.attempt} physicalRetirement=unverified resources=${run.resources?.status()}")
    }

    private fun logTransport(run: Running) {
        val snapshot = run.native.networkEvidence.snapshot()
        for (exchange in snapshot.exchanges) Log.i(CHECKPOINT_TAG,
            "${run.admission.id} exchange=${exchange.id} call=${exchange.callId} connection=${exchange.connectionId} " +
                "host=${exchange.hostname} status=${exchange.status} body=${exchange.bodyBytes}")
        for (transfer in snapshot.transfers) Log.i(CHECKPOINT_TAG,
            "${run.admission.id} load=${transfer.loadId} exchange=${transfer.exchangeId} role=${transfer.role} " +
                "effective=${transfer.effectiveBytes} outcome=${transfer.outcome}")
        for (delivery in snapshot.qualified) {
            Log.i(CHECKPOINT_TAG, "${run.admission.id} videoLoad=${delivery.loadId} exchange=${delivery.exchangeId} " +
                "complete=${delivery.completeObjectBytes} dnsAssociated=${delivery.dns != null}")
            val dns = delivery.dns ?: continue
            val protocol = dns.protocol ?: continue
            if (run.admission.scenario == CheckpointScenario.DNS) Log.i(CHECKPOINT_TAG,
                "${run.admission.id} dnsProfile=${dns.profile} type=${dns.recordType} protocol=$protocol " +
                    "status=${dns.status} dnsBound=${dns.verifiedBinding} answerMatchesPeer=true " +
                    "host=${delivery.hostname} load=${delivery.loadId} call=${delivery.callId} " +
                    "exchange=${delivery.exchangeId} connection=${delivery.connectionId}")
        }
    }
}

internal fun fixtureTrust(file: File): Pair<javax.net.ssl.SSLSocketFactory, X509TrustManager> {
    val body = file.readBounded(8192)
    val certificate = CertificateFactory.getInstance("X.509").generateCertificate(body.inputStream()) as X509Certificate
    certificate.checkValidity()
    require(certificate.basicConstraints >= 0 && certificate.subjectX500Principal == certificate.issuerX500Principal)
    certificate.verify(certificate.publicKey)
    val keys = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null)
        setCertificateEntry("fixture", certificate)
    }
    val manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
        .trustManagers.filterIsInstance<X509TrustManager>().single()
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
    return tls.socketFactory to manager
}

internal fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(32_768)
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal class SupplementaryResources : PlaybackResourceObservation {
    private val sources = mutableSetOf<Any>()
    private val workers = mutableSetOf<Thread>()
    private var observer = false

    @Synchronized
    override fun sourceOpened(source: Any, worker: Thread) {
        sources += source
        workers += worker
    }

    @Synchronized
    override fun sourceClosed(source: Any) {
        sources -= source
    }

    @Synchronized
    override fun observerClosed() { observer = true }

    @Synchronized
    fun retired() = observer && sources.isEmpty() && workers.none { it.isAlive }

    @Synchronized
    fun status() = "observerClosed=$observer activeSources=${sources.size} aliveWorkers=${workers.count { it.isAlive }}"
}
