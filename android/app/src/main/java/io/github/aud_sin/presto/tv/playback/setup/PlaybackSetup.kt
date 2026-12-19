package io.github.aud_sin.presto.tv.playback.setup

import android.net.Network
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsCatalogue
import io.github.aud_sin.presto.tv.measurement.DnsCatalogueStatus
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.HlsManifest
import io.github.aud_sin.presto.tv.measurement.ProgrammeCatalogue
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.appleAsset
import io.github.aud_sin.presto.tv.measurement.declaresVideo
import io.github.aud_sin.presto.tv.measurement.dnsProfileId
import io.github.aud_sin.presto.tv.measurement.executableProfile
import io.github.aud_sin.presto.tv.network.AndroidNetworks
import io.github.aud_sin.presto.tv.network.LocalLinkDetails
import io.github.aud_sin.presto.tv.network.VpnObservation
import io.github.aud_sin.presto.tv.playback.PlaybackDnsValidity
import io.github.aud_sin.presto.tv.playback.PlaybackNetworkBinding
import io.github.aud_sin.presto.tv.playback.playbackDnsValidity
import io.github.aud_sin.presto.tv.playback.selectAutomaticPlaybackNetwork
import java.io.Closeable
import kotlin.random.Random
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl

internal sealed interface PlaybackNetworkRequest
internal data object AutomaticPlaybackNetwork : PlaybackNetworkRequest

/** Logical target for one continuously observed physical connection within Setup. */
internal class ExplicitPlaybackNetwork(val transport: String) : PlaybackNetworkRequest

internal data class SetupNetworkRequest(
    val network: PlaybackNetworkRequest = AutomaticPlaybackNetwork,
    val dns: DnsSelection = CurrentNetworkDns,
)

internal data class SetupNetworkEvidence(
    val target: ExplicitPlaybackNetwork,
    val isDefault: Boolean,
    val link: LocalLinkDetails?,
    val canObservePrivateDns: Boolean,
)

internal enum class SetupNetworkAvailability { PENDING, AVAILABLE, UNAVAILABLE, AMBIGUOUS, VPN_BLOCKED }

internal data class SetupNetworkOption(
    val transport: String,
    val availability: SetupNetworkAvailability,
    val target: ExplicitPlaybackNetwork?,
)

internal data class SetupDnsProfileOption(
    val id: String,
    val protocol: DnsProtocol,
    val family: Int,
    val validity: PlaybackDnsValidity,
)

internal data class SetupDnsServiceOption(
    val id: String,
    val name: String,
    val simplifiedChineseName: String?,
    val status: DnsCatalogueStatus,
    val profiles: List<SetupDnsProfileOption>,
) {
    val defaultProfile get() = profiles.singleOrNull { it.id == ordinaryDnsProfileId(id) }
}

private fun ordinaryDnsProfileId(service: String) = dnsProfileId(service, DnsProtocol.UDP, 4)

internal data class SetupMaterialIdentity(val programmeId: String, val previewId: String)

internal data object OutstandingAt2Initialisation : At2Initialisation

/** The stable material lock exposed to receivers. Each configuration carries its own request values. */
internal class SetupMaterialLock(val identity: SetupMaterialIdentity)

internal class SetupConfirmedMaterial(val identity: SetupMaterialIdentity) {
    val lock = SetupMaterialLock(identity)
    var video: SetupVideoRequest = AutomaticSetupVideo
        private set
    var audio: ExactSetupAudio? = null
        private set
    var videoCaption: SetupVideoOption? = null
        private set
    var audioCaption: SetupAudioOption? = null
        private set
    var at2Initialisation: At2Initialisation = OutstandingAt2Initialisation
        private set

    fun receiveAt2(result: At2Initialisation) {
        check(at2Initialisation !is At2Initialisation.ExactRequest)
        at2Initialisation = result
        if (result is At2Initialisation.ExactRequest) audio = ExactSetupAudio(result.identity)
    }

