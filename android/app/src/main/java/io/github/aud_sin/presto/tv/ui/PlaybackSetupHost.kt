package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.aud_sin.presto.tv.measurement.CataloguePreview
import io.github.aud_sin.presto.tv.measurement.ArtworkRepresentation
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueView
import io.github.aud_sin.presto.tv.measurement.Programme
import io.github.aud_sin.presto.tv.measurement.ProgrammeStatus
import io.github.aud_sin.presto.tv.measurement.ProgrammeType
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.playback.AppleTvDispatch
import io.github.aud_sin.presto.tv.playback.OfficialAppleTv
import io.github.aud_sin.presto.tv.playback.PlaybackFeature
import io.github.aud_sin.presto.tv.playback.FormalPlayRejection
import io.github.aud_sin.presto.tv.playback.CurrentPlaybackReport
import io.github.aud_sin.presto.tv.playback.FormalPlaybackQualification
import io.github.aud_sin.presto.tv.playback.PlaybackDnsValidity
import io.github.aud_sin.presto.tv.playback.SetupMaterialWork
import io.github.aud_sin.presto.tv.playback.accepted
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkCandidate
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkPriority
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkRequest
import io.github.aud_sin.presto.tv.playback.artwork.ArtworkResult
import io.github.aud_sin.presto.tv.playback.artwork.VisitBackground
import io.github.aud_sin.presto.tv.playback.artwork.backgroundCandidates
import io.github.aud_sin.presto.tv.playback.setup.ExplicitPlaybackNetwork
import io.github.aud_sin.presto.tv.playback.setup.PlaybackNetworkRequest
import io.github.aud_sin.presto.tv.playback.setup.SetupDnsServiceOption
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialIdentity
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialOutcome
import io.github.aud_sin.presto.tv.playback.setup.SetupConfiguration
import kotlinx.coroutines.Job
import okhttp3.HttpUrl

internal enum class PlaybackSetupPage { SETUP, DNS, NETWORK, ADVANCED_DNS, PROGRAMME, TRAILER }

internal data class PlaybackSetupTitles(val programme: Programme?, val preview: CataloguePreview?)

internal data class RequestedPreview(
    val identity: SetupMaterialIdentity,
    val titles: PlaybackSetupTitles,
    val outcome: SetupMaterialOutcome? = null,
) {
    fun receivedBy(configuration: SetupConfiguration) =
        outcome?.accepted == true && configuration.material?.identity == identity
}

internal enum class AppleTvFailure { UNAVAILABLE, FAILED, NO_FOREGROUND_CHANGE }

internal class AppleTvRequest(val focus: Any, val resumeMaintenance: Boolean) {
    var paused = false
        internal set
}

internal class ProgrammeSelectionVisit {
    private val grids = mutableMapOf<ProgrammeType?, LazyGridState>()
    fun grid(type: ProgrammeType?) = grids.getOrPut(type) { LazyGridState() }
}

internal class TrailerSelectionVisit(val programme: Programme) {
    var background by mutableStateOf<VisitBackground?>(null)
        internal set
    var catalogue by mutableStateOf<PreviewCatalogueView?>(null)
        internal set
    var localReadComplete by mutableStateOf(false)
        internal set
    val focus = TvPageFocus()
    val scroll = LazyListState()
    var lastPreviewFocus by mutableStateOf<SetupMaterialIdentity?>(null)
    var focusRequest: Any? = null
        private set
    var focusRequestRevision by mutableIntStateOf(0)
        private set
    var appleTvRequest by mutableStateOf<AppleTvRequest?>(null)
        internal set
    var appleTvFailure by mutableStateOf<AppleTvFailure?>(null)
        internal set
    var appleTvAvailabilityRevision by mutableStateOf(0)
        internal set

    fun requestFocus(control: Any) {
        focusRequest = control
        focusRequestRevision++
    }

    fun finishFocusRequest(revision: Int) {
        if (focusRequestRevision == revision) focusRequest = null
    }
}

