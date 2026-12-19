package io.github.aud_sin.presto.tv.playback.setup

import android.content.Context
import android.net.Network
import android.os.SystemClock
import android.util.Log
import io.github.aud_sin.presto.tv.BuildConfig
import io.github.aud_sin.presto.tv.PUBLIC_PREVIEW_TIMEOUT_MS
import io.github.aud_sin.presto.tv.measurement.DiscoveryFailure
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.SocketEvidence
import io.github.aud_sin.presto.tv.measurement.Transfer
import io.github.aud_sin.presto.tv.measurement.PreviewAvailability
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueRepository
import io.github.aud_sin.presto.tv.measurement.PreviewRefreshResult
import io.github.aud_sin.presto.tv.measurement.PreviewRefreshStatus
import io.github.aud_sin.presto.tv.measurement.PublicRequestFailure
import io.github.aud_sin.presto.tv.measurement.parseHlsManifest
import io.github.aud_sin.presto.tv.measurement.readPublicMetadata
import io.github.aud_sin.presto.tv.measurement.retryDeadline
import io.github.aud_sin.presto.tv.measurement.stableId
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.StopKind
import io.github.aud_sin.presto.tv.playback.PlaybackDns
import io.github.aud_sin.presto.tv.playback.PlaybackHttpSession
import io.github.aud_sin.presto.tv.playback.PlaybackNetworkBinding
import io.github.aud_sin.presto.tv.playback.readPlaybackPreparation
import io.github.aud_sin.presto.tv.publicPreviewExchange
import java.time.Instant
import java.time.Duration
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl

internal enum class SetupMaterialOutcome {
    COMMITTED, REUSED, EXHAUSTED, INSUFFICIENT, BLOCKING_DECLARATION, FAILED,
    CANCELLED, DEADLINE, ACCESS_DENIED, AUTHENTICATION, RATE_LIMITED, GLOBAL_FAILURE,
}

internal data class SetupMasterFreshness(val untilUtc: Instant, val untilElapsedMs: Long) {
    fun current(time: Instant, elapsedMs: Long) = time < untilUtc && elapsedMs < untilElapsedMs
}