    fun confirm(request: SetupMediaRequest) {
        when (request) {
            is SetupVideoRequest -> {
                video = request
                if (request == AutomaticSetupVideo) videoCaption = null
            }
            is ExactSetupAudio -> audio = request
        }
    }

    fun updateCaptions(options: SetupMediaOptions) {
        options.video.firstOrNull { it.request == video }?.let { videoCaption = it }
        options.audio.firstOrNull { it.request == audio }?.let { audioCaption = it }
    }
}

internal class SetupMaterialEvidence(val master: HttpUrl, val declarations: HlsManifest, val original: String,
    val freshness: SetupMasterFreshness? = null, val preparationRoute: Any? = null)

internal enum class SetupMaterialValidity {
    UNRESOLVED, PREPARED, CATALOGUE_UNAVAILABLE, RUNTIME_ASSET_UNAVAILABLE, ADDRESS_CHANGED,
    MANIFEST_UNAVAILABLE, INSUFFICIENT_DECLARATIONS, BLOCKING_DECLARATION,
}

internal enum class SetupPlayReadiness {
    CONTEXT_ENDED, MATERIAL_UNRESOLVED, MATERIAL_REVALIDATION_REQUIRED, MATERIAL_EVIDENCE_INSUFFICIENT,
    MATERIAL_UNVERIFIABLE, MATERIAL_INVALID, NETWORK_UNVERIFIABLE, NETWORK_UNAVAILABLE, NETWORK_AMBIGUOUS,
    VPN_BLOCKED, DNS_UNVERIFIABLE, DNS_INCOMPATIBLE, EXACT_AUDIO_REQUIRED, MEDIA_EVIDENCE_INSUFFICIENT,
    MEDIA_UNVERIFIABLE, MEDIA_CONFLICT, MEDIA_INCOMPATIBLE, READY,
}

