package io.github.aud_sin.presto.tv.playback

import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Format
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.AndroidPreviewCatalogue
import io.github.aud_sin.presto.tv.PrestoApplication
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.measurement.DnsCatalogue
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueRepository
import io.github.aud_sin.presto.tv.measurement.ProgrammeCatalogue
import io.github.aud_sin.presto.tv.measurement.publicCatalogueUrl
import io.github.aud_sin.presto.tv.network.AndroidNetworks
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.playback.setup.PlaybackSetup
import io.github.aud_sin.presto.tv.playback.setup.At2Compatibility
import io.github.aud_sin.presto.tv.playback.setup.At2Initialisation
import io.github.aud_sin.presto.tv.playback.setup.AutomaticSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.ExactMediaSelection
import io.github.aud_sin.presto.tv.playback.setup.ExactSetupAudio
import io.github.aud_sin.presto.tv.playback.setup.FixedSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.NativeAt2Assessment
import io.github.aud_sin.presto.tv.playback.setup.SetupConfiguration
import io.github.aud_sin.presto.tv.playback.setup.SetupAudioAcquisition
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialOutcome
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialPreparation
import io.github.aud_sin.presto.tv.playback.setup.assessPlaybackCompatibility
import io.github.aud_sin.presto.tv.ui.LocalPrestoColours
import io.github.aud_sin.presto.tv.ui.PlaybackSetupHost
import io.github.aud_sin.presto.tv.ui.PrestoButton
import io.github.aud_sin.presto.tv.ui.PrestoTheme
import io.github.aud_sin.presto.tv.ui.UiLanguage
import io.github.aud_sin.presto.tv.ui.UiPreferences
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

class ControlledPlaybackActivity : ComponentActivity() {
    private data class HostedPlayer(val native: NativePlaybackAttempt, val interaction: PlaybackInteraction,
        val programme: String, val preview: String, val dns: DnsSelection)

