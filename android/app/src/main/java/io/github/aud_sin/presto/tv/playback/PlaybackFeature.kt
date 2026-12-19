package io.github.aud_sin.presto.tv.playback

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import io.github.aud_sin.presto.tv.BuildConfig
import io.github.aud_sin.presto.tv.AndroidPreviewCatalogue
import io.github.aud_sin.presto.tv.PUBLIC_PREVIEW_TIMEOUT_MS
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.ProbeFailure
import io.github.aud_sin.presto.tv.playback.setup.PlaybackPreparationCache
import io.github.aud_sin.presto.tv.playback.setup.SetupTechnicalRead
import io.github.aud_sin.presto.tv.ui.UiPreferencesStore
import android.os.SystemClock
import io.github.aud_sin.presto.tv.measurement.DnsCatalogue
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueCessation
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueRepository
import io.github.aud_sin.presto.tv.measurement.PreviewAvailability
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueView
import io.github.aud_sin.presto.tv.measurement.Programme
import io.github.aud_sin.presto.tv.network.AndroidNetworks
import io.github.aud_sin.presto.tv.network.DefaultDnsLookup
import io.github.aud_sin.presto.tv.network.outstandingDefaultDns
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkCessation
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkLoader
import io.github.aud_sin.presto.tv.playback.artwork.ScopedArtworkCessation
import io.github.aud_sin.presto.tv.playback.artwork.openArtworkLoader
import io.github.aud_sin.presto.tv.playback.setup.PlaybackNetworkRequest
import io.github.aud_sin.presto.tv.playback.setup.PlaybackSetup
import io.github.aud_sin.presto.tv.playback.setup.PlaybackMediaPolicy
import io.github.aud_sin.presto.tv.playback.setup.SetupConfiguration
import io.github.aud_sin.presto.tv.playback.setup.SetupJobs
import io.github.aud_sin.presto.tv.playback.setup.SetupJobsCessation
import io.github.aud_sin.presto.tv.playback.setup.SetupMediaRequest
import io.github.aud_sin.presto.tv.playback.setup.SetupPlayReadiness
import io.github.aud_sin.presto.tv.playback.setup.SetupResourceOwner
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialIdentity
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialOutcome
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialPreparation
import io.github.aud_sin.presto.tv.playback.setup.SetupRandomDraw
import io.github.aud_sin.presto.tv.playback.setup.SetupWork
import io.github.aud_sin.presto.tv.playback.setup.SetupWorkKind
import io.github.aud_sin.presto.tv.playback.setup.setupElapsedMs
import io.github.aud_sin.presto.tv.playback.history.ReportContent
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportStore
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException

internal sealed interface SetupMaterialWork {
    data object Idle : SetupMaterialWork
    class Preparing : SetupMaterialWork
    data class Finished(val outcome: SetupMaterialOutcome) : SetupMaterialWork
}

internal val SetupMaterialOutcome.accepted: Boolean
    get() = this == SetupMaterialOutcome.COMMITTED || this == SetupMaterialOutcome.REUSED

internal enum class SetupDnsWorkSource { SETUP, PREVIOUS_SETUP, CATALOGUE, OTHER }

internal enum class FormalPlayRejection {
    STALE_CONFIRMATION, SETUP_INELIGIBLE, PREPARATION_NOT_SETTLED, RUNTIME_NOT_ADMITTED, MATERIAL_NOT_CURRENT,
    PRE_PLAY_WORK_NOT_RELEASED,
}

internal data class SetupDnsWork(val lookup: DefaultDnsLookup, val source: SetupDnsWorkSource)

internal data class SetupCessation(
    val owner: Any,
    val artwork: ScopedArtworkCessation?,
    val catalogue: PreviewCatalogueCessation?,
    val jobs: SetupJobsCessation,
    val defaultDns: SetupDnsWork?,
)