/** Confirmed requests and their current validity. Runtime addresses and declarations stay in the owner. */
internal data class SetupConfiguration(
    val active: Boolean,
    val networkRequest: SetupNetworkRequest,
    val networkCandidates: List<ExplicitPlaybackNetwork>,
    val networkAvailability: SetupNetworkAvailability,
    val dnsValidity: PlaybackDnsValidity,
    val networkDnsEvidenceVersion: Any,
    val networkDnsEvidenceSettled: Boolean,
    val material: SetupMaterialLock?,
    val materialValidity: SetupMaterialValidity,
    val hasApplicablePreparation: Boolean,
    val at2Initialisation: At2Initialisation?,
    val networkOptions: List<SetupNetworkOption>,
    val dnsServices: List<SetupDnsServiceOption>,
    val videoRequest: SetupVideoRequest?,
    val audioRequest: ExactSetupAudio?,
    val videoCaption: SetupVideoOption?,
    val audioCaption: SetupAudioOption?,
    val mediaOptions: SetupMediaOptions,
    val mediaEvidenceVersion: Any,
    val compatibilityReceived: Boolean,
) {
    val canRetryMedia: Boolean
        get() = canRecheckMedia && compatibilityReceived && playReadiness in setOf(
            SetupPlayReadiness.EXACT_AUDIO_REQUIRED, SetupPlayReadiness.MEDIA_EVIDENCE_INSUFFICIENT,
            SetupPlayReadiness.MEDIA_UNVERIFIABLE, SetupPlayReadiness.MEDIA_CONFLICT,
            SetupPlayReadiness.MEDIA_INCOMPATIBLE,
        )

    val canRecheckMedia: Boolean
        get() = active && hasApplicablePreparation && networkDnsEvidenceSettled &&
            networkAvailability == SetupNetworkAvailability.AVAILABLE && dnsValidity == PlaybackDnsValidity.POLICY_COMPATIBLE

    /** The dependencies required to open an ordinary native Playback Session. */
    val nativePlayReadiness: SetupPlayReadiness
        get() {
            if (!active) return SetupPlayReadiness.CONTEXT_ENDED
            if (material == null) return SetupPlayReadiness.MATERIAL_UNRESOLVED
            when (materialValidity) {
                SetupMaterialValidity.ADDRESS_CHANGED -> return SetupPlayReadiness.MATERIAL_REVALIDATION_REQUIRED
                SetupMaterialValidity.CATALOGUE_UNAVAILABLE, SetupMaterialValidity.BLOCKING_DECLARATION ->
                    return SetupPlayReadiness.MATERIAL_INVALID
                SetupMaterialValidity.RUNTIME_ASSET_UNAVAILABLE, SetupMaterialValidity.MANIFEST_UNAVAILABLE ->
                    return SetupPlayReadiness.MATERIAL_UNVERIFIABLE
                else -> if (!hasApplicablePreparation) return SetupPlayReadiness.MATERIAL_EVIDENCE_INSUFFICIENT
            }
            if (!networkDnsEvidenceSettled && networkAvailability != SetupNetworkAvailability.VPN_BLOCKED) {
                return SetupPlayReadiness.NETWORK_UNVERIFIABLE
            }
            when (networkAvailability) {
                SetupNetworkAvailability.PENDING -> return SetupPlayReadiness.NETWORK_UNVERIFIABLE
                SetupNetworkAvailability.UNAVAILABLE -> return SetupPlayReadiness.NETWORK_UNAVAILABLE
                SetupNetworkAvailability.AMBIGUOUS -> return SetupPlayReadiness.NETWORK_AMBIGUOUS
                SetupNetworkAvailability.VPN_BLOCKED -> return SetupPlayReadiness.VPN_BLOCKED
                SetupNetworkAvailability.AVAILABLE -> Unit
            }
            when (dnsValidity) {
                PlaybackDnsValidity.PENDING -> return SetupPlayReadiness.DNS_UNVERIFIABLE
                PlaybackDnsValidity.INCOMPATIBLE -> return SetupPlayReadiness.DNS_INCOMPATIBLE
                PlaybackDnsValidity.POLICY_COMPATIBLE -> Unit
            }
            return SetupPlayReadiness.READY
        }

    val playReadiness: SetupPlayReadiness
        get() {
            val readiness = nativePlayReadiness
            if (readiness != SetupPlayReadiness.READY) return readiness
            if (audioRequest == null) return SetupPlayReadiness.EXACT_AUDIO_REQUIRED
            return when (mediaOptions.validity) {
                SetupMediaValidity.INSUFFICIENT -> SetupPlayReadiness.MEDIA_EVIDENCE_INSUFFICIENT
                SetupMediaValidity.UNKNOWN -> SetupPlayReadiness.MEDIA_UNVERIFIABLE
                SetupMediaValidity.CONFLICT -> SetupPlayReadiness.MEDIA_CONFLICT
                SetupMediaValidity.INCOMPATIBLE -> SetupPlayReadiness.MEDIA_INCOMPATIBLE
                SetupMediaValidity.SUPPORTED, SetupMediaValidity.AUDIO_CAPABILITY_UNESTABLISHED -> SetupPlayReadiness.READY
            }
        }
}

/** In-process business state. Its owner serialises calls and retains it across presentation visits. */
internal class PlaybackSetup(catalogue: DnsCatalogue) {
    internal class DnsCandidate internal constructor(val profile: ResolverProfile)
    internal class MaterialOperation(val job: Job, val draw: SetupRandomDraw?) {
        var candidate: SetupPreviewCandidate? = null
            private set

        fun select(candidate: SetupPreviewCandidate) {
            this.candidate = candidate
        }

        fun clearCandidate() {
            candidate = null
        }
    }

    internal class At2Reception(
        val operation: MaterialOperation,
        val material: SetupConfirmedMaterial,
        val evidence: SetupMaterialEvidence,
        val work: Job,
        val request: SetupMediaRequest?,
    )