/** Business entry points for a logical Setup lifetime. The owner serialises calls with PlaybackSetup. */
internal class SetupMaterialPreparation(
    private val setup: PlaybackSetup,
    internal val catalogue: PreviewCatalogueRepository,
    private val exchange: (HttpTask, ProbeControl, Int) -> HttpReply = ::publicPreviewExchange,
    private val elapsedMs: () -> Long = ::setupElapsedMs,
    private val source: Random = Random.Default,
    private val now: () -> Instant = Instant::now,
    private val at2Assessment: At2CapabilityAssessment? = null,
    private val metadataTimeoutMs: Int = PUBLIC_PREVIEW_TIMEOUT_MS,
    private val technicalExchange: ((PlaybackNetworkBinding<Network>) -> SetupTechnicalRead)? = null,
    private val freshnessElapsedMs: () -> Long = elapsedMs,
    private val prepared: PlaybackPreparationCache? = null,
    private val defaultRoute: () -> Any? = { null },
) {
    private val retryAfter = mutableMapOf<String, Instant>()

    val programmes get() = catalogue.programmes
    val hasCompatibilityAssessment get() = at2Assessment != null

    fun local(programmeId: String) = catalogue.local(programmeId)

    suspend fun refreshLocal(programmeId: String, preserveOtherDemand: Boolean) = withContext(Dispatchers.IO) {
        catalogue.refresh(programmeId, preserveOtherDemand = preserveOtherDemand || prepared != null,
            demandOwner = coroutineContext[SetupWork]?.operation, route = defaultRoute()).catalogue
    }

    suspend fun initialise(acceptedAt: Long = elapsedMs()): SetupMaterialOutcome? =
        setup.initialRandom(catalogue.programmes, elapsedMs, source, acceptedAt)?.let { draw ->
            operate(draw) { runRandom(it, draw) }
        }

    suspend fun random(acceptedAt: Long = elapsedMs()): SetupMaterialOutcome {
        val draw = setup.explicitRandom(catalogue.programmes, null, elapsedMs, source, acceptedAt)
        return operate(draw) { runRandom(it, draw) }
    }

    suspend fun confirmPreview(identity: SetupMaterialIdentity, refresh: Boolean = false): SetupMaterialOutcome =
        operate(null) { operation ->
            if (!catalogue.programmes.isActive(identity.programmeId) || stableId(identity.previewId) == null ||
                identity.programmeId == identity.previewId
            ) return@operate SetupMaterialOutcome.INSUFFICIENT

            val localRow = local(identity.programmeId).previews.singleOrNull { it.metadata.id == identity.previewId }
            if (localRow?.availability == PreviewAvailability.UNAVAILABLE) {
                setup.invalidateMaterial(operation, identity, SetupMaterialValidity.CATALOGUE_UNAVAILABLE)
            }
            if (!refresh && setup.hasApplicableMaterialEvidence(identity) &&
                (prepared == null || setup.materialEvidence?.let(prepared::fresh) == true)) {
                prepareCompatibility(operation)
                return@operate SetupMaterialOutcome.REUSED
            }

            val discovery = discover(operation, identity.programmeId, refresh = refresh)
            discovery.failure()?.let { return@operate it }
            val row = discovery.catalogue.previews.singleOrNull { it.metadata.id == identity.previewId }
            val candidate = row?.let { SetupPreviewCandidate.receive(identity.programmeId, discovery, it) }
            if (candidate == null) {
                if (discovery.status == PreviewRefreshStatus.COMPLETE && discovery.catalogue.programmeId == identity.programmeId) {
                    val reason = if (row?.availability == PreviewAvailability.AVAILABLE) {
                        SetupMaterialValidity.RUNTIME_ASSET_UNAVAILABLE
                    } else SetupMaterialValidity.CATALOGUE_UNAVAILABLE
                    setup.invalidateMaterial(operation, identity, reason)
                }
                return@operate SetupMaterialOutcome.INSUFFICIENT
            }
            prepare(operation, candidate, refresh)
        }

    private suspend fun runRandom(operation: PlaybackSetup.MaterialOperation, draw: SetupRandomDraw): SetupMaterialOutcome {
        while (true) {
            val programme = draw.nextProgramme() ?: break
            val result = discover(operation, programme.programme.id)
            val failure = result.failure()
            if (failure != null && failure != SetupMaterialOutcome.FAILED) return failure
            if (!draw.receiveCatalogue(programme, result)) return SetupMaterialOutcome.FAILED
            while (true) {
                val preview = draw.nextPreview() ?: break
                val outcome = prepare(operation, preview)
                if (outcome !in candidateFailures) return outcome
                operation.clearCandidate()
                draw.discardPreview(preview)
            }
        }
        return if (draw.control.stopped?.kind == StopKind.DEADLINE) SetupMaterialOutcome.DEADLINE
            else SetupMaterialOutcome.EXHAUSTED
    }

    private suspend fun discover(operation: PlaybackSetup.MaterialOperation, programmeId: String, refresh: Boolean = false) =
        withinDeadline(operation) {
            // A cancelled waiter releases only its own demand. The shared repository owns the refresh.
            withContext(Dispatchers.IO) {
                catalogue.refresh(programmeId, explicit = prepared == null || refresh, runtimeAssets = prepared != null,
                    preserveOtherDemand = prepared != null, demandOwner = coroutineContext[SetupWork]?.operation, route = defaultRoute())
            }
        }

    private suspend fun prepare(
        operation: PlaybackSetup.MaterialOperation, candidate: SetupPreviewCandidate, refresh: Boolean = false,
    ): SetupMaterialOutcome {
        val identity = candidate.identity
        val master = candidate.masters.first()
        ensureCurrent(operation)
        if (!isAvailable(identity)) {
            setup.invalidateMaterial(operation, identity, SetupMaterialValidity.CATALOGUE_UNAVAILABLE)
            return SetupMaterialOutcome.INSUFFICIENT
        }
        if (!setup.beginCandidate(operation, candidate)) return SetupMaterialOutcome.CANCELLED
        if (prepared != null) {
            val evidence = try {
                withinDeadline(operation) {
                    prepared.master(master, setup.materialEvidence?.takeIf { setup.material?.identity == identity }?.declarations,
                        refresh) { task ->
                        val remaining = operation.draw?.remainingMs() ?: metadataTimeoutMs.toLong()
                        receive(task, minOf(remaining, metadataTimeoutMs.toLong()).toInt())
                    }
                }
            } catch (error: DiscoveryFailure) {
                ensureCurrent(operation)
                val outcome = error.requestFailure.toSetupOutcome(SetupMaterialOutcome.INSUFFICIENT)
                if (outcome in candidateFailures) setup.invalidateMaterial(operation, identity, SetupMaterialValidity.MANIFEST_UNAVAILABLE)
                return outcome
            }
            return commit(operation, candidate, evidence)
        }
        var host = master.host
        var freshness: SetupMasterFreshness? = null
        val (text, effectiveUri) = try {
            withinDeadline(operation) {
                readPublicMetadata(master, "master_playlist") { task ->
                    ensureCurrent(operation)
                    host = task.url.host
                    val time = now()
                    retryAfter.values.removeAll { it <= time }
                    if (host in retryAfter) throw DiscoveryFailure("The media service requested a delay.",
                        requestFailure = PublicRequestFailure.RATE_LIMITED)
                    val remaining = operation.draw?.remainingMs() ?: metadataTimeoutMs.toLong()
                    ensureCurrent(operation)
                    receive(task, minOf(remaining, metadataTimeoutMs.toLong()).toInt()).also { reply ->
                        freshness = reply.freshUntilUtc?.let { until ->
                            val remainingMs = Duration.between(now(), until).toMillis()
                            SetupMasterFreshness(until, freshnessElapsedMs() + remainingMs)
                        }
                    }
                }
            }
        } catch (error: DiscoveryFailure) {
            ensureCurrent(operation)
            retryDeadline(error.retryAfter, now())?.let { retryAfter[host] = it }
            val outcome = error.requestFailure.toSetupOutcome(SetupMaterialOutcome.INSUFFICIENT)
            if (outcome in candidateFailures) {
                setup.invalidateMaterial(operation, identity, SetupMaterialValidity.MANIFEST_UNAVAILABLE)
            }
            return outcome
        }

        ensureCurrent(operation)
        val previous = setup.materialEvidence?.takeIf { setup.material?.identity == identity }
        val manifest = try {
            if (previous?.original == text && previous.declarations.effectiveUri == effectiveUri) {
                previous.declarations
            } else parseHlsManifest(text, effectiveUri, previous?.declarations)
        } catch (_: DiscoveryFailure) {
            ensureCurrent(operation)
            setup.invalidateMaterial(operation, identity, SetupMaterialValidity.INSUFFICIENT_DECLARATIONS)
            return SetupMaterialOutcome.INSUFFICIENT
        }
        return commit(operation, candidate, SetupMaterialEvidence(master, manifest, text, freshness))
    }

    private suspend fun commit(operation: PlaybackSetup.MaterialOperation, candidate: SetupPreviewCandidate,
        evidence: SetupMaterialEvidence): SetupMaterialOutcome {
        ensureCurrent(operation)
        if (!isAvailable(candidate.identity)) {
            setup.invalidateMaterial(operation, candidate.identity, SetupMaterialValidity.CATALOGUE_UNAVAILABLE)
            return SetupMaterialOutcome.INSUFFICIENT
        }
        val outcome = setup.commitMaterial(operation, candidate, evidence)
        if (outcome == SetupMaterialOutcome.COMMITTED) prepareCompatibility(operation)
        if (outcome != SetupMaterialOutcome.COMMITTED) ensureCurrent(operation)
        return outcome
    }

    private suspend fun prepareCompatibility(operation: PlaybackSetup.MaterialOperation) {
        val assessment = at2Assessment ?: return
        val evidence = setup.materialEvidence ?: return
        if (setup.needsCompatibility()) receiveCompatibility(operation, evidence, assessment)
    }

    suspend fun configureMedia(expected: SetupConfiguration, request: SetupMediaRequest?, automatic: Boolean = false): Boolean = coroutineScope {
        val assessment = at2Assessment ?: return@coroutineScope false
        if (automatic && !setup.needsCompatibility()) return@coroutineScope false
        if (!setup.canAssessMedia(expected, request)) return@coroutineScope false
        if (request != null && (request == expected.videoRequest || request == expected.audioRequest)) return@coroutineScope true
        val evidence = setup.materialEvidence ?: return@coroutineScope false
        val operation = setup.beginMaterialOperation(coroutineContext.job, null)
        try {
            receiveCompatibility(operation, evidence, assessment, request)
        } finally {
            setup.endMaterialOperation(operation)
        }
    }

    private suspend fun receiveCompatibility(
        operation: PlaybackSetup.MaterialOperation,
        evidence: SetupMaterialEvidence,
        assessment: At2CapabilityAssessment,
        request: SetupMediaRequest? = null,
    ): Boolean = coroutineScope {
        val owner = coroutineContext[SetupWork]
        val work = async(start = CoroutineStart.LAZY) {
            val remaining = operation.draw?.remainingMs() ?: PUBLIC_PREVIEW_TIMEOUT_MS.toLong()
            withTimeoutOrNull(minOf(remaining, PUBLIC_PREVIEW_TIMEOUT_MS.toLong())) {
                owner?.assessmentExit = AssessmentExit.RUNNING
                try {
                    assessPlaybackCompatibility(evidence.original, evidence.declarations, assessment)
                } finally {
                    owner?.assessmentExit = AssessmentExit.EXITED
                }
            } ?: SetupCompatibility.Insufficient
        }
        owner?.assessmentJob = work
        val reception = setup.beginAt2Reception(operation, evidence, work, request)
        if (reception == null) {
            work.cancel()
            return@coroutineScope false
        }
        try {
            setup.receiveCompatibility(reception, work.await())
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            false
        }
    }

    /** Reconfirm only the Master and the technical resources the exact request actually uses. */
    suspend fun reconfirmMaterial(expected: SetupConfiguration, exact: ExactMediaSelection,
        binding: PlaybackNetworkBinding<Network>): Boolean = reconfirmMaterial(expected, exact.material, binding, exact)

    suspend fun reconfirmMaterial(expected: SetupConfiguration, evidence: SetupMaterialEvidence,
        binding: PlaybackNetworkBinding<Network>, exact: ExactMediaSelection? = null): Boolean {
        val technical = exact?.technical.orEmpty()
        fun current() = setup.receivePreparedMaterial(expected) === evidence && exact?.isCurrent() != false
        fun masterFresh() = prepared?.fresh(evidence) ?: (evidence.freshness?.current(now(), freshnessElapsedMs()) == true)
        if (!current()) return false
        if (BuildConfig.DEBUG) Log.i("PrestoFormal", "setupMasterHttpFreshness=${masterFresh()}")
        if (masterFresh() && technical.isEmpty()) return true
        val reader = technicalExchange?.invoke(binding) ?: return false
        val cleanup = currentCoroutineContext()[SetupWork]?.cleanup
        cleanup?.pending()
        val retired: Boolean
        val current = try {
            withTimeoutOrNull(metadataTimeoutMs.toLong()) {
                suspend fun verified(task: HttpTask, bytes: ByteArray): Boolean {
                    if (!current()) return false
                    val reply = readTechnical(reader, task, metadataTimeoutMs)
                    return reply.transfer.outcome == Outcome.COMPLETE && reply.transfer.tlsVerified &&
                        reply.body.contentEquals(bytes)
                }
                val monitored = !masterFresh()
                if (monitored) {
                    val master = try {
                        readPublicMetadata(evidence.master, "master_playlist") { task ->
                            if (!current()) throw DiscoveryFailure("The confirmed material changed.")
                            readTechnical(reader, task, metadataTimeoutMs)
                        }
                    } catch (_: DiscoveryFailure) {
                        return@withTimeoutOrNull false
                    }
                    if (master.first != evidence.original || master.second != evidence.declarations.effectiveUri) {
                        return@withTimeoutOrNull false
                    }
                }
                technical.all { audio ->
                        audio.material === evidence &&
                            verified(HttpTask(audio.playlist, SETUP_AUDIO_PLAYLIST, SETUP_AUDIO_PLAYLIST_CAP,
                                keepBody = true), audio.playlistBytes) &&
                            audio.maps.all { map ->
                                verified(HttpTask(map.url, SETUP_AUDIO_MAP, SETUP_AUDIO_MAP_CAP, span = map.span,
                                    keepBody = true), map.bytes)
                            }
                    } && current() && (monitored || masterFresh())
            } == true
        } finally {
            retired = reader.retire()
            if (retired) cleanup?.release {}
            else cleanup?.notConfirmable()
        }
        return retired && current
    }

    private suspend fun readTechnical(reader: SetupTechnicalRead, task: HttpTask, timeoutMs: Int): HttpReply {
        val time = now()
        retryAfter.values.removeAll { it <= time }
        if (task.url.host in retryAfter) return HttpReply(Transfer(task.url.host, Outcome.INTERRUPTED,
            detail = "The media service requested a delay.", route = SocketEvidence("setup_bound_client")))
        return coroutineScope { ownedPreparationExchange { control -> reader.read(task, control, timeoutMs) } }.also {
            retryDeadline(it.retryAfter, now())?.let { retryAfter[task.url.host] = it }
        }
    }

    private fun isAvailable(identity: SetupMaterialIdentity) = local(identity.programmeId).previews.any {
        it.metadata.id == identity.previewId && it.metadata.programmeId == identity.programmeId &&
            it.availability == PreviewAvailability.AVAILABLE
    }

    private suspend fun receive(task: HttpTask, timeoutMs: Int): HttpReply =
        ownedPreparationExchange { control -> exchange(task, control, timeoutMs) }

    private suspend fun <T : Any> withinDeadline(operation: PlaybackSetup.MaterialOperation, block: suspend () -> T): T {
        ensureCurrent(operation)
        val draw = operation.draw
        val result = if (draw == null) block() else withTimeoutOrNull(draw.remainingMs()) { block() }
        if (result == null) draw?.expire()
        ensureCurrent(operation)
        return checkNotNull(result)
    }

    private suspend fun ensureCurrent(operation: PlaybackSetup.MaterialOperation) {
        currentCoroutineContext().ensureActive()
        if (!setup.isCurrent(operation)) throw CancellationException("The Setup material operation is obsolete.")
    }

    private suspend fun operate(
        draw: SetupRandomDraw?, block: suspend (PlaybackSetup.MaterialOperation) -> SetupMaterialOutcome,
    ): SetupMaterialOutcome = try {
        coroutineScope {
            val operation = setup.beginMaterialOperation(coroutineContext.job, draw)
            try {
                ensureCurrent(operation)
                block(operation)
            } finally {
                setup.endMaterialOperation(operation)
            }
        }
    } catch (_: CancellationException) {
        currentCoroutineContext().ensureActive()
        if (draw?.control?.stopped?.kind == StopKind.DEADLINE) SetupMaterialOutcome.DEADLINE else SetupMaterialOutcome.CANCELLED
    }

    companion object {
        private val candidateFailures = setOf(SetupMaterialOutcome.FAILED, SetupMaterialOutcome.INSUFFICIENT,
            SetupMaterialOutcome.BLOCKING_DECLARATION)
    }
}