/** Main-thread business entry point. Accessing the Feature or restoring a host does not enter Setup. */
internal class PlaybackFeature(
    private val openSetup: () -> PlaybackSetup,
    private val openPreparation: suspend (PlaybackSetup) -> SetupMaterialPreparation,
    private val dispatcher: CoroutineDispatcher,
    private val elapsedMs: () -> Long = ::setupElapsedMs,
    private val artwork: ArtworkLoader<Bitmap>? = null,
    val formal: FormalPlayback? = null,
    private val preload: PlaybackPreload? = null,
    private val isolatedArtwork: (() -> ArtworkLoader<Bitmap>)? = null,
) {
    val artworkAvailable get() = artwork != null
    private val setupJobs = SetupJobs()
    private var processCatalogue: PreviewCatalogueRepository? = null
    var currentSetup: SetupContext? = null
        private set
    private var userSetup = false
    private var isolatedHold: java.io.Closeable? = null
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private class PlayIntent(val context: SetupContext, val configuration: SetupConfiguration, val job: Job) {
        var cancelledByHost = false
    }
    private var playIntent: PlayIntent? = null
    private val prePlay = MutableStateFlow(false)
    val preparingFormalPlay = prePlay.asStateFlow()

    fun preparationForeground(host: Any, visible: Boolean) = preload?.foreground(host, visible)

    fun holdPreparation() = preload?.hold()

    suspend fun awaitPreparationRelease(control: ProbeControl) {
        setupJobs.outstandingJobs().joinAll()
        processCatalogue?.awaitWithdrawnRefreshes()
        if (preload?.awaitRelease() == false) throw ProbeFailure("Playback preparation did not retire.")
        control.stopReason?.let { throw ProbeFailure(it) }
    }

    /** The ordinary app must never take ownership of inputs opened by a controlled host. */
    fun enterUserSetup(): SetupContext? = if (currentSetup == null || userSetup) enterSetup() else null

    /** Admit the first logical Setup entry, or return the existing context on ordinary re-entry. */
    fun enterSetup(): SetupContext {
        return currentSetup ?: beginSetup(openSetup, openPreparation, processOwned = true)
    }

    /** Admit isolated inputs only when no logical Setup is active. */
    internal fun enterSetup(
        openSetup: () -> PlaybackSetup,
        openPreparation: suspend (PlaybackSetup) -> SetupMaterialPreparation,
        initialPreview: SetupMaterialIdentity? = null,
    ): SetupContext? = if (currentSetup == null) beginSetup(openSetup, openPreparation,
        initialPreview = initialPreview) else null

    private fun beginSetup(
        openSetup: () -> PlaybackSetup,
        openPreparation: suspend (PlaybackSetup) -> SetupMaterialPreparation,
        processOwned: Boolean = false,
        initialPreview: SetupMaterialIdentity? = null,
    ): SetupContext {
        val acceptedAt = elapsedMs()
        val setup = openSetup()
        val artworkAdmission = when {
            processOwned && preload != null -> preload.artwork
            initialPreview != null -> null
            preload == null -> artwork?.open(suspended = true)
            else -> isolatedArtwork?.invoke()?.open(suspended = true)
        }
        if (!processOwned) isolatedHold = holdPreparation()
        return SetupContext(setup, openPreparation, dispatcher, elapsedMs, setupJobs, artworkAdmission,
            continueCompatibility = processOwned && preload == null,
            processPreload = preload.takeIf { processOwned },
            knownCatalogue = processCatalogue.takeIf { processOwned },
            catalogueOpened = { if (processOwned) processCatalogue = it }).also {
            currentSetup = it
            userSetup = processOwned
            it.initialise(acceptedAt, initialPreview)
        }
    }

    fun artworkCessation() = artwork?.cessation() ?: ArtworkCessation(true, 0, 0, 0, 0, 0)

    /** Live owner facts for this context. They confer no Play or Session admission. */
    fun setupCessation(context: SetupContext): SetupCessation? =
        if (currentSetup === context) context.cessation() else null

    /** End the specified logical context. A departed host cannot end a later context. */
    fun endSetup(context: SetupContext): Boolean {
        if (currentSetup !== context || formal?.page?.value?.let { it != FormalPlaybackPage.Setup } == true) return false
        playIntent?.job?.cancel()
        currentSetup = null
        userSetup = false
        context.close()
        isolatedHold?.close()
        isolatedHold = null
        return true
    }

    /** Formal confirmation is received separately from Setup work and from any controlled admission. */
    fun confirmFormalPlay(context: SetupContext, expected: SetupConfiguration,
        qualification: FormalPlaybackQualification? = null, hostCurrent: () -> Boolean = { false },
        from: CurrentPlaybackReport? = null,
        finished: (FormalPlayRejection?) -> Unit = {}): FormalPlayRejection? {
        if (!userSetup || currentSetup !== context || context.configuration.value !== expected) {
            return FormalPlayRejection.STALE_CONFIRMATION
        }
        if ((if (from == null) expected.nativePlayReadiness != SetupPlayReadiness.READY else !canStartAgain(context, expected, from)) ||
            context.receiveNetworkBinding(expected) == null
        ) {
            return FormalPlayRejection.SETUP_INELIGIBLE
        }
        val runtime = formal ?: return FormalPlayRejection.RUNTIME_NOT_ADMITTED
        if ((qualification != null && (!BuildConfig.DEBUG || from != null)) || !hostCurrent() || !runtime.canEstablish(from)) {
            return FormalPlayRejection.RUNTIME_NOT_ADMITTED
        }
        if (context.materialWork.value !is SetupMaterialWork.Finished) return FormalPlayRejection.PREPARATION_NOT_SETTLED
        val previous = playIntent
        if (previous?.job?.isActive == true && previous.context === context && previous.configuration === expected) {
            return null
        }
        val intent = scope.launch(start = CoroutineStart.LAZY) {
            val work = coroutineContext.job
            val selectionWatch = launch {
                context.configuration.first { it !== expected }
                work.cancel()
            }
            var rejection: FormalPlayRejection? = FormalPlayRejection.STALE_CONFIRMATION
            val hold = holdPreparation()
            var transferred = false
            try {
                context.pauseForPlay()
                context.logPlayCessation("withdrawn")
                context.awaitPlayWorkRelease()
                if (preload?.awaitRelease() == false || !context.playWorkReleased()) {
                    rejection = FormalPlayRejection.PRE_PLAY_WORK_NOT_RELEASED
                    return@launch
                }
                context.logPlayCessation("settled")
                if (playIntent?.job !== work || !hostCurrent() || currentSetup !== context) return@launch
                val binding = context.receiveNetworkBinding(expected) ?: return@launch
                val material = receivePreparedMaterial(context, expected)
                if (material == null) {
                    rejection = FormalPlayRejection.PREPARATION_NOT_SETTLED
                    return@launch
                }
                if (!context.reconfirmMaterial(expected, material, binding)) {
                    rejection = FormalPlayRejection.MATERIAL_NOT_CURRENT
                    return@launch
                }
                val identity = expected.material?.identity ?: return@launch
                val content = context.reportContent(identity) ?: return@launch
                coroutineContext.ensureActive()
                val currentBinding = context.confirmNetworkBinding(expected) ?: return@launch
                if (playIntent?.job !== work || !hostCurrent() || currentSetup !== context || !runtime.canEstablish(from) ||
                    !binding.matches(currentBinding.network, currentBinding.link, currentBinding.dns) ||
                    receivePreparedMaterial(context, expected) !== material) return@launch
                if (!context.playWorkReleased()) {
                    rejection = FormalPlayRejection.PRE_PLAY_WORK_NOT_RELEASED
                    return@launch
                }
                context.logPlayCessation("commit")
                val policy = from?.lastConfirmedRequest ?: PlaybackMediaPolicy.NativeDefault
                val request = InitialPlaybackRequest(identity, content, policy.video, policy.audio, expected.networkRequest)
                // One Main-thread commit consumes the intent and gives the Session sole Runtime ownership.
                playIntent = null
                context.withdrawArtwork()
                runtime.establish(request, material, currentBinding, qualification, from, { hold?.close() }) {
                    restoreAfterPlayback(context)
                }
                transferred = true
                prePlay.value = false
                rejection = null
            } finally {
                if (!transferred) hold?.close()
                selectionWatch.cancel()
                val current = playIntent?.takeIf { it.job === work }
                if (current != null) {
                    playIntent = null
                    context.endPlayPause()
                    prePlay.value = false
                }
                if (rejection == null || current?.cancelledByHost == false && hostCurrent() && currentSetup === context) {
                    finished(rejection)
                }
            }
        }
        playIntent = PlayIntent(context, expected, intent)
        prePlay.value = true
        previous?.job?.cancel()
        intent.start()
        return null
    }

    /** Current Report eligibility uses the retained logical request and local Setup evidence. */
    fun canStartAgain(context: SetupContext, expected: SetupConfiguration, report: CurrentPlaybackReport): Boolean =
        userSetup && currentSetup === context && report.canStartAgain &&
            expected.material?.identity == report.initialRequest.material && expected.networkRequest == report.initialRequest.network &&
            expected.nativePlayReadiness == SetupPlayReadiness.READY && context.receiveNetworkBinding(expected) != null

    fun cancelFormalPlay(context: SetupContext): Boolean {
        val intent = playIntent?.takeIf { currentSetup === context && it.context === context } ?: return false
        intent.cancelledByHost = true
        intent.job.cancel()
        return true
    }

    fun restoreAfterPlayback(context: SetupContext) {
        if (currentSetup === context) context.endPlayPause()
    }

    /** Main-thread check for the Setup side of reception. The receiving owner must establish its own continuity. */
    fun canReceiveSetupNetworkDns(context: SetupContext, expected: SetupConfiguration): Boolean =
        currentSetup === context && context.canReceiveNetworkDns(expected)

    fun receivePreparedMaterial(context: SetupContext, expected: SetupConfiguration): SetupMaterialEvidence? {
        if (currentSetup !== context || context.materialWork.value !is SetupMaterialWork.Finished) return null
        val work = context.cessation()
        if (work.catalogue?.let { it.outstanding.isEmpty() && it.unconfirmedSettlement == null } != true ||
            work.jobs.outstanding.any { it.operation.group === work.owner } ||
            work.jobs.unconfirmed?.operation?.group === work.owner ||
            work.defaultDns?.source in setOf(SetupDnsWorkSource.SETUP, SetupDnsWorkSource.CATALOGUE)) return null
        return context.receivePreparedMaterial(expected)
    }

    /** Setup actions are serialised on the Feature owner thread, independently of presentation. */
    class SetupContext internal constructor(
        private val setup: PlaybackSetup,
        openPreparation: suspend (PlaybackSetup) -> SetupMaterialPreparation,
        dispatcher: CoroutineDispatcher,
        private val elapsedMs: () -> Long,
        private val jobs: SetupJobs,
        val artwork: ArtworkLoader<Bitmap>.Admission? = null,
        continueCompatibility: Boolean,
        knownCatalogue: PreviewCatalogueRepository? = null,
        catalogueOpened: (PreviewCatalogueRepository) -> Unit = {},
        private val processPreload: PlaybackPreload? = null,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + dispatcher)
        private val resourceIdentity = SetupResourceOwner()
        // Only resource evidence carries over. Business inputs still await this context's preparation.
        private var catalogue: PreviewCatalogueRepository? = knownCatalogue
        private var preparation: Deferred<Result<SetupMaterialPreparation>>? =
            SetupWork(resourceIdentity, SetupWorkKind.OPENING).let { work ->
                jobs.track(work, scope.async(work, start = CoroutineStart.LAZY) {
                    try {
                        val opened = openPreparation(setup)
                        coroutineContext.ensureActive()
                        catalogue = opened.catalogue
                        catalogueOpened(opened.catalogue)
                        Result.success(opened)
                    } catch (error: IOException) {
                        Result.failure(error)
                    } catch (error: JSONException) {
                        Result.failure(error)
                    } catch (error: IllegalArgumentException) {
                        Result.failure(error)
                    }
                })
            }
        private var activeWork: Job? = null
        private val workState = MutableStateFlow<SetupMaterialWork>(SetupMaterialWork.Idle)
        val materialWork = workState.asStateFlow()
        val configuration = setup.state
        val sharedPreparation get() = processPreload != null

        fun prioritisePreview(identity: SetupMaterialIdentity) {
            processPreload?.prioritise(identity.programmeId, identity)
        }
        private var artworkPresentationActive = false
        private val playPause = MutableStateFlow(false)
        private val pausedForPlay get() = playPause.value
        private val automaticMediaWork = MutableStateFlow(false)
        private val manualMediaWork = MutableStateFlow<Job?>(null)
        val preparingMedia = automaticMediaWork.asStateFlow()

        init {
            if (continueCompatibility) scope.launch {
                // Receive late or changed network evidence against the existing Manifest.
                combine(configuration, materialWork, playPause, manualMediaWork) { expected, work, paused, manual ->
                    expected.takeIf { !paused && manual == null && (work as? SetupMaterialWork.Finished)?.outcome?.accepted == true }
                }.collect { expected ->
                    if (expected?.canRecheckMedia != true || !setup.needsCompatibility()) return@collect
                    val preparation = availablePreparation()?.takeIf { it.hasCompatibilityAssessment } ?: return@collect
                    launchTracked(SetupWorkKind.CONFIGURE_MEDIA) {
                        val work = workState.value as? SetupMaterialWork.Finished
                        if (work?.outcome?.accepted != true || manualMediaWork.value != null) return@launchTracked
                        automaticMediaWork.value = true
                        try {
                            preparation.configureMedia(expected, null, automatic = true)
                        } finally {
                            automaticMediaWork.value = false
                        }
                    }.join()
                }
            }
        }

        internal fun cessation(): SetupCessation {
            val artworkWork = artwork?.cessation()
            val ownedJobs = jobs.cessation()
            // A missing source means Catalogue evidence is unavailable.
            val catalogueWork = catalogue?.cessation
            // Look for the independent worker after reading the owners that can submit it.
            val dns = outstandingDefaultDns()?.let {
                val source = when (it.owner.group) {
                    resourceIdentity -> SetupDnsWorkSource.SETUP
                    catalogue?.resourceIdentity -> SetupDnsWorkSource.CATALOGUE
                    else -> if (it.owner.group is SetupResourceOwner) SetupDnsWorkSource.PREVIOUS_SETUP else SetupDnsWorkSource.OTHER
                }
                SetupDnsWork(it, source)
            }
            return SetupCessation(resourceIdentity, artworkWork, catalogueWork, ownedJobs, dns)
        }

        fun withdrawArtwork() {
            artworkPresentationActive = false
            if (processPreload == null) artwork?.suspendDemand()
        }

        fun restoreArtwork() {
            artworkPresentationActive = true
            if (processPreload == null && !pausedForPlay) artwork?.resumeDemand()
        }

        suspend fun programmes() = availablePreparation()?.programmes

        suspend fun local(programmeId: String) = availablePreparation()?.local(programmeId)

        /** The visit owns the waiter. Shared catalogue updates retain their own validity rules. */
        fun readPreviews(
            programme: Programme,
            maintain: Boolean,
            preserveOtherDemand: Boolean,
            receive: (PreviewCatalogueView?) -> Unit,
        ): Job = launchTracked(SetupWorkKind.PREVIEW_READ) {
            val programmeId = programme.id
            if (maintain) processPreload?.prioritise(programmeId)
            val catalogue = availablePreparation()?.takeIf { it.programmes.find(programmeId) == programme }
            coroutineContext.ensureActive()
            receive(catalogue?.local(programmeId))
            if (catalogue != null && maintain) {
                if (processPreload == null) materialWork.first { it !is SetupMaterialWork.Preparing }
                coroutineContext.ensureActive()
                val view = catalogue.refreshLocal(programmeId, preserveOtherDemand)
                coroutineContext.ensureActive()
                receive(view)
            }
        }

        fun receivePreviewAvailability(view: PreviewCatalogueView) {
            val identity = setup.material?.identity ?: return
            if (view.programmeId == identity.programmeId && view.previews.any {
                    it.metadata.programmeId == identity.programmeId && it.metadata.id == identity.previewId &&
                        it.availability == PreviewAvailability.UNAVAILABLE
                }
            ) setup.receiveUnavailableMaterial(identity)
        }

        internal fun initialise(acceptedAt: Long, initialPreview: SetupMaterialIdentity? = null) {
            if (workState.value == SetupMaterialWork.Idle) {
                startMaterialWork(acceptedAt) {
                    if (initialPreview != null) it.confirmPreview(initialPreview)
                    else it.initialise(acceptedAt) ?: SetupMaterialOutcome.CANCELLED
                }
            }
        }

        /** Explicit Random is a new action, with exclusion supplied by the current material lock. */
        fun random(finished: (SetupMaterialOutcome) -> Unit = {}): SetupMaterialWork.Preparing? {
            val acceptedAt = elapsedMs()
            return startMaterialWork(acceptedAt, finished) { it.random(acceptedAt) }
        }

        fun confirmPreview(
            identity: SetupMaterialIdentity,
            refresh: Boolean = false,
            finished: (SetupMaterialOutcome) -> Unit = {},
        ): SetupMaterialWork.Preparing? {
            prioritisePreview(identity)
            return startMaterialWork(finished = finished) { it.confirmPreview(identity, refresh) }
        }

        fun cancelMaterialWork(work: SetupMaterialWork.Preparing): Boolean {
            if (workState.value !== work) return false
            cancelActiveWork()
            workState.value = SetupMaterialWork.Finished(SetupMaterialOutcome.CANCELLED)
            return true
        }

        fun confirmNetwork(request: PlaybackNetworkRequest): Boolean =
            !pausedForPlay && preparation != null && setup.confirmNetwork(request)

        fun configureMedia(expected: SetupConfiguration, request: SetupMediaRequest?, finished: (Boolean) -> Unit): Job {
            if (pausedForPlay || manualMediaWork.value != null || preparingMedia.value) {
                finished(false)
                return Job().also { it.complete() }
            }
            val job = newTrackedJob(SetupWorkKind.CONFIGURE_MEDIA) {
                val accepted = availablePreparation()?.configureMedia(expected, request) == true
                coroutineContext.ensureActive()
                finished(accepted)
            }
            manualMediaWork.value = job
            job.invokeOnCompletion { manualMediaWork.compareAndSet(job, null) }
            job.start()
            return job
        }

        fun proposeDns(profileId: String): PlaybackSetup.DnsCandidate? =
            if (pausedForPlay || preparation == null) null else setup.proposeDns(profileId)

        fun confirmDns(candidate: PlaybackSetup.DnsCandidate): Boolean = !pausedForPlay && setup.confirmDns(candidate)

        fun cancelDns(candidate: PlaybackSetup.DnsCandidate) = setup.cancelDns(candidate)

        fun confirmCurrentNetworkDns() {
            if (!pausedForPlay && preparation != null) setup.confirmCurrentNetworkDns()
        }

        fun confirmOrdinaryDns(serviceId: String): Boolean =
            !pausedForPlay && preparation != null && setup.confirmOrdinaryDns(serviceId)

        internal fun canReceiveNetworkDns(expected: SetupConfiguration): Boolean =
            setup.canReceiveNetworkDns(expected)

        internal fun receiveNetworkBinding(expected: SetupConfiguration) =
            setup.receiveNetworkBinding(expected, Network::class.java)

        internal fun confirmNetworkBinding(expected: SetupConfiguration) = setup.confirmNetworkBinding(expected)

        internal fun receivePreparedMaterial(expected: SetupConfiguration) = setup.receivePreparedMaterial(expected)

        internal suspend fun reconfirmMaterial(expected: SetupConfiguration,
            material: SetupMaterialEvidence,
            binding: PlaybackNetworkBinding<Network>): Boolean = coroutineScope {
            val work = SetupWork(resourceIdentity, SetupWorkKind.RECONFIRMATION)
            jobs.track(work, async(work, start = CoroutineStart.LAZY) {
                availablePreparation()?.reconfirmMaterial(expected, material, binding) == true
            }).await()
        }

        internal fun reportContent(identity: SetupMaterialIdentity): ReportContent? {
            val repository = catalogue ?: return null
            val programme = repository.programmes.find(identity.programmeId) ?: return null
            val preview = repository.local(identity.programmeId).previews.singleOrNull {
                it.metadata.id == identity.previewId && it.availability == PreviewAvailability.AVAILABLE
            } ?: return null
            val title = preview.metadata.title ?: return null
            return try {
                ReportContent(programme.title, title, identity.programmeId, identity.previewId)
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        internal fun pauseForPlay() {
            playPause.value = true
            if (processPreload == null) artwork?.suspendDemand()
            jobs.cancel(resourceIdentity)
        }

        internal suspend fun awaitPlayWorkRelease() {
            jobs.outstandingJobs().joinAll()
            catalogue?.awaitWithdrawnRefreshes()
            if (processPreload == null) artwork?.awaitWithdrawnWorkers()
        }

        internal fun logPlayCessation(stage: String) {
            if (!BuildConfig.DEBUG) return
            val work = cessation()
            val artwork = work.artwork
            val catalogue = work.catalogue
            Log.i("PrestoFormal", "setupCessation=$stage artworkWorkers=${artwork?.owned?.workers} " +
                "artworkStopping=${artwork?.owned?.cancellationRequested} oldArtworkWorkers=${artwork?.otherWorkers} " +
                "artworkReleased=${artwork?.activeResourcesReleased} catalogueWorkers=${catalogue?.outstanding?.size} " +
                "catalogueStopping=${catalogue?.outstanding?.count { it.cancellationRequested }} " +
                "setupJobs=${work.jobs.outstanding.map { it.kind to it.cancellationRequested }} dns=${work.defaultDns?.source}")
        }

        internal fun endPlayPause() {
            playPause.value = false
            if (processPreload == null && preparation != null && artworkPresentationActive) artwork?.resumeDemand()
        }

        internal fun playWorkReleased(): Boolean {
            val evidence = cessation()
            val artworkReleased = evidence.artwork?.let { it.activeResourcesReleased && it.otherWorkers == 0 && !it.otherReleaseFailed } != false
            return artworkReleased && evidence.defaultDns?.source in setOf(null, SetupDnsWorkSource.OTHER) &&
                evidence.jobs.outstanding.isEmpty() && evidence.jobs.unconfirmed == null &&
                evidence.catalogue?.let { it.outstanding.isEmpty() && it.unconfirmedSettlement == null } == true
        }

        internal fun close() {
            if (processPreload == null) artwork?.close()
            preparation = null
            catalogue = null
            cancelActiveWork()
            scope.cancel()
            setup.close()
            workState.value = SetupMaterialWork.Idle
        }

        private suspend fun availablePreparation(): SetupMaterialPreparation? =
            preparation?.await()?.getOrNull()?.takeIf { preparation != null }

        private fun startMaterialWork(
            acceptedAt: Long? = null,
            finished: (SetupMaterialOutcome) -> Unit = {},
            perform: suspend (SetupMaterialPreparation) -> SetupMaterialOutcome,
        ): SetupMaterialWork.Preparing? {
            val opening = preparation?.takeUnless { pausedForPlay } ?: return null
            cancelActiveWork()
            val work = SetupMaterialWork.Preparing()
            val job = newTrackedJob(SetupWorkKind.MATERIAL) {
                val result = if (acceptedAt == null) {
                    opening.await()
                } else {
                    // Opening the local Catalogue consumes time from the same Random deadline.
                    val remainingMs = SetupRandomDraw.remainingMs(acceptedAt, elapsedMs())
                    withTimeoutOrNull(remainingMs) { opening.await() }
                }
                val outcome = when {
                    result == null -> SetupMaterialOutcome.DEADLINE
                    result.isFailure -> SetupMaterialOutcome.GLOBAL_FAILURE
                    else -> perform(result.getOrThrow())
                }
                if (activeWork === coroutineContext.job) {
                    activeWork = null
                    workState.value = SetupMaterialWork.Finished(outcome)
                    finished(outcome)
                }
            }
            activeWork = job
            workState.value = work
            job.start()
            return work
        }

        private fun launchTracked(kind: SetupWorkKind, perform: suspend CoroutineScope.() -> Unit): Job =
            if (pausedForPlay) Job().also { it.cancel() } else newTrackedJob(kind, perform).also { it.start() }

        private fun newTrackedJob(kind: SetupWorkKind, perform: suspend CoroutineScope.() -> Unit): Job {
            val work = SetupWork(resourceIdentity, kind)
            return jobs.track(work, scope.launch(work, start = CoroutineStart.LAZY, block = perform))
        }

        private fun cancelActiveWork() {
            val obsolete = activeWork
            activeWork = null
            setup.cancelMaterialOperation()
            obsolete?.cancel()
        }
    }

    companion object {
        fun open(context: Context, reports: () -> PlaybackReportStore): PlaybackFeature {
            val app = context.applicationContext
            val connectivity = requireNotNull(app.getSystemService(ConnectivityManager::class.java))
            val networks = AndroidNetworks(connectivity)
            fun defaultRoute() = connectivity.activeNetwork?.let { network ->
                networks.selectedLink(network)?.let { network to it }
            }
            val metadata = PlaybackMetadataHttp(::defaultRoute)
            val cache = PlaybackPreparationCache(::defaultRoute, elapsedMs = SystemClock::elapsedRealtime)
            val artwork = if (BuildConfig.PLAYBACK_ARTWORK) openArtworkLoader() else null
            suspend fun catalogue() = withContext(Dispatchers.IO) {
                AndroidPreviewCatalogue.open(app) { task, control -> metadata.read(task, control, PUBLIC_PREVIEW_TIMEOUT_MS) }
            }
            val preload = PlaybackPreload(::catalogue, metadata, cache, ::defaultRoute,
                artwork?.open(suspended = true)) { changed ->
                networks.observe(changed, includeLocalNetworks = true, handler = android.os.Handler(app.mainLooper))
            }
            return PlaybackFeature(
                openSetup = {
                    val catalogue = DnsCatalogue.load { path -> app.assets.open(path).bufferedReader().use { it.readText() } }
                    PlaybackSetup.open(catalogue, networks)
                },
                openPreparation = { setup ->
                    SetupMaterialPreparation(setup, catalogue(), exchange = metadata::read,
                        technicalExchange = ::SetupTechnicalRead,
                        freshnessElapsedMs = SystemClock::elapsedRealtime, prepared = cache, defaultRoute = ::defaultRoute)
                },
                dispatcher = Dispatchers.Main.immediate,
                artwork = artwork,
                formal = FormalPlayback(app, reports, UiPreferencesStore.open(app)),
                preload = preload,
                isolatedArtwork = if (BuildConfig.DEBUG && BuildConfig.PLAYBACK_ARTWORK) ::openArtworkLoader else null,
            )
        }
    }
}