    var confirmed = SetupNetworkRequest()
        private set
    var material: SetupConfirmedMaterial? = null
        private set
    var materialEvidence: SetupMaterialEvidence? = null
        private set
    private var materialValidity = SetupMaterialValidity.UNRESOLVED
    private var observation: SetupNetworkObservation<*>? = null
    private var vpn = VpnObservation.UNAVAILABLE
    private var observedNetworks = emptyList<SetupNetworkEvidence>()
    private var pendingDns: DnsCandidate? = null
    private var initialised = false
    private var closed = false
    private var random: SetupRandomDraw? = null
    private var materialOperation: MaterialOperation? = null
    private var at2Reception: At2Reception? = null
    private var compatibility: SetupCompatibility? = null
    private var networkDnsEvidenceVersion = Any()
    private var mediaEvidenceVersion = Any()
    private val services = catalogue.services.associateWith { service ->
        service.profiles.filter {
            service.status == DnsCatalogueStatus.ACTIVE && it.status == DnsCatalogueStatus.ACTIVE
        }.map(service::executableProfile)
    }
    private val activeProfiles = services.values.flatten()
    private val configurationState = MutableStateFlow(configuration())
    val state = configurationState.asStateFlow()

    val networkCandidates: List<ExplicitPlaybackNetwork>
        get() = if (vpn != VpnObservation.NOT_DETECTED) emptyList() else
            observedNetworks.filter { it.link != null }.map { it.target }

    private val selectedNetwork: SetupNetworkEvidence?
        get() {
            if (vpn != VpnObservation.NOT_DETECTED) return null
            return when (val request = confirmed.network) {
                AutomaticPlaybackNetwork -> selectAutomaticPlaybackNetwork(observedNetworks.filter { it.link != null }) { it.isDefault }
                    ?: selectAutomaticPlaybackNetwork(observedNetworks) { it.isDefault }
                is ExplicitPlaybackNetwork -> observedNetworks.singleOrNull { it.target === request }
            }
        }

    val networkAvailability: SetupNetworkAvailability
        get() = when {
            vpn == VpnObservation.DETECTED -> SetupNetworkAvailability.VPN_BLOCKED
            vpn != VpnObservation.NOT_DETECTED -> SetupNetworkAvailability.PENDING
            selectedNetwork?.link != null -> SetupNetworkAvailability.AVAILABLE
            selectedNetwork != null -> SetupNetworkAvailability.PENDING
            confirmed.network == AutomaticPlaybackNetwork && observedNetworks.size > 1 -> SetupNetworkAvailability.AMBIGUOUS
            else -> SetupNetworkAvailability.UNAVAILABLE
        }

    val dnsValidity: PlaybackDnsValidity get() = qualify(confirmed.dns, selectedNetwork)

    fun <T : Any> observeNetworks(
        read: () -> SetupNetworkSnapshot<T>,
        post: (() -> Unit) -> Unit,
        canObservePrivateDns: Boolean,
        observe: (() -> Unit, (T) -> Unit, (T) -> Unit, () -> Unit) -> Closeable,
    ) {
        check(!closed && observation == null)
        val receiver = SetupNetworkObservation(read, post, canObservePrivateDns, ::receiveNetworks)
        observation = receiver
        receiver.start(observe)
    }

    fun confirmNetwork(request: PlaybackNetworkRequest): Boolean {
        check(!closed)
        if (request is ExplicitPlaybackNetwork &&
            (observation?.isSettled != true || request !in networkCandidates)) return false
        if (confirmed.network == request) return true
        invalidateNetworkDnsEvidence()
        confirmed = confirmed.copy(network = request)
        pendingDns = null
        publish()
        return true
    }