internal suspend fun ownedPreparationExchange(read: (ProbeControl) -> HttpReply): HttpReply =
    suspendCancellableCoroutine { continuation ->
        val control = continuation.context[SetupWork]?.operation?.let(::ProbeControl) ?: ProbeControl()
        continuation.invokeOnCancellation { control.stop("The Setup material request was cancelled.") }
        CoroutineScope(continuation.context).launch(Dispatchers.IO) {
            if (continuation.isActive) continuation.resumeWith(runCatching { read(control) })
        }
    }

/** Setup owns this bound client. It has no media source, native Meter or Session evidence. */
internal class SetupTechnicalRead(binding: PlaybackNetworkBinding<Network>) : java.io.Closeable {
    private val executor = Dispatchers.IO.asExecutor()
    private val dns: PlaybackDns = PlaybackDns(binding.network, binding.link, binding.dns, executor,
        { checkActive() }, { http })
    private val http: PlaybackHttpSession = PlaybackHttpSession(binding.network::bindSocket, dns::lookup, SystemClock::elapsedRealtime, executor,
        validLocal = { address -> binding.link.addresses.any { it.address == address } }, publicPreview = true)

    private fun checkActive() = http.checkActive()

    fun read(task: HttpTask, control: ProbeControl, timeoutMs: Int): HttpReply =
        readPlaybackPreparation(task, control, timeoutMs, SystemClock::elapsedRealtime, executor, { null }) { request ->
            http.newCall(request, mayContainMedia = false, followRedirects = false)
        }.reply.also { if (BuildConfig.DEBUG) logSetupRead(task, it) }

