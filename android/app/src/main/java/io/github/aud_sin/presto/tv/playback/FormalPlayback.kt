package io.github.aud_sin.presto.tv.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import io.github.aud_sin.presto.tv.AndroidGeoIp
import io.github.aud_sin.presto.tv.BuildConfig
import io.github.aud_sin.presto.tv.playback.history.PlaybackReport
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportSave
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportStore
import io.github.aud_sin.presto.tv.ui.UiPreferencesStore
import kotlinx.coroutines.delay
import io.github.aud_sin.presto.tv.playback.history.ReportContent
import io.github.aud_sin.presto.tv.playback.history.ReportField
import io.github.aud_sin.presto.tv.network.AndroidNetworks
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence
import io.github.aud_sin.presto.tv.playback.setup.AutomaticSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.ExactSetupAudio
import io.github.aud_sin.presto.tv.playback.setup.PlaybackMediaPolicy
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialIdentity
import io.github.aud_sin.presto.tv.playback.setup.SetupNetworkRequest
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRequest
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class InitialPlaybackRequest(
    val material: SetupMaterialIdentity,
    val content: ReportContent,
    val video: SetupVideoRequest,
    val audio: ExactSetupAudio?,
    val network: SetupNetworkRequest,
)

internal sealed interface FormalPlaybackQualification {
    class Isolated(val store: PlaybackReportStore) : FormalPlaybackQualification
    class Production(val beforeCommit: (() -> Unit)? = null) : FormalPlaybackQualification
}

internal sealed interface FormalPlaybackPage {
    data object Setup : FormalPlaybackPage
    data class Opening(val request: InitialPlaybackRequest) : FormalPlaybackPage
    data class Player(val native: NativePlaybackAttempt, val interaction: PlaybackInteraction,
        val request: InitialPlaybackRequest) : FormalPlaybackPage
    data object Finalising : FormalPlaybackPage
    data class Failed(val current: CurrentPlaybackReport) : FormalPlaybackPage
    data class Report(val current: CurrentPlaybackReport) : FormalPlaybackPage
}

internal class CurrentPlaybackReport(
    val report: PlaybackReport,
    val initialRequest: InitialPlaybackRequest,
    val lastConfirmedRequest: PlaybackMediaPolicy,
    val canStartAgain: Boolean,
    private val submission: PlaybackReportStore.Submission,
    private val scope: CoroutineScope,
    val cdnEvidence: PlaybackCdnEvidence?,
) {
    private val saving = MutableStateFlow<PlaybackReportSave?>(null)
    val saveResult = saving.asStateFlow()
    private var saveJob: Job? = null

    fun start() {
        if (saveJob != null) return
        submit()
    }

    fun retry() {
        if (saving.value == PlaybackReportSave.FAILED && saveJob?.isCompleted == true) submit()
    }

    private fun submit() {
        saving.value = null
        saveJob = scope.launch {
            val result = withContext(Dispatchers.IO) { submission.save() }
            if (BuildConfig.DEBUG) Log.i("PrestoFormal", "report=${report.id} save=$result")
            saving.value = result
        }
    }
}