    private fun receiveNetworks(vpn: VpnObservation, evidence: List<SetupNetworkEvidence>) {
        if (closed) return
        val previous = selectedNetwork
        val previousAvailability = networkAvailability
        val previousDns = dnsValidity
        this.vpn = vpn
        observedNetworks = evidence
        val candidate = pendingDns
        val current = selectedNetwork
        if (previous?.target !== current?.target || previous?.link != current?.link ||
            previousAvailability != networkAvailability || previousDns != dnsValidity
        ) {
            invalidateNetworkDnsEvidence()
        }
        if (candidate != null && (previous?.target !== current?.target ||
                previous?.link?.privateDns != current?.link?.privateDns ||
                qualify(candidate.profile, previous) != qualify(candidate.profile, current))
        ) pendingDns = null
        publish()
    }

    fun proposeDns(profileId: String): DnsCandidate? {
        check(!closed)
        return activeProfiles.singleOrNull { it.id == profileId }?.let(::DnsCandidate).also { pendingDns = it }
    }

    fun confirmDns(candidate: DnsCandidate): Boolean {
        if (pendingDns !== candidate) return false
        pendingDns = null
        if (observation?.isSettled != true ||
            qualify(candidate.profile, selectedNetwork) != PlaybackDnsValidity.POLICY_COMPATIBLE) return false
        confirmDnsRequest(candidate.profile)
        return true
    }

    fun cancelDns(candidate: DnsCandidate) {
        if (pendingDns === candidate) pendingDns = null
    }

    fun confirmCurrentNetworkDns() {
        check(!closed)
        pendingDns = null
        confirmDnsRequest(CurrentNetworkDns)
    }

    fun confirmOrdinaryDns(serviceId: String): Boolean {
        if (closed) return false
        if ((confirmed.dns as? ResolverProfile)?.resolver == serviceId) return true
        val profile = activeProfiles.singleOrNull { it.id == ordinaryDnsProfileId(serviceId) } ?: return false
        if (observation?.isSettled != true ||
            qualify(profile, selectedNetwork) != PlaybackDnsValidity.POLICY_COMPATIBLE) return false
        pendingDns = null
        confirmDnsRequest(profile)
        return true
    }

    /** Check the current request and applicable evidence while the Setup observation remains owned. */
    fun canReceiveNetworkDns(expected: SetupConfiguration): Boolean =
        !closed && expected.active && expected.networkDnsEvidenceSettled &&
            observation?.isSettled == true && confirmed === expected.networkRequest &&
            networkDnsEvidenceVersion === expected.networkDnsEvidenceVersion &&
            networkAvailability == SetupNetworkAvailability.AVAILABLE && dnsValidity == PlaybackDnsValidity.POLICY_COMPATIBLE

    fun receiveAutomaticNetwork(expected: SetupConfiguration): PlaybackNetworkBinding<Network>? {
        if (expected.networkRequest.network != AutomaticPlaybackNetwork) return null
        return receiveNetworkBinding(expected, Network::class.java)
    }

    /** Receive the actual connection from the same still-current Network and DNS observation. */
    fun <T : Any> receiveNetworkBinding(expected: SetupConfiguration, connectionType: Class<T>): PlaybackNetworkBinding<T>? {
        if (!canReceiveNetworkDns(expected)) return null
        val selected = selectedNetwork ?: return null
        val connection = observation?.connection(selected.target) ?: return null
        if (!connectionType.isInstance(connection)) return null
        return PlaybackNetworkBinding(
            checkNotNull(connectionType.cast(connection)), selected.link ?: return null, confirmed.dns,
            explicitlySelected = confirmed.network is ExplicitPlaybackNetwork,
        )
    }

    fun confirmNetworkBinding(expected: SetupConfiguration): PlaybackNetworkBinding<Network>? {
        observation?.revalidate()
        return receiveNetworkBinding(expected, Network::class.java)
    }

    fun receivePreparedMaterial(expected: SetupConfiguration): SetupMaterialEvidence? {
        if (state.value !== expected || !canReceiveNetworkDns(expected) || materialOperation != null) return null
        val identity = material?.identity ?: return null
        return materialEvidence.takeIf { hasApplicableMaterialEvidence(identity) }
    }