    override fun close() {
        try {
            http.close()
        } finally {
            dns.close()
        }
    }

    suspend fun retire(): Boolean = withContext(NonCancellable) {
        close()
        dns.awaitRetirement()
        http.awaitRetirement()
    }
}

private fun logSetupRead(task: HttpTask, reply: HttpReply) {
    Log.i("PrestoFormal", "setupRole=${task.kind} host=${reply.transfer.hostname} " +
        "status=${reply.transfer.status} outcome=${reply.transfer.outcome} applicationBodyBytes=${reply.transfer.bytes}")
}

internal fun setupElapsedMs(): Long = System.nanoTime() / 1_000_000

private fun PreviewRefreshResult.failure(): SetupMaterialOutcome? = when (status) {
    PreviewRefreshStatus.COMPLETE, PreviewRefreshStatus.PARTIAL -> null
    PreviewRefreshStatus.CANCELLED -> SetupMaterialOutcome.CANCELLED
    PreviewRefreshStatus.RATE_LIMITED -> SetupMaterialOutcome.RATE_LIMITED
    PreviewRefreshStatus.FAILED -> requestFailure.toSetupOutcome(SetupMaterialOutcome.GLOBAL_FAILURE)
    PreviewRefreshStatus.STORAGE_FAILED -> SetupMaterialOutcome.GLOBAL_FAILURE
    PreviewRefreshStatus.FRESH_LOCAL, PreviewRefreshStatus.COOLDOWN -> SetupMaterialOutcome.INSUFFICIENT
}

private fun PublicRequestFailure?.toSetupOutcome(unknown: SetupMaterialOutcome) = when (this) {
    PublicRequestFailure.ACCESS_DENIED -> SetupMaterialOutcome.ACCESS_DENIED
    PublicRequestFailure.AUTHENTICATION -> SetupMaterialOutcome.AUTHENTICATION
    PublicRequestFailure.RATE_LIMITED -> SetupMaterialOutcome.RATE_LIMITED
    PublicRequestFailure.GLOBAL -> SetupMaterialOutcome.GLOBAL_FAILURE
    PublicRequestFailure.CANDIDATE -> SetupMaterialOutcome.FAILED
    null -> unknown
}