/** One host for a logical visit. The caller retains it during presentation recreation. */
internal class PlaybackSetupHost(
    private val feature: PlaybackFeature,
    val context: PlaybackFeature.SetupContext = feature.enterSetup(),
) {
    init {
        check(feature.currentSetup === context)
    }

    var page by mutableStateOf(PlaybackSetupPage.SETUP)
        private set
    var browsedService by mutableStateOf<String?>(null)
        private set
    private val pageFocus = PlaybackSetupPage.entries.associateWith { TvPageFocus() }
    private val profileFocus = mutableMapOf<String, String>()
    val focus get() = trailerVisit?.takeIf { page == PlaybackSetupPage.TRAILER }?.focus ?: pageFocus.getValue(page)

    var programmeVisit by mutableStateOf<ProgrammeSelectionVisit?>(null)
        private set
    var programmeType by mutableStateOf<ProgrammeType?>(null)
        private set
    var trailerVisit by mutableStateOf<TrailerSelectionVisit?>(null)
        private set
    var selectionOutcome by mutableStateOf<SetupMaterialOutcome?>(null)
        private set
    private var selection by mutableStateOf<MaterialSelection?>(null)
    val selectingMaterial get() = selection != null
    var requestedPreview by mutableStateOf<RequestedPreview?>(null)
        private set
    private var previewPreparation: SetupMaterialWork.Preparing? = null
    var selectionFocusRequest by mutableStateOf(0)
        private set
    private var previewRead: Job? = null
    private var previewReadToken: Any? = null
    private var maintainingPreviews = false
    val artwork = MaterialArtwork(context.artwork)
    private var artworkForeground by mutableStateOf(false)
    val resourceCessation get() = feature.setupCessation(context)
    val preparingFormalPlay get() = feature.preparingFormalPlay

    fun cancelFormalPreparation() {
        feature.cancelFormalPlay(context)
    }

    fun permitsArtwork(visit: Any): Boolean = context.artwork?.demandGeneration?.value != null && artworkForeground &&
        when (visit) {
            is ProgrammeSelectionVisit -> onProgrammeVisit(visit)
            is TrailerSelectionVisit -> onTrailerVisit(visit) && visit.appleTvRequest == null
            else -> false
        }

    fun updateArtwork(visit: Any, owner: Any, generation: Any?, desired: Map<ArtworkRequest, ArtworkPriority>) {
        artwork.update(owner, generation, if (permitsArtwork(visit)) desired else emptyMap())
    }

    fun backgroundFailed(
        visit: TrailerSelectionVisit, candidate: ArtworkCandidate, request: ArtworkRequest, failure: ArtworkResult.Failed,
    ) {
        if (!permitsArtwork(visit) || request.representation != ArtworkRepresentation.HERO ||
            request.identity != candidate.identity || request.reference != candidate.reference ||
            !artwork.isCurrentFailure(request, failure)) return
        visit.background = visit.background?.failed(candidate, visit.catalogue?.backgroundCandidates().orEmpty())
    }

    fun openProgrammes() {
        if (!onPage(PlaybackSetupPage.SETUP)) return
        pageFocus.getValue(page).record(PlaybackSetupControl.TRAILER)
        programmeVisit = ProgrammeSelectionVisit()
        page = PlaybackSetupPage.PROGRAMME
    }

    fun filterProgrammes(visit: Any, type: ProgrammeType?) {
        if (onProgrammeVisit(visit) && !selectingMaterial) programmeType = type
    }

    fun openTrailers(visit: Any, programme: Programme) {
        if (!onProgrammeVisit(visit) || selectingMaterial || programme.status != ProgrammeStatus.ACTIVE ||
            (programmeType != null && programme.type != programmeType)
        ) return
        focus.record(programme.id)
        artwork.clear()
        selectionOutcome = null
        val next = TrailerSelectionVisit(programme)
        trailerVisit = next
        page = PlaybackSetupPage.TRAILER
        readPreviews(next, maintain = true)
    }

    fun randomMaterial(visit: Any) {
        if (!onProgrammeVisit(visit) || selectingMaterial) return
        requestedPreview?.takeIf { it.outcome == null }?.let {
            requestedPreview = it.copy(outcome = SetupMaterialOutcome.CANCELLED)
            previewPreparation = null
        }
        startSelection(MaterialSelection(page, visit, PlaybackSetupControl.RANDOM), context::random)
    }

    fun confirmPreview(visit: TrailerSelectionVisit, previewId: String) {
        if (!onTrailerVisit(visit) || selectingMaterial || visit.appleTvRequest != null ||
            visit.appleTvFailure != null) return
        val programmeId = visit.programme.id
        val candidate = visit.catalogue?.selectable?.singleOrNull {
            it.metadata.id == previewId && it.metadata.programmeId == programmeId
        } ?: return
        val identity = SetupMaterialIdentity(programmeId, candidate.metadata.id)
        clearSelectionPages(keepPreviewRead = context.sharedPreparation)
        pageFocus.getValue(PlaybackSetupPage.SETUP).record(PlaybackSetupControl.TRAILER)
        page = PlaybackSetupPage.SETUP
        preparePreview(RequestedPreview(identity, PlaybackSetupTitles(visit.programme, candidate)))
    }

    fun retryPreview(expectedTitles: PlaybackSetupTitles? = null) {
        if (!onPage(PlaybackSetupPage.SETUP)) return
        val request = requestedPreview ?: context.configuration.value.material?.identity?.let {
            RequestedPreview(it, expectedTitles ?: PlaybackSetupTitles(null, null))
        }
        if (request != null) preparePreview(request.copy(outcome = null), retry = true)
        else {
            playRejection = null
            context.random()
        }
    }

    fun cancelPreviewPreparation() {
        val request = requestedPreview ?: return
        val work = previewPreparation ?: return
        if (onPage(PlaybackSetupPage.SETUP) && context.cancelMaterialWork(work)) {
            previewPreparation = null
            requestedPreview = request.copy(outcome = SetupMaterialOutcome.CANCELLED)
        }
    }

    private fun preparePreview(request: RequestedPreview, retry: Boolean = false) {
        val refresh = retry || playRejection == FormalPlayRejection.MATERIAL_NOT_CURRENT &&
            context.configuration.value.material?.identity == request.identity
        playRejection = null
        requestedPreview = request
        val work = context.confirmPreview(request.identity, refresh = refresh) { outcome ->
            if (requestedPreview === request) {
                previewPreparation = null
                requestedPreview = request.copy(outcome = outcome)
            }
        }
        if (requestedPreview === request) {
            previewPreparation = work
            if (work == null) requestedPreview = request.copy(outcome = SetupMaterialOutcome.CANCELLED)
        }
    }

    fun cancelSelection(visit: Any) {
        val request = selection ?: return
        val work = request.work ?: return
        if (request.visit !== visit || !onSelectionVisit(request) || !context.cancelMaterialWork(work)) return
        selection = null
        showSelectionOutcome(request, SetupMaterialOutcome.CANCELLED)
    }

    fun backFromTrailers(visit: TrailerSelectionVisit) {
        if (onTrailerVisit(visit)) back()
    }

    fun appleTvLink(visit: TrailerSelectionVisit): HttpUrl? =
        if (onTrailerVisit(visit)) {
            visit.programme.canonicalDetailUrl()
        } else null

    fun watchOnAppleTv(visit: TrailerSelectionVisit, appleTv: OfficialAppleTv) {
        if (!onTrailerVisit(visit) || selectingMaterial ||
            visit.appleTvRequest != null || visit.appleTvFailure != null) return
        val url = appleTvLink(visit) ?: return
        val request = AppleTvRequest(visit.focus.previousId ?: PlaybackSetupControl.WATCH_ON_APPLE_TV,
            maintainingPreviews && previewRead?.isActive == true)
        // Latch before dispatch so an activation or callback cannot submit a second request.
        visit.appleTvRequest = request
        withdrawArtwork()
        val result = appleTv.dispatch(url)
        if (!onTrailerVisit(visit) || visit.appleTvRequest !== request) return
        when (result) {
            AppleTvDispatch.REQUESTED -> withdrawPreviewRead()
            AppleTvDispatch.UNAVAILABLE, AppleTvDispatch.FAILED -> {
                visit.appleTvRequest = null
                if (artworkForeground) context.restoreArtwork()
                visit.appleTvFailure = if (result == AppleTvDispatch.UNAVAILABLE) AppleTvFailure.UNAVAILABLE
                else AppleTvFailure.FAILED
                visit.requestFocus(request.focus)
                visit.appleTvAvailabilityRevision++
            }
        }
    }

    fun appleTvHostPaused() {
        if (feature.currentSetup !== context) return
        artworkForeground = false
        feature.cancelFormalPlay(context)
        withdrawArtwork()
        trailerVisit?.takeIf(::onTrailerVisit)?.appleTvRequest?.paused = true
    }

    fun appleTvHostResumed() {
        if (feature.currentSetup !== context) return
        artworkForeground = true
        val visit = trailerVisit
        val request = visit?.appleTvRequest
        if (request == null) context.restoreArtwork()
        else if (request.paused) finishAppleTvRequest(visit, request)
    }

    fun appleTvHostStayedInForeground(visit: TrailerSelectionVisit, request: AppleTvRequest) {
        if (!request.paused) finishAppleTvRequest(visit, request, AppleTvFailure.NO_FOREGROUND_CHANGE)
    }

    fun dismissAppleTvFailure(visit: TrailerSelectionVisit) {
        if (onTrailerVisit(visit)) visit.appleTvFailure = null
    }

    private fun finishAppleTvRequest(
        visit: TrailerSelectionVisit,
        request: AppleTvRequest,
        failure: AppleTvFailure? = null,
    ) {
        if (!onTrailerVisit(visit) || visit.appleTvRequest !== request) return
        visit.appleTvRequest = null
        if (artworkForeground) context.restoreArtwork()
        visit.appleTvFailure = failure
        visit.requestFocus(request.focus)
        visit.appleTvAvailabilityRevision++
        readPreviews(visit, maintain = request.resumeMaintenance, preserveOtherDemand = true)
    }

    fun openDns() {
        if (onPage(PlaybackSetupPage.SETUP)) page = PlaybackSetupPage.DNS
    }

    fun openNetwork() {
        if (onPage(PlaybackSetupPage.DNS)) page = PlaybackSetupPage.NETWORK
    }

    fun openAdvancedDns() {
        if (!onPage(PlaybackSetupPage.DNS)) return
        val configuration = context.configuration.value
        val services = configuration.dnsServices
        val confirmedService = (configuration.networkRequest.dns as? ResolverProfile)?.resolver
        browsedService = sequenceOf(browsedService, confirmedService).filterNotNull()
            .firstOrNull { id -> services.any { it.id == id } }
            ?: services.firstOrNull { it.qualifiedProfiles().isNotEmpty() }?.id
        page = PlaybackSetupPage.ADVANCED_DNS
    }

    /** Returns false at the root so the caller can confirm logical departure. */
    fun back(): Boolean {
        if (feature.currentSetup !== context) return false
        if (feature.cancelFormalPlay(context)) return true
        page = when (page) {
            PlaybackSetupPage.SETUP -> return false
            PlaybackSetupPage.DNS -> PlaybackSetupPage.SETUP
            PlaybackSetupPage.NETWORK, PlaybackSetupPage.ADVANCED_DNS -> PlaybackSetupPage.DNS

            PlaybackSetupPage.PROGRAMME -> {
                clearSelectionPages()
                PlaybackSetupPage.SETUP
            }
            PlaybackSetupPage.TRAILER -> {
                val restoreArtwork = artworkForeground && trailerVisit?.appleTvRequest != null
                closeTrailerVisit()
                if (restoreArtwork) context.restoreArtwork()
                PlaybackSetupPage.PROGRAMME
            }
        }
        return true
    }

    fun leave(): Boolean {
        clearSelectionPages()
        return feature.endSetup(context)
    }

    fun confirmFormalPlay(expected: SetupConfiguration,
        qualification: FormalPlaybackQualification? = null,
        finished: (FormalPlayRejection?) -> Unit = {}) =
        if (onPage(PlaybackSetupPage.SETUP) && mediaActionsAvailable(expected)) {
            feature.confirmFormalPlay(context, expected, qualification, hostCurrent = {
                artworkForeground && onPage(PlaybackSetupPage.SETUP) && mediaActionsAvailable(expected)
            }, finished = finished)
        } else FormalPlayRejection.STALE_CONFIRMATION

    var playRejection by mutableStateOf<FormalPlayRejection?>(null)
        private set

    fun play(expected: SetupConfiguration) {
        playRejection = null
        confirmFormalPlay(expected, finished = { playRejection = it })?.let { playRejection = it }
    }

    fun canStartAgain(expected: SetupConfiguration, current: CurrentPlaybackReport) =
        feature.canStartAgain(context, expected, current)

    fun startAgain(current: CurrentPlaybackReport) {
        playRejection = null
        feature.confirmFormalPlay(context, context.configuration.value, from = current,
            hostCurrent = { onPage(PlaybackSetupPage.SETUP) }, finished = { playRejection = it })
            ?.let { playRejection = it }
    }

    fun restoreAfterPlayback() {
        playRejection = null
        feature.cancelFormalPlay(context)
        feature.restoreAfterPlayback(context)
    }

    fun receivePreparedMaterial(expected: SetupConfiguration) =
        if (onPage(PlaybackSetupPage.SETUP) && mediaActionsAvailable(expected)) {
            feature.receivePreparedMaterial(context, expected)
        } else null

    private fun mediaActionsAvailable(expected: SetupConfiguration) =
        !selectingMaterial &&
            context.materialWork.value is SetupMaterialWork.Finished && requestedPreview?.receivedBy(expected) != false



    fun browseService(id: String) {
        if (onPage(PlaybackSetupPage.ADVANCED_DNS) && context.configuration.value.dnsServices.any { it.id == id }) {
            browsedService = id
        }
    }

    fun recordProfileFocus(service: String, id: String) {
        profileFocus[service] = id
    }

    fun preferredProfile(service: SetupDnsServiceOption): String? {
        val qualified = service.qualifiedProfiles()
        val confirmed = context.configuration.value.networkRequest.dns.id
        return focusOrder(profileFocus[service.id]?.takeIf { it in qualified } ?: confirmed, qualified).firstOrNull()
    }

    fun confirmProfile(id: String): Boolean {
        if (!onPage(PlaybackSetupPage.ADVANCED_DNS)) return false
        val service = context.configuration.value.dnsServices.firstOrNull { it.id == browsedService }
        if (service == null || id !in service.qualifiedProfiles()) return false
        val candidate = context.proposeDns(id) ?: return false
        return context.confirmDns(candidate)
    }

    fun confirmCurrentNetworkDns() {
        if (onPage(PlaybackSetupPage.DNS)) context.confirmCurrentNetworkDns()
    }

    fun confirmOrdinaryDns(serviceId: String): Boolean =
        onPage(PlaybackSetupPage.DNS) && context.confirmOrdinaryDns(serviceId)

    fun confirmNetwork(request: PlaybackNetworkRequest): Boolean {
        if (!onPage(PlaybackSetupPage.NETWORK)) return false
        if (request is ExplicitPlaybackNetwork && context.configuration.value.networkOptions.none { it.target === request }) {
            return false
        }
        return context.confirmNetwork(request)
    }

    suspend fun lockedTitles(identity: SetupMaterialIdentity): PlaybackSetupTitles? {
        if (context.configuration.value.material?.identity != identity) return null
        val programme = context.programmes()?.find(identity.programmeId)
        val preview = context.local(identity.programmeId)?.previews?.singleOrNull {
            it.metadata.id == identity.previewId && it.metadata.programmeId == identity.programmeId
        }
        return PlaybackSetupTitles(programme, preview).takeIf { context.configuration.value.material?.identity == identity }
    }

    private fun onProgrammeVisit(visit: Any) = onPage(PlaybackSetupPage.PROGRAMME) && programmeVisit === visit

    private fun onTrailerVisit(visit: TrailerSelectionVisit) = onPage(PlaybackSetupPage.TRAILER) && trailerVisit === visit

    private fun onSelectionVisit(request: MaterialSelection) = when (request.page) {
        PlaybackSetupPage.PROGRAMME -> onProgrammeVisit(request.visit)
        PlaybackSetupPage.TRAILER -> onPage(PlaybackSetupPage.TRAILER) && trailerVisit === request.visit
        else -> false
    }

    private fun readPreviews(visit: TrailerSelectionVisit, maintain: Boolean, preserveOtherDemand: Boolean = false) {
        withdrawPreviewRead()
        val token = Any()
        previewReadToken = token
        maintainingPreviews = maintain
        previewRead = context.readPreviews(visit.programme, maintain, preserveOtherDemand) { view ->
            if (onTrailerVisit(visit) && previewReadToken === token) {
                view?.let(context::receivePreviewAvailability)
                visit.catalogue = view
                if (context.artwork != null && visit.background == null) {
                    visit.background = VisitBackground.choose(view?.backgroundCandidates().orEmpty())
                }
                visit.localReadComplete = true
            }
        }
    }

    private fun withdrawPreviewRead(cancel: Boolean = true) {
        previewReadToken = null
        if (cancel) previewRead?.cancel()
        previewRead = null
        maintainingPreviews = false
    }

    private fun startSelection(
        request: MaterialSelection,
        start: ((SetupMaterialOutcome) -> Unit) -> SetupMaterialWork.Preparing?,
    ) {
        selection = request
        selectionOutcome = null
        request.work = start { outcome ->
            if (selection === request && onSelectionVisit(request)) {
                selection = null
                if (outcome.accepted) {
                    requestedPreview = null
                    previewPreparation = null
                    clearSelectionPages()
                    pageFocus.getValue(PlaybackSetupPage.SETUP).record(PlaybackSetupControl.TRAILER)
                    page = PlaybackSetupPage.SETUP
                } else {
                    showSelectionOutcome(request, outcome)
                }
            }
        }
        if (request.work == null && selection === request) {
            selection = null
            showSelectionOutcome(request, SetupMaterialOutcome.CANCELLED)
        }
    }

    private fun showSelectionOutcome(request: MaterialSelection, outcome: SetupMaterialOutcome) {
        selectionOutcome = outcome
        if (focus.previousId == PlaybackSetupControl.CANCEL_SELECTION) {
            focus.record(request.control)
            selectionFocusRequest++
        }
        trailerVisit?.let { readPreviews(it, maintain = false) }
    }

    private fun closeTrailerVisit(keepPreviewRead: Boolean = false) {
        artwork.clear()
        trailerVisit = null
        withdrawPreviewRead(cancel = !keepPreviewRead)
        clearSelection()
    }

    private fun withdrawArtwork() {
        context.withdrawArtwork()
        artwork.clear()
    }

    private fun clearSelectionPages(keepPreviewRead: Boolean = false) {
        programmeVisit = null
        closeTrailerVisit(keepPreviewRead)
    }

    private fun clearSelection() {
        val work = selection?.work
        selection = null
        selectionOutcome = null
        if (work != null) context.cancelMaterialWork(work)
    }

    private fun onPage(expected: PlaybackSetupPage) = feature.currentSetup === context && page == expected

    private class MaterialSelection(val page: PlaybackSetupPage, val visit: Any, val control: Any) {
        var work: SetupMaterialWork.Preparing? = null
    }
}

private fun SetupDnsServiceOption.qualifiedProfiles(): List<String> =
    profiles.filter { it.validity == PlaybackDnsValidity.POLICY_COMPATIBLE }.map { it.id }