    fun receiveExactSelection(expected: SetupConfiguration, policy: PlaybackMediaPolicy? = null): ExactMediaSelection? {
        val evidence = receivePreparedMaterial(expected) ?: return null
        val audio = policy?.audio ?: expected.audioRequest ?: return null
        val video = policy?.video ?: expected.videoRequest ?: return null
        return compatibility?.exactSelection(evidence, video, audio)
    }

    fun initialRandom(
        programmes: ProgrammeCatalogue,
        elapsedMs: () -> Long,
        source: Random = Random.Default,
        acceptedAt: Long = elapsedMs(),
    ): SetupRandomDraw? {
        check(!closed)
        if (initialised) return null
        initialised = true
        return beginRandom(programmes, null, elapsedMs, source, acceptedAt)
    }

    /** The current material lock takes precedence over a caller-supplied exclusion. */
    fun explicitRandom(
        programmes: ProgrammeCatalogue,
        excludedProgramme: String?,
        elapsedMs: () -> Long,
        source: Random = Random.Default,
        acceptedAt: Long = elapsedMs(),
    ): SetupRandomDraw {
        check(!closed)
        return beginRandom(programmes, excludedProgramme, elapsedMs, source, acceptedAt)
    }

    fun cancelRandom() {
        if (materialOperation?.draw != null) cancelMaterialOperation()
        val old = random
        random = null
        old?.cancel()
    }

    fun beginMaterialOperation(job: Job, draw: SetupRandomDraw?): MaterialOperation {
        check(!closed && (draw == null || random === draw))
        cancelMaterialOperation()
        return MaterialOperation(job, draw).also { materialOperation = it }
    }

    fun isCurrent(operation: MaterialOperation): Boolean =
        !closed && materialOperation === operation && operation.job.isActive && (operation.draw?.remainingMs() ?: 1) > 0

    fun endMaterialOperation(operation: MaterialOperation) {
        if (materialOperation !== operation) return
        materialOperation = null
        cancelAt2Reception()
        if (random === operation.draw) random = null
        operation.clearCandidate()
        operation.draw?.finish()
    }

    fun cancelMaterialOperation() {
        val operation = materialOperation ?: return
        endMaterialOperation(operation)
        operation.draw?.cancel()
        operation.job.cancel()
    }

    fun invalidateMaterial(operation: MaterialOperation, identity: SetupMaterialIdentity, reason: SetupMaterialValidity) {
        if (isCurrent(operation)) invalidateLockedMaterial(identity, reason)
    }

    fun receiveUnavailableMaterial(identity: SetupMaterialIdentity) {
        if (!closed) invalidateLockedMaterial(identity, SetupMaterialValidity.CATALOGUE_UNAVAILABLE)
    }

    /** Preparation applicability within the current Setup lifetime. */
    fun hasApplicableMaterialEvidence(identity: SetupMaterialIdentity): Boolean =
        material?.identity == identity && materialValidity == SetupMaterialValidity.PREPARED && materialEvidence != null

    private fun invalidateLockedMaterial(identity: SetupMaterialIdentity, reason: SetupMaterialValidity) {
        if (material?.identity != identity) return
        cancelAt2Reception()
        clearCompatibility()
        if (reason == SetupMaterialValidity.CATALOGUE_UNAVAILABLE ||
            reason == SetupMaterialValidity.RUNTIME_ASSET_UNAVAILABLE || reason == SetupMaterialValidity.BLOCKING_DECLARATION
        ) materialEvidence = null
        materialValidity = reason
        publish()
    }

    fun beginCandidate(operation: MaterialOperation, candidate: SetupPreviewCandidate): Boolean {
        if (!isCurrent(operation) || operation.draw?.owns(candidate) == false) return false
        operation.select(candidate)
        val currentMaster = materialEvidence?.master
        if (currentMaster != null && currentMaster != candidate.masters.first()) {
            invalidateMaterial(operation, candidate.identity, SetupMaterialValidity.ADDRESS_CHANGED)
        }
        return true
    }