    private val catalogueScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resources = SupplementaryResources()
    private val handoff = ControlledPlaybackHandoff()
    private val remote = PlaybackRemote()
    private var authority: ControlledPlaybackAuthority? = null
    private var admission: ControlledPlaybackAdmission? = null
    private var setup: PlaybackSetup? = null
    private var setupOwner: PlaybackFeature.SetupContext? = null
    private var catalogue: PreviewCatalogueRepository? = null
    private var initialNetworkRevision: Any? = null
    private var transport: PlaybackSessionTransport? = null
    private var transportOpening = false
    private var playerCreating = false
    private var setupClosureFailed = false
    private var host by mutableStateOf<PlaybackSetupHost?>(null)
    private var playback by mutableStateOf<HostedPlayer?>(null)
    private var native: NativePlaybackAttempt? = null
    private var programmeTitle = ""
    private var previewTitle = ""
    private var handoffJob: Job? = null
    private var meterAdmission: PlaybackMeterAdmission<DefaultBandwidthMeter>? = null
    private var busy by mutableStateOf(false)
    private var stopped by mutableStateOf<DevelopmentStop?>(null)
    private var retirement by mutableStateOf<Boolean?>(null)
    private var enterOnResume = false
    private val inlineSteeringBytes = AtomicLong()
    private var provenanceRemovingMedia = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enterOnResume = savedInstanceState == null
        setContent {
            PrestoTheme(UiPreferences(language = UiLanguage.BRITISH_ENGLISH), controlsLocked = false) { Screen() }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!enterOnResume) return
        enterOnResume = false
        if (Build.VERSION.SDK_INT < 29) return
        val file = File(noBackupFilesDir, CONTROLLED_PLAYBACK_AUTHORITY)
        val grant = authorityReceiver.consume(file, Instant.now().epochSecond) ?: return
        authority = grant
        grant.provenanceAttempt?.let { Log.i(TAG, "livePq=$it authorityConsumed programme=${grant.identity.programmeId} " +
            "preview=${grant.identity.previewId} dns=${grant.dns.id}") }
        val limit = ControlledPlaybackAdmission(grant, SystemClock::elapsedRealtime).also { admission = it }
        lifecycleScope.launch {
            limit.stopReason.collect { reason -> reason?.let { stop(it) } }
        }
        try {
            enterSetup(grant, limit)
        } catch (failure: Exception) {
            Log.i(TAG, "setupOpeningFailed type=${failure.javaClass.simpleName}")
            stop(DevelopmentStop.SETUP_FAILED)
        }
    }

    private fun enterSetup(grant: ControlledPlaybackAuthority, limit: ControlledPlaybackAdmission) {
        if (stopped != null) return
        val feature = (application as PrestoApplication).playback
        val networks = AndroidNetworks(requireNotNull(getSystemService(ConnectivityManager::class.java)))
        fun readAsset(path: String) = assets.open(path).bufferedReader().use { it.readText() }
        val context = feature.enterSetup(
            openSetup = { PlaybackSetup.open(DnsCatalogue.load(::readAsset), networks).also { setup = it } },
            openPreparation = { owner ->
                if (!grant.dns.confirm(owner)) throw IOException("The authorised DNS request could not be confirmed.")
                val selected = owner.state.value
                val target = owner.receiveAutomaticNetwork(selected) ?: throw IOException("Setup Network or DNS is unqualified.")
                initialNetworkRevision = selected.networkDnsEvidenceVersion
                val route = PlaybackTransportRoute(resolve = null, tls = null, admission = limit,
                    eligible = grant.dns::eligibleLink,
                    inlineRead = grant.provenanceAttempt?.let { { bytes: Int -> inlineSteeringBytes.addAndGet(bytes.toLong()); Unit } },
                    retirement = resources,
                    onContextInvalidated = { limit.stop(DevelopmentStop.CONTEXT_CHANGED) },
                    loadErrorHandlingPolicy = ControlledPlaybackLoadErrors)
                transportOpening = true
                val bound = try {
                    PlaybackSessionTransport.open(this, networks, target.dns, route, expected = target)
                } catch (_: RuntimeException) {
                    throw IOException("Android refused to open the controlled Playback transport.")
                }.also { transport = it }
                Log.i(TAG, "networkHandle=${target.network.networkHandle} dns=${target.dns.id} " +
                    "privateDns=${target.link.privateDns.state} programme=${grant.identity.programmeId} " +
                    "preview=${grant.identity.previewId}")
                val (prepared, titles) = withContext(Dispatchers.IO) {
                    val programme = ProgrammeCatalogue.load(::readAsset).find(grant.identity.programmeId)
                        ?: throw IOException("The authorised programme is unavailable.")
                    val catalogueUrl = publicCatalogueUrl(programme)
                    fun exchange(task: HttpTask, control: ProbeControl, timeoutMs: Int): HttpReply {
                        var observed: PlaybackPreparationResult? = null
                        return limit.readPreparation(task, catalogueUrl) {
                            bound.readPreparation(task, control, timeoutMs, limit::preparationStopFailure)
                                .also { observed = it }.reply
                        }.also {
                            val call = observed
                            val failure = if (call == null) limit.preparationStopFailure() else call.failure
                            Log.i(TAG, "preparation role=${task.kind} host=${it.transfer.hostname} " +
                                "status=${it.transfer.status} outcome=${it.transfer.outcome} bytes=${it.transfer.bytes} " +
                                "callStartedMs=${call?.callStartedMs} callFinishedMs=${call?.callFinishedMs} failure=$failure " +
                                "responseGuard=${limit.responseGuardFailure()}")
                        }
                    }
                    val repository = AndroidPreviewCatalogue.create(::readAsset, MemoryPreviewStorage(), catalogueScope) {
                        task, control -> exchange(task, control, CONTROLLED_METADATA_TIMEOUT_MS)
                    }
                    val preview = repository.local(grant.identity.programmeId).previews
                        .firstOrNull { it.metadata.id == grant.identity.previewId }
                        ?: throw IOException("The authorised Preview is absent from the bundled Catalogue.")
                    SetupMaterialPreparation(owner, repository, exchange = ::exchange,
                        metadataTimeoutMs = CONTROLLED_METADATA_TIMEOUT_MS) to (programme.title to preview.metadata.title)
                }
                programmeTitle = titles.first
                previewTitle = titles.second
                catalogue = prepared.catalogue
                prepared
            },
            initialPreview = grant.identity,
        ) ?: throw IOException("Another Setup owns Playback.")
        setupOwner = context
        val visit = PlaybackSetupHost(feature, context)
        if (stopped != null) {
            closeSetup(visit)
            transport?.close()
            return
        }
        host = visit
        lifecycleScope.launch {
            context.materialWork.collect { work ->
                if (host === visit && work is SetupMaterialWork.Finished &&
                    work.outcome !in setOf(SetupMaterialOutcome.COMMITTED, SetupMaterialOutcome.REUSED)) {
                    Log.i(TAG, "preparation outcome=${work.outcome}")
                    stop(DevelopmentStop.SETUP_FAILED)
                }
            }
        }
        lifecycleScope.launch {
            context.configuration.collect {
                if (host === visit && initialNetworkRevision != null &&
                    it.networkDnsEvidenceVersion !== initialNetworkRevision) stop(DevelopmentStop.CONTEXT_CHANGED)
            }
        }
        if (grant.provenanceAttempt != null || grant.exact != null) lifecycleScope.launch {
            while (host === visit && stopped == null && !busy) {
                val expected = context.configuration.value
                if (visit.receivePreparedMaterial(expected) != null) {
                    play(visit, expected)
                    return@launch
                }
                delay(25)
            }
        }
    }

    private fun play(visit: PlaybackSetupHost, expected: SetupConfiguration) {
        val grant = authority ?: return
        val limit = admission ?: return
        val bound = transport ?: return
        if (busy || stopped != null || host !== visit) return
        val playConfirmedAtMs = SystemClock.elapsedRealtime()
        busy = true
        handoffJob = lifecycleScope.launch {
            val pq = grant.provenanceAttempt?.let { id ->
                PqNativeObservation(observeMixedMaster = true) { event -> Log.i(TAG, "livePq=$id $event") }
            }
            fun networkCurrent() = expected.networkDnsEvidenceVersion === initialNetworkRevision &&
                setup?.receiveAutomaticNetwork(expected)?.let(bound::matches) == true
            try {
                val selection = if (grant.exact != null) {
                    val material = visit.receivePreparedMaterial(expected)
                    val exact = material?.let {
                        qualifyExact(grant.exact, it) { task ->
                            check(visit.receivePreparedMaterial(expected) === it && networkCurrent())
                            readTechnical(task, it.master, bound, limit)
                        }
                    }
                    if (exact == null) {
                        stop(DevelopmentStop.EXACT_REQUEST_UNAVAILABLE)
                        return@launch
                    }
                    exact
                } else null
                val player = handoff.start(visit, expected, grant, qualified = {
                    stopped == null && limit.stopReason.value == null && host === visit && authority === grant &&
                        admission === limit && transport === bound && networkCurrent() && limit.stopReason.value == null &&
                        (selection == null || selection.material === visit.receivePreparedMaterial(expected) && selection.isCurrent())
                }, depart = {
                    host = null
                    closeSetup(visit)
                }, receiveMeter = { qualified ->
                    check(meterAdmission == null)
                    playbackMeterAdmission(this@ControlledPlaybackActivity).also { meterAdmission = it }.receive { qualified() }
                }) { evidence, meter ->
                    limit.beginPlayback()
                    playerCreating = true
                    grant.provenanceAttempt?.let { id -> lifecycleScope.launch {
                        val at2 = withTimeoutOrNull(4_000) {
                            val compatibility = assessPlaybackCompatibility(evidence.original, evidence.declarations,
                                NativeAt2Assessment(applicationContext))
                            "${compatibility.javaClass.simpleName} at2=${compatibility.initialAudio().javaClass.simpleName}"
                        }
                        Log.i(TAG, "livePq=$id compatibility=${at2 ?: "unconfirmed"} exactSelection=false")
                    } }
                    if (selection == null) Log.i(TAG, "requestedVideo=automatic requestedAudio=unset applied=media3-native-default " +
                        "master=owner-prepared host=${evidence.declarations.effectiveUri.host}")
                    NativePlaybackAttempt.create(this@ControlledPlaybackActivity, bound,
                        Uri.parse(evidence.declarations.effectiveUri.toString()), meter, initiallyPlaying = pq == null,
                        observeRetirement = true, preparedMaterial = evidence,
                        playConfirmedAtMs = playConfirmedAtMs, observation = pq, selection = selection).also {
                            native = it
                            if (pq != null) pq.attempt = it
                        }
                }
                if (player == null) {
                    stop(if (host === visit && !networkCurrent()) DevelopmentStop.CONTEXT_CHANGED else DevelopmentStop.SETUP_FAILED)
                } else {
                    val interaction = PlaybackInteraction(player.attempt, SystemClock::elapsedRealtime,
                        currentOwner = { native === player && stopped == null && limit.stopReason.value == null },
                        stop = { stop(DevelopmentStop.USER_STOP) })
                    playback = HostedPlayer(player, interaction, programmeTitle, previewTitle, expected.networkRequest.dns)
                    player.attempt.attachHost(this@ControlledPlaybackActivity)
                    player.attempt.prepare()
                    observe(player)
                    player.exactSelection?.let { facts ->
                        lifecycleScope.launch {
                            facts.collect { fact ->
                                if (native !== player) return@collect
                                Log.i(TAG, "exactSelection $fact")
                                if (fact.failure == ExactSelectionFailure.STALE_CONTEXT) stop(DevelopmentStop.CONTEXT_CHANGED)
                            }
                        }
                    }
                    if (pq != null) observeProvenance(player, pq, checkNotNull(grant.provenanceAttempt))
                }
            } catch (cancelled: CancellationException) {
                stop(DevelopmentStop.HOST_DEPARTED)
                throw cancelled
            } catch (failure: PlaybackMeterAdmissionException) {
                Log.i(TAG, "meterAdmissionFailed reason=${failure.reason}")
                stop(DevelopmentStop.SETUP_FAILED)
            } catch (failure: Exception) {
                Log.i(TAG, "handoffFailed type=${failure.javaClass.simpleName}")
                stop(DevelopmentStop.PLAYER_FAILED)
            } finally {
                busy = false
            }
        }
    }

    private suspend fun qualifyExact(request: DevelopmentExactRequest, material: SetupMaterialEvidence,
        read: suspend (HttpTask) -> HttpReply): ExactMediaSelection? {
        val manifest = material.declarations
        val explicitAudio = request.audioId?.let { id ->
            manifest.logicalAudio.singleOrNull { track ->
                track.declarations.any { it.stableId.value == id }
            }?.identity ?: return null
        }
        val video = if (request.videoId == null) AutomaticSetupVideo else {
            val identity = manifest.logicalVideos.singleOrNull { track ->
                track.declarations.any { it.stableId.value == request.videoId }
            }?.identity ?: return null
            FixedSetupVideo(identity)
        }
        val acquisition = SetupAudioAcquisition(material, video, explicitAudio, read)
        val compatibility = assessPlaybackCompatibility(material.original, manifest, developmentAssessment(), acquisition)
        val at2 = compatibility.initialAudio(video)
        val audioIdentity = explicitAudio ?: (at2 as? At2Initialisation.ExactRequest)?.identity
        val audio = audioIdentity?.let(::ExactSetupAudio)
        val options = compatibility.options(video, audio)
        val selection = audio?.let { compatibility.exactSelection(material, video, it) }
        val resolvedAudioId = manifest.logicalAudio.singleOrNull { audioIdentity != null && it.identity === audioIdentity }
            ?.declarations?.mapNotNull { it.stableId.value }?.distinct()?.singleOrNull()
        Log.i(TAG, "exactRequest video=${request.videoId ?: "automatic"} audio=${request.audioId ?: "at2"} " +
            "at2=${at2.javaClass.simpleName} resolvedAudio=$resolvedAudioId compatibility=${options.validity} " +
            "videoOptions=${options.video.size} audioOptions=${options.audio.size} legalVideo=${selection?.videoIdentities?.size ?: 0} " +
            audioRateCoverage(material))
        return selection
    }

    private suspend fun readTechnical(task: HttpTask, master: okhttp3.HttpUrl, bound: PlaybackSessionTransport,
        limit: ControlledPlaybackAdmission): HttpReply = suspendCancellableCoroutine { continuation ->
        val control = ProbeControl()
        continuation.invokeOnCancellation { control.stop("The Setup technical metadata request was cancelled.") }
        CoroutineScope(continuation.context).launch(Dispatchers.IO) {
            if (!continuation.isActive) return@launch
            continuation.resumeWith(runCatching {
                limit.readPreparation(task, master) {
                    bound.readPreparation(task, control, CONTROLLED_METADATA_TIMEOUT_MS, limit::preparationStopFailure).reply
                }.also {
                    Log.i(TAG, "preparation role=${task.kind} host=${it.transfer.hostname} status=${it.transfer.status} " +
                        "outcome=${it.transfer.outcome} bytes=${it.transfer.bytes}")
                }
            })
        }
    }

    private fun developmentAssessment() = NativeAt2Assessment(applicationContext, object : NativeAt2Assessment.Observation {
        private val videoResults = mutableMapOf<Pair<String?, At2Compatibility>, Int>()
        private val audioResults = mutableSetOf<String>()

        override fun video(format: Format, flags: Int?, result: At2Compatibility) {
            val key = format.sampleMimeType to result
            videoResults[key] = (videoResults[key] ?: 0) + 1
        }

        override fun audio(format: Format, flags: Int, direct: Boolean, pcm: Boolean, result: At2Compatibility) {
            audioResults += "mime=${format.sampleMimeType} channels=${format.channelCount} rate=${format.sampleRate} " +
                "rendererFlags=$flags directQuery=$direct pcmQuery=$pcm result=$result"
        }

        override fun audioContext(valid: Boolean) {
            Log.i(TAG, "compatibilityContext current=$valid video=$videoResults")
            audioResults.forEach { Log.i(TAG, "audioCompatibility $it") }
        }
    })

    private fun audioRateCoverage(material: SetupMaterialEvidence): String {
        val rows = material.declarations.audio
        return "declaredAudioRates=${rows.count { it.sampleRate.value != null }}/${rows.size}"
    }

    private fun observeProvenance(player: NativePlaybackAttempt, observer: PqNativeObservation, id: String) {
        lifecycleScope.launch {
            fun active() = native === player && stopped == null &&
                player.attempt.state.value.let { it.terminal == null && it.failure == null }
            while (active() && observer.selectionObserved == null) delay(20)
            if (!active()) return@launch
            val witnessed = observer.selectionObserved == true
            val revoked = if (witnessed) {
                provenanceRemovingMedia = true
                observer.removeMedia()
                withTimeoutOrNull(5_000) {
                    while (active() && observer.releaseObserved == null) delay(20)
                    observer.releaseObserved == true
                } == true
            } else false
            if (!active()) return@launch
            Log.i(TAG, "livePq=$id observations witnessed=$witnessed revoked=$revoked inlineSteeringBytes=${inlineSteeringBytes.get()}")
            stop(if (witnessed && revoked) DevelopmentStop.PROVENANCE_OBSERVED else DevelopmentStop.PROVENANCE_INCOMPLETE)
        }
    }

    private fun observe(player: NativePlaybackAttempt) {
        lifecycleScope.launch {
            var logged: PlaybackState? = null
            player.attempt.state.collect { state ->
                if (native !== player) return@collect
                val evidence = state.copy(engine = state.engine.copy(positionMs = null, bufferedPositionMs = null,
                    totalBufferedDurationMs = null), previewPositionMs = null, previewOriginMs = null, events = emptyList())
                if (evidence != logged) {
                    logged = evidence
                    Log.i(TAG, "phase=${state.engine.phase} playing=${state.engine.playing} positionMs=${state.engine.positionMs} " +
                        "firstFrame=${state.firstFrame != null} firstFrameMs=${state.firstFrame?.renderedAtMs} " +
                        "video=${state.videoInput?.forLog()} audio=${state.audioInput?.forLog()} error=${state.failure?.code} " +
                        "terminal=${state.terminal} playerRelease=${state.release}")
                }
                state.failure?.let(player.attempt::confirmUnrecoverable)
                // Clearing the source for the live Period witness can report ENDED before child release.
                if (state.terminal != null || (state.engine.phase == EnginePhase.ENDED && !provenanceRemovingMedia)) {
                    // Let the Attempt classify the Media3 observation before receiving its outcome.
                    yield()
                    player.attempt.state.value.developmentEndReason()?.let(::stop)
                }
            }
        }
    }

    private fun stop(reason: DevelopmentStop) {
        val limit = admission ?: return
        if (stopped != null) return
        val state = native?.attempt?.state?.value
        val firstReason = state?.takeIf { it.terminal != null }?.developmentEndReason() ?: limit.stopReason.value ?: reason
        stopped = firstReason
        limit.stop(firstReason)
        meterAdmission?.cancel()
        handoffJob?.cancel()
        val current = host
        host = null
        try {
            if (current != null) closeSetup(current)
        } finally {
            catalogueScope.cancel()
            val attempt = native?.attempt
            when (firstReason) {
                DevelopmentStop.HOST_DEPARTED -> attempt?.hostStopped(this, false, confirmedDeparture = true)
                DevelopmentStop.CONTEXT_CHANGED -> attempt?.invalidateContext()
                else -> attempt?.stop()
            }
            transport?.close()
        }
        Log.i(TAG, "stopping reason=$firstReason responseGuard=${limit.responseGuardFailure()} ${limit.usage()}")
        // The bounded retirement observation continues after this Activity departs.
        CoroutineScope(Dispatchers.Main.immediate).launch {
            val until = SystemClock.elapsedRealtime() + 10_000
            while (!resourcesRetired(limit) && SystemClock.elapsedRealtime() < until) delay(100)
            val returned = resourcesRetired(limit)
            if (!isDestroyed) retirement = returned
            Log.i(TAG, "appRetirementObserved=$returned ${resources.status()} ${limit.usage()} " +
                "nativeMediaOpens=${transport?.mediaOpenCount() ?: 0}")
            val evidence = transport?.evidence?.snapshot()
            evidence?.exchanges?.forEach {
                Log.i(TAG, "exchange=${it.id} connection=${it.connectionId} host=${it.hostname} " +
                    "status=${it.status} bodyBytes=${it.bodyBytes}")
            }
            evidence?.transfers?.forEach {
                Log.i(TAG, "load=${it.loadId} exchange=${it.exchangeId} role=${it.role} " +
                    "outcome=${it.outcome} effectiveBytes=${it.effectiveBytes}")
            }
        }
    }

    private fun closeSetup(visit: PlaybackSetupHost): Boolean = try {
        visit.leave()
    } catch (failure: RuntimeException) {
        setupClosureFailed = true
        Log.i(TAG, "setupClosureFailed type=${failure.javaClass.simpleName}")
        false
    }

    private fun resourcesRetired(limit: ControlledPlaybackAdmission): Boolean {
        val work = setupOwner?.cessation()
        val catalogueIdle = catalogue?.cessation?.let {
            it.outstanding.isEmpty() && it.unconfirmedSettlement == null
        } ?: true
        return !setupClosureFailed && (work == null || (work.jobs.outstanding.none { it.operation.group === work.owner } &&
            work.jobs.unconfirmed?.operation?.group !== work.owner)) && catalogueIdle &&
            (!transportOpening || (resources.retired() && limit.retiredHttp())) && meterAdmission?.retired() != false &&
            (!playerCreating || native?.let {
                it.attempt.state.value.release == PlayerRelease.RETURNED && it.presentation.player.value == null &&
                    it.playbackWorker?.isAlive == false
            } == true)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        remote.dispatch(event, playback?.interaction.takeIf { stopped == null }) || super.dispatchKeyEvent(event)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) playback?.interaction?.cancelKeys()
    }

    override fun onStop() {
        stop(DevelopmentStop.HOST_DEPARTED)
        super.onStop()
    }

    override fun onDestroy() {
        stop(DevelopmentStop.HOST_DEPARTED)
        catalogueScope.cancel()
        super.onDestroy()
    }

    @Composable
    private fun Screen() {
        val visit = host
        val configuration = visit?.context?.configuration?.collectAsState()?.value
        val player = playback
        val reason = stopped
        val grant = authority
        BackHandler(enabled = player == null || reason != null) {
            if (grant != null && reason == null) stop(DevelopmentStop.USER_STOP) else finish()
        }
        if (player != null && (reason == null || reason == DevelopmentStop.PLAYER_FAILED)) {
            val failureActions: (@Composable () -> Unit)? = if (reason == DevelopmentStop.PLAYER_FAILED) {
                { TerminalControls(reason) }
            } else null
            PlaybackPlayer(player.native, player.interaction, player.programme, player.preview, player.dns, failureActions)
            return
        }
        Box(Modifier.fillMaxSize().background(LocalPrestoColours.current.background)) {
            Column(Modifier.align(Alignment.BottomStart).safeDrawingPadding().background(LocalPrestoColours.current.surface)
                .padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.controlled_playback_title))
                if (grant == null) Text(stringResource(R.string.controlled_playback_authority_required))
                if (configuration != null) {
                    Text(configuration.material?.identity?.previewId ?: grant?.identity?.previewId.orEmpty())
                    Text(stringResource(if (configuration.hasApplicablePreparation) R.string.controlled_playback_prepared
                        else R.string.controlled_playback_preparing))
                    val dnsLabel = when (grant?.dns) {
                        ControlledPlaybackDns.HINET -> R.string.controlled_playback_dns_hinet
                        else -> R.string.controlled_playback_dns_current
                    }
                    Text(stringResource(R.string.controlled_playback_requested, stringResource(dnsLabel)))
                    Text(stringResource(R.string.controlled_playback_applied))
                }
                if (reason != null) {
                    TerminalControls(reason)
                    return@Column
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (visit != null && configuration != null) {
                        PrestoButton(enabled = !busy && configuration.hasApplicablePreparation &&
                            configuration.networkDnsEvidenceSettled, onClick = { play(visit, configuration) }) {
                            Text(stringResource(R.string.controlled_playback_start))
                        }
                    }
                    if (grant != null) {
                        PrestoButton(onClick = { stop(DevelopmentStop.USER_STOP) }) { Text(stringResource(R.string.checkpoint_stop)) }
                    } else PrestoButton(onClick = ::finish) { Text(stringResource(R.string.checkpoint_exit)) }
                }
            }
        }
    }

    @Composable
    private fun TerminalControls(reason: DevelopmentStop) {
        val exit = remember { FocusRequester() }
        Text(stringResource(R.string.controlled_playback_stop_reason, reason.name))
        Text(stringResource(when (retirement) {
            true -> R.string.controlled_playback_retired
            false -> R.string.controlled_playback_retirement_unconfirmed
            null -> R.string.checkpoint_retiring
        }))
        PrestoButton(modifier = Modifier.focusRequester(exit), onClick = ::finish) {
            Text(stringResource(R.string.checkpoint_exit))
        }
        LaunchedEffect(exit) { exit.requestFocus() }
    }

    private companion object {
        const val TAG = "PrestoDevelopmentPlayback"
        val authorityReceiver = ControlledPlaybackAuthorityReceiver()
        val mimePattern = Regex("(audio|video)/[A-Za-z0-9._+-]{1,80}")
        val codecPattern = Regex("[A-Za-z0-9., _-]{1,128}")

        fun RendererInput.forLog() = copy(mimeType = mimeType?.takeIf(mimePattern::matches),
            codecs = codecs?.takeIf(codecPattern::matches))
    }
}

internal fun PlaybackState.developmentEndReason(): DevelopmentStop? = when (terminal?.outcome) {
    PlaybackOutcome.COMPLETED -> DevelopmentStop.PLAYER_COMPLETED
    PlaybackOutcome.FAILED -> DevelopmentStop.PLAYER_FAILED
    PlaybackOutcome.STOPPED -> DevelopmentStop.USER_STOP
    PlaybackOutcome.INTERRUPTED -> DevelopmentStop.HOST_DEPARTED
    PlaybackOutcome.SKIPPED_TO_END -> DevelopmentStop.PLAYER_ENDED
    null -> DevelopmentStop.PLAYER_ENDED.takeIf { engine.phase == EnginePhase.ENDED && failure == null }
}