/** Process-local owner of the single Formal Session that Setup may establish. */
@OptIn(UnstableApi::class)
internal class FormalPlayback(private val app: Context, private val reports: () -> PlaybackReportStore,
    private val preferences: UiPreferencesStore) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val destination = MutableStateFlow<FormalPlaybackPage>(FormalPlaybackPage.Setup)
    val page = destination.asStateFlow()
    private var session: Session? = null
    private var retiring: Session? = null
    private var host: Any? = null
    private var hostResumed = false

    fun resumeHost(owner: Any) {
        host = owner
        hostResumed = true
        val active = session?.takeIf { it.useGeoIp } ?: return
        val transport = active.transport ?: return
        active.geoIpResume?.cancel()
        active.geoIpResume = scope.launch {
            val current = withContext(Dispatchers.IO) { transport.isCurrent() }
            if (current && host === owner && hostResumed && session === active &&
                active.attempt.state.value.terminal == null) transport.geoIpForeground(true)
        }
    }

    fun pauseHost(owner: Any): Boolean {
        if (host !== owner) return false
        hostResumed = false
        session?.takeIf { it.useGeoIp }?.let {
            it.geoIpResume?.cancel()
            it.transport?.geoIpForeground(false)
        }
        return true
    }

    fun hostStopped(owner: Any, recreating: Boolean, confirmedDeparture: Boolean) {
        if (host === owner && !recreating && confirmedDeparture) {
            host = null
            session?.attempt?.invalidateContext()
        }
    }

    fun canEstablish(from: CurrentPlaybackReport? = null): Boolean = host != null && hostResumed && session == null &&
        (if (from == null) destination.value == FormalPlaybackPage.Setup else visibleReport() === from) &&
        retiring?.retired() != false

    fun establish(request: InitialPlaybackRequest, material: SetupMaterialEvidence,
        binding: PlaybackNetworkBinding<Network>, qualification: FormalPlaybackQualification?, from: CurrentPlaybackReport?,
        releasePreparation: () -> Unit, restoreInterruptedSetup: () -> Unit) {
        check(canEstablish(from))
        retiring = null
        val accepted = Session(UUID.randomUUID(), SystemClock.elapsedRealtime(), qualification == null)
        session = accepted
        destination.value = FormalPlaybackPage.Opening(request)
        if (BuildConfig.DEBUG) Log.i("PrestoFormal",
            "session=${accepted.id} originMs=${accepted.confirmedAtMs} programme=${request.material.programmeId} " +
                "preview=${request.material.previewId} fixed=${request.video != AutomaticSetupVideo} audioPolicy=native " +
                "ordinaryStore=${qualification !is FormalPlaybackQualification.Isolated}")
        accepted.initialising = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (accepted.attempt.state.value.terminal != null) return@launch
                // Receive ownership even if a Stop arrives while the local observer is opening.
                withContext(NonCancellable) {
                    accepted.transport = withContext(Dispatchers.IO) {
                        val networks = AndroidNetworks(requireNotNull(app.getSystemService(ConnectivityManager::class.java)))
                        PlaybackSessionTransport.open(app, networks, request.network.dns,
                            PlaybackTransportRoute(null, null, null, eligible = { it.addresses.isNotEmpty() },
                                retirement = accepted.resources, onContextInvalidated = {
                                    scope.launch { if (session === accepted) accepted.attempt.invalidateContext() }
                                }, singleExchangeMediaCalls = true, publicPreview = true,
                                onDnsReceipt = if (BuildConfig.DEBUG) { host, work, receipt ->
                                    Log.i("PrestoFormal", "session=${accepted.id} dnsCall=${work.identity} host=$host " +
                                        "profile=${request.network.dns.id} networkHandle=${binding.network.networkHandle} " +
                                        "answer=${receipt.addresses.map { it.hostAddress }} " +
                                        "records=${receipt.evidence.map { it.recordType to it.status }}")
                                } else null),
                            expected = binding, resolvedAtConfirmation = true)
                    }
                }
                val bound = checkNotNull(accepted.transport)
                if (accepted.attempt.state.value.terminal != null) return@launch
                if (BuildConfig.DEBUG) Log.i("PrestoFormal", "session=${accepted.id} " +
                    "networkHandle=${binding.network.networkHandle} explicitlySelected=${binding.explicitlySelected} " +
                    "dns=${request.network.dns.id}")
                val admission = playbackMeterAdmission(app, onConstructed = if (BuildConfig.DEBUG) { time ->
                    Log.i("PrestoFormal", "session=${accepted.id} meterConstructedAtMs=$time")
                } else null).also { accepted.meter = it }
                val meter = admission.receive {
                    session === accepted && accepted.attempt.state.value.terminal == null &&
                        bound.matches(binding)
                } ?: throw IOException("Playback Meter admission was rejected.")
                if (!bound.matches(binding)) throw IOException("Playback context changed.")
                if (accepted.useGeoIp) {
                    bound.geoIpForeground(hostResumed)
                    accepted.geoIpOpening = scope.launch(Dispatchers.IO) openGeoIp@{
                        val authority = runCatching { AndroidGeoIp.open(app) }.getOrNull() ?: return@openGeoIp
                        ensureActive()
                        bound.receiveGeoIpContext(authority)
                    }
                }
                val meterIdentity = System.identityHashCode(meter)
                val nativeLog: ((String) -> Unit)? = if (BuildConfig.DEBUG) { message ->
                    Log.i("PrestoFormal", "session=${accepted.id} meterIdentity=$meterIdentity $message")
                } else null
                nativeLog?.invoke("meterPriorBps=${meter.bitrateEstimate}")
                val native = NativePlaybackAttempt.create(app, bound,
                    Uri.parse(material.declarations.effectiveUri.toString()), meter, initiallyPlaying = true,
                    preparedMaterial = material, playConfirmedAtMs = accepted.confirmedAtMs,
                    observeRetirement = true, formalAttempt = accepted.attempt, logEvidence = nativeLog,
                    nativePolicy = PlaybackMediaPolicy(request.video, request.audio),
                    subtitlePreference = preferences.loadSubtitles(), saveSubtitles = preferences::saveSubtitles)
                accepted.playbackWorker = native.playbackWorker
                accepted.runtimeSelection = native.runtimeSelection
                val controls = PlaybackInteraction(accepted.attempt, SystemClock::elapsedRealtime,
                    currentOwner = { session === accepted }, stop = accepted.attempt::stop,
                    selection = { native.runtimeSelection?.value }, confirmSelection = native::confirmSelection,
                    subtitles = { checkNotNull(native.subtitles).state.value },
                    confirmSubtitle = checkNotNull(native.subtitles)::confirm,
                    videoOption = native::selectionVideoOption)
                destination.value = FormalPlaybackPage.Player(native, controls, request)
                accepted.attempt.prepare()
                if (BuildConfig.DEBUG) accepted.nativeEvidence = scope.launch {
                    native.exactSelection?.collect { selection ->
                        Log.i("PrestoFormal", "session=${accepted.id} exact=$selection")
                    }
                }
                scope.launch {
                    // Recoverable selection evidence stays in the selector. Only an actual
                    // Player error followed by its terminal native state can end this path.
                    val terminal = accepted.attempt.state.first {
                        it.terminal != null || (it.failure != null && it.engine.phase == EnginePhase.IDLE)
                    }
                    if (terminal.terminal == null) terminal.failure?.let(accepted.attempt::confirmUnrecoverable)
                }
            } catch (cancelled: CancellationException) {
                accepted.attempt.invalidateContext()
                throw cancelled
            } catch (failure: Exception) {
                if (BuildConfig.DEBUG) Log.w("PrestoFormal", "session=${accepted.id} openingFailure=${failure.javaClass.simpleName} " +
                    failure.stackTrace.take(4).joinToString(" ") { "${it.className}.${it.methodName}:${it.lineNumber}" })
                if (failure is UnconfirmedPlayerRetirement) accepted.playerRetirementUnconfirmed = true
                accepted.attempt.terminate(PlaybackOutcome.FAILED)
            } finally {
                // The opening owner can only close a late result. The existing terminal supplies its cut-off.
                accepted.attempt.state.value.terminal?.let { accepted.transport?.seal(it.cutOffMs) }
            }
        }
        scope.launch {
            val final = accepted.attempt.state.first { it.terminal != null }
            destination.value = FormalPlaybackPage.Finalising
            accepted.nativeEvidence?.cancel()
            accepted.geoIpResume?.cancel()
            accepted.geoIpOpening?.cancel()
            accepted.meter?.cancel()
            accepted.initialising?.cancel()
            val sealed = accepted.transport?.evidence?.takeIf { it.sealedCutOffMs == final.terminal?.cutOffMs }
            val report = sealFormalReport(accepted.id, accepted.confirmedAtMs, request.content, final, sealed, binding)
            if (BuildConfig.DEBUG) {
                val transport = accepted.transport
                val receipt = transport?.evidence?.snapshot()
                receipt?.exchanges?.distinctBy { it.connectionId to it.hostname }?.forEach { exchange ->
                    Log.i("PrestoFormal", "session=${accepted.id} mediaCall=${exchange.callId} " +
                        "connection=${exchange.connectionId} host=${exchange.hostname} peer=${exchange.peer.hostAddress}")
                }
                Log.i("PrestoFormal", "session=${accepted.id} terminal=${final.terminal} release=${final.release} " +
                    "startup=${report.facts[ReportField.START_UP]?.state} " +
                    "retainedApplicationBodyBytes=${receipt?.exchanges?.sumOf { it.bodyBytes }} " +
                    "retainedCallsWithExchanges=${receipt?.exchanges?.distinctBy { it.callId }?.size} " +
                    "retainedDataSourceBytes=${receipt?.transfers?.sumOf { it.effectiveBytes }} " +
                    "retainedDataSourceOutcomes=${receipt?.transfers?.groupingBy { it.outcome }?.eachCount()} " +
                    "nativeMediaOpens=${transport?.mediaOpenCount()} retirementConfirmed=${accepted.retired()}")
                scope.launch {
                    val release = accepted.attempt.state.first { it.release != null }.release
                    Log.i("PrestoFormal", "session=${accepted.id} playerRelease=$release " +
                        "playbackWorkerAlive=${accepted.playbackWorker?.isAlive} " +
                        "sourcesAndObserverRetired=${accepted.resources.retired()} " +
                        "httpCallUsage=${transport?.callUsage()} " +
                        "connectionsRetired=${transport?.connectionsRetired()} retirementConfirmed=${accepted.retired()}")
                }
            }
            val lastRequest = accepted.runtimeSelection?.value?.applied ?: PlaybackMediaPolicy.NativeDefault
            val submission = when (qualification) {
                null -> reports().prepare(report)
                is FormalPlaybackQualification.Isolated -> qualification.store.prepare(report)
                is FormalPlaybackQualification.Production -> reports().prepare(report, qualification.beforeCommit)
            }
            val current = CurrentPlaybackReport(report, request, lastRequest, qualification == null, submission, scope,
                sealed?.cdnEvidence()?.takeIf { accepted.useGeoIp })
            current.start()
            retiring = accepted
            session = null
            scope.launch {
                // No ordinary preload may run while this Session still owns network work.
                accepted.initialising?.join()
                val release = accepted.attempt.state.first { it.release != null }.release
                if (release != PlayerRelease.RETURNED || accepted.playerRetirementUnconfirmed) return@launch
                var waitMs = 25L
                while (!accepted.retired()) {
                    delay(waitMs)
                    waitMs = (waitMs * 2).coerceAtMost(1_000)
                }
                releasePreparation()
            }
            destination.value = when (final.terminal?.outcome) {
                PlaybackOutcome.FAILED -> FormalPlaybackPage.Failed(current)
                PlaybackOutcome.INTERRUPTED -> {
                    restoreInterruptedSetup()
                    FormalPlaybackPage.Setup
                }
                else -> FormalPlaybackPage.Report(current)
            }
        }
        accepted.initialising?.start()
    }

    fun stopOpening() {
        session?.takeIf { destination.value is FormalPlaybackPage.Opening }?.attempt?.stop()
    }

    fun viewFailureReport(current: CurrentPlaybackReport) {
        if ((destination.value as? FormalPlaybackPage.Failed)?.current === current) {
            destination.value = FormalPlaybackPage.Report(current)
        }
    }

    fun returnToSetup(current: CurrentPlaybackReport): Boolean {
        if (visibleReport() !== current) return false
        destination.value = FormalPlaybackPage.Setup
        return true
    }

    private fun visibleReport() = when (val showing = destination.value) {
        is FormalPlaybackPage.Failed -> showing.current
        is FormalPlaybackPage.Report -> showing.current
        else -> null
    }

    private class Session(val id: UUID, val confirmedAtMs: Long, val useGeoIp: Boolean) {
        var initialising: Job? = null
        var nativeEvidence: Job? = null
        var geoIpOpening: Job? = null
        var geoIpResume: Job? = null
        var runtimeSelection: StateFlow<RuntimeSelection>? = null
        var transport: PlaybackSessionTransport? = null
        var meter: PlaybackMeterAdmission<*>? = null
        var playbackWorker: Thread? = null
        var playerRetirementUnconfirmed = false
        val resources = TransportRetirement()
        val attempt = PlaybackAttempt(null, ::checkMainLooper, SystemClock::elapsedRealtime, initiallyPlaying = true,
            playConfirmedAtMs = confirmedAtMs, terminalUtcMs = System::currentTimeMillis, typedMedia = true,
            closeOpeningAdmission = { cutOff -> transport?.let { it.seal(cutOff) ?: it.evidence.sealedCutOffMs } })

        fun retired() = !playerRetirementUnconfirmed && attempt.state.value.release == PlayerRelease.RETURNED &&
            initialising?.isCompleted != false && meter?.retired() != false && playbackWorker?.isAlive != true &&
            resources.retired()
    }

    private class TransportRetirement : PlaybackResourceObservation {
        private val active = mutableSetOf<Any>()
        private var observerClosed = false
        private var observerOpening = false
        private var transport: PlaybackSessionTransport? = null

        @Synchronized
        override fun transportOpened(transport: PlaybackSessionTransport) {
            this.transport = transport
        }

        @Synchronized
        override fun sourceOpened(source: Any, worker: Thread) {
            active.add(source)
        }

        @Synchronized
        override fun sourceClosed(source: Any) {
            active.remove(source)
        }

        @Synchronized
        override fun observerClosed() {
            observerClosed = true
        }

        @Synchronized
        override fun observerOpening() {
            observerOpening = true
        }

        @Synchronized
        fun retired() = active.isEmpty() && (!observerOpening || observerClosed) &&
            transport?.connectionsRetired() != false
    }
}