    /** Publish the lock and affected requests in the same owner turn as the evidence. */
    fun commitMaterial(
        operation: MaterialOperation,
        candidate: SetupPreviewCandidate,
        evidence: SetupMaterialEvidence,
    ): SetupMaterialOutcome {
        if (!isCurrent(operation) || operation.candidate !== candidate || operation.draw?.owns(candidate) == false ||
            evidence.master != candidate.masters.first()
        ) {
            return SetupMaterialOutcome.CANCELLED
        }
        val identity = candidate.identity
        val manifest = evidence.declarations
        if (manifest.declaresSessionEncryption) {
            invalidateMaterial(operation, identity, SetupMaterialValidity.BLOCKING_DECLARATION)
            return SetupMaterialOutcome.BLOCKING_DECLARATION
        }
        if (appleAsset(manifest.effectiveUri) == null ||
            manifest.variants.none { it.uri.effectiveUri != null && it.bandwidth.value != null && it.declaresVideo() }
        ) {
            invalidateMaterial(operation, identity, SetupMaterialValidity.INSUFFICIENT_DECLARATIONS)
            return SetupMaterialOutcome.INSUFFICIENT
        }
        if (!isCurrent(operation)) return SetupMaterialOutcome.CANCELLED
        val previous = materialEvidence
        val sameInput = material?.identity == identity && previous?.original == evidence.original &&
            previous.declarations.effectiveUri == manifest.effectiveUri &&
            previous.declarations.logicalVideos.map { it.identity } == manifest.logicalVideos.map { it.identity } &&
            previous.declarations.logicalAudio.map { it.identity } == manifest.logicalAudio.map { it.identity }
        if (!sameInput || compatibility?.hasTechnicalEvidence == true) clearCompatibility() else mediaEvidenceVersion = Any()
        materialEvidence = evidence
        materialValidity = SetupMaterialValidity.PREPARED
        if (material?.identity != identity) material = SetupConfirmedMaterial(identity)
        publish()
        return SetupMaterialOutcome.COMMITTED
    }

    fun needsCompatibility() = compatibility?.current != true

    fun canAssessMedia(expected: SetupConfiguration, request: SetupMediaRequest?): Boolean {
        observation?.settlePending()
        val current = state.value
        return current.canRecheckMedia && expected.canRecheckMedia && current.material === expected.material &&
            current.networkRequest === expected.networkRequest &&
            current.networkDnsEvidenceVersion === expected.networkDnsEvidenceVersion &&
            current.mediaEvidenceVersion === expected.mediaEvidenceVersion &&
            current.videoRequest == expected.videoRequest && current.audioRequest == expected.audioRequest &&
            materialOperation == null &&
            (request == null || current.mediaOptions.contains(request))
    }

    fun beginAt2Reception(
        operation: MaterialOperation, evidence: SetupMaterialEvidence, work: Job, request: SetupMediaRequest?,
    ): At2Reception? {
        observation?.settlePending()
        val lock = material ?: return null
        if (!isCurrent(operation) || materialEvidence !== evidence || at2Reception != null ||
            !state.value.canRecheckMedia
        ) return null
        return At2Reception(operation, lock, evidence, work, request).also { at2Reception = it }
    }

    fun receiveCompatibility(reception: At2Reception, result: SetupCompatibility): Boolean {
        observation?.settlePending()
        if (at2Reception !== reception || !isCurrent(reception.operation) || material !== reception.material ||
            materialEvidence !== reception.evidence || !state.value.canRecheckMedia
        ) return false
        at2Reception = null
        val lock = reception.material
        val request = reception.request
        val received = result.takeIf { it.current } ?: SetupCompatibility.Insufficient
        if (request == null && lock.audio == null) {
            val initial = received.initialAudio()
            if (initial is At2Initialisation.ExactRequest &&
                reception.evidence.declarations.logicalAudio.none { it.identity === initial.identity }
            ) return false
            lock.receiveAt2(initial)
        }
        compatibility = received
        mediaEvidenceVersion = Any()
        val accepted = request == null || received.options(lock.video, lock.audio).contains(request)
        if (accepted && request != null) lock.confirm(request)
        lock.updateCaptions(received.options(lock.video, lock.audio))
        publish()
        return accepted
    }

    private fun clearCompatibility() {
        compatibility = null
        mediaEvidenceVersion = Any()
    }

    private fun cancelAt2Reception() {
        val obsolete = at2Reception
        at2Reception = null
        obsolete?.work?.cancel()
    }

    fun close() {
        closed = true
        observedNetworks = emptyList()
        vpn = VpnObservation.UNAVAILABLE
        pendingDns = null
        cancelMaterialOperation()
        cancelRandom()
        material = null
        materialEvidence = null
        clearCompatibility()
        materialValidity = SetupMaterialValidity.UNRESOLVED
        confirmed = SetupNetworkRequest()
        val subscription = observation
        observation = null
        subscription?.close()
        publish()
    }

    private fun beginRandom(programmes: ProgrammeCatalogue, excluded: String?, elapsedMs: () -> Long,
        source: Random, acceptedAt: Long): SetupRandomDraw {
        cancelRandom()
        return SetupRandomDraw(programmes, material?.identity?.programmeId ?: excluded, elapsedMs, source, acceptedAt)
            .also { random = it }
    }

    private fun confirmDnsRequest(selection: DnsSelection) {
        if (confirmed.dns == selection) return
        invalidateNetworkDnsEvidence()
        confirmed = confirmed.copy(dns = selection)
        publish()
    }

    private fun invalidateNetworkDnsEvidence() {
        networkDnsEvidenceVersion = Any()
        cancelAt2Reception()
        clearCompatibility()
    }

    private fun configuration(): SetupConfiguration {
        val selected = selectedNetwork
        return SetupConfiguration(
            !closed, confirmed, networkCandidates, networkAvailability, dnsValidity, networkDnsEvidenceVersion,
            observation?.isSettled == true, material?.lock, materialValidity,
            material?.identity?.let(::hasApplicableMaterialEvidence) == true,
            material?.at2Initialisation,
            observedNetworks.groupBy { it.target.transport }.map { (transport, connections) ->
                val single = connections.singleOrNull()
                val availability = when {
                    vpn == VpnObservation.DETECTED -> SetupNetworkAvailability.VPN_BLOCKED
                    vpn != VpnObservation.NOT_DETECTED -> SetupNetworkAvailability.PENDING
                    single == null -> SetupNetworkAvailability.AMBIGUOUS
                    single.link == null -> SetupNetworkAvailability.PENDING
                    else -> SetupNetworkAvailability.AVAILABLE
                }
                SetupNetworkOption(transport, availability,
                    single?.target?.takeIf { availability == SetupNetworkAvailability.AVAILABLE })
            },
            services.map { (service, profiles) ->
                SetupDnsServiceOption(service.id, service.name, service.simplifiedChineseName, service.status,
                    profiles.map { SetupDnsProfileOption(it.id, it.protocol, it.family, qualify(it, selected)) })
            },
            material?.video, material?.audio, material?.videoCaption, material?.audioCaption,
            material?.let { compatibility?.options(it.video, it.audio) } ?: SetupMediaOptions(),
            mediaEvidenceVersion, compatibility != null,
        )
    }

    private fun publish() {
        configurationState.value = configuration()
    }

    private fun qualify(selection: DnsSelection, observed: SetupNetworkEvidence?): PlaybackDnsValidity =
        playbackDnsValidity(observed?.link, selection, observed?.canObservePrivateDns == true)

    companion object {
        /** Open once on the Main Looper for the caller-owned logical Setup lifetime. */
        fun open(catalogue: DnsCatalogue, networks: AndroidNetworks): PlaybackSetup =
            PlaybackSetup(catalogue).also { it.observeAndroidNetworks(networks) }
    }
}
