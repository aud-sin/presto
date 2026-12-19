package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.network.DefaultDnsOwner
import io.github.aud_sin.presto.tv.network.ProbeControl
import java.io.Closeable
import java.io.IOException
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONException

internal interface PreviewCatalogueStorage {
    fun read(): String?
    /** A failed stage leaves no staged data unless it reports an unconfirmed settlement. */
    fun stage(text: String): PendingPreviewCatalogueWrite
}

internal class PreviewCatalogueSettlementFailure : IOException("Catalogue staging cleanup could not be confirmed.")

internal interface PendingPreviewCatalogueWrite : Closeable {
    fun commit()
}

internal enum class PreviewRefreshStatus {
    COMPLETE, PARTIAL, FAILED, STORAGE_FAILED, CANCELLED, FRESH_LOCAL, COOLDOWN, RATE_LIMITED,
}

internal class PreviewRefreshResult(
    val status: PreviewRefreshStatus,
    val catalogue: PreviewCatalogueView,
    val assets: Map<String, PreviewMediaAssets> = emptyMap(),
    val retryAt: Instant? = null,
    val requestFailure: PublicRequestFailure? = null,
    val route: Any? = null,
)

internal enum class PreviewSettlement { NONE, PENDING, SETTLED, NOT_CONFIRMABLE }

internal data class PreviewRefreshWork(
    val operation: DefaultDnsOwner,
    val acceptingDemand: Boolean,
    val running: Boolean,
    val cancellationRequested: Boolean,
    val demand: Map<DefaultDnsOwner?, Int>,
    val settlement: PreviewSettlement,
)

internal data class PreviewCatalogueCessation(
    val outstanding: List<PreviewRefreshWork> = emptyList(),
    val unconfirmedSettlement: DefaultDnsOwner? = null,
)

/** One instance per app process and US discovery context. The supplied scope runs blocking work off the UI thread. */
internal class PreviewCatalogueRepository(
    val programmes: ProgrammeCatalogue,
    private val bundled: BundledPreviewCatalogue,
    private val storage: PreviewCatalogueStorage,
    private val discovery: PublicPreviewDiscovery,
    private val scope: CoroutineScope,
    private val now: () -> Instant = Instant::now,
) {
    private val lock = Any()
    private val requestGate = Mutex()
    @Volatile private var state = readState()
    private val active = mutableMapOf<String, Refresh>()
    private val runtime = mutableMapOf<String, Pair<Instant, PreviewRefreshResult>>()
    private val outstanding = mutableSetOf<Refresh>()
    private var unconfirmedSettlement: DefaultDnsOwner? = null
    val resourceIdentity = Any()
    @Volatile var cessation = PreviewCatalogueCessation()
        private set
    private val cooldowns = mutableMapOf<String, Instant>()
    private var rateLimit: Instant? = null

    fun local(programmeId: String): PreviewCatalogueView {
        val programme = requireNotNull(programmes.find(programmeId)) { "Unknown Programme." }
        return state.view(bundled, programmeId, programme.poster)
    }

    /**
     * Explicit retries bypass the metadata TTL and ordinary cooldown. Playback asset demand
     * may join a refresh or reuse its explicitly fresh, process-local response.
     */
    suspend fun refresh(
        programmeId: String,
        explicit: Boolean = false,
        preserveOtherDemand: Boolean = false,
        demandOwner: DefaultDnsOwner? = null,
        runtimeAssets: Boolean = false,
        route: Any? = null,
    ): PreviewRefreshResult {
        val programme = requireNotNull(programmes.find(programmeId)) { "Unknown Programme." }
        while (true) {
            currentCoroutineContext().ensureActive()
            val work = synchronized(lock) {
                val time = now()
                runtime.values.removeAll { it.first <= time }
                if (runtimeAssets && !explicit) {
                    runtime[programmeId]?.second?.takeIf { it.route == route }?.let { return it }
                }
                val current = active[programmeId]
                if (current != null && route != null && current.route != route) return@synchronized current
                if (current == null && !preserveOtherDemand && !runtimeAssets) {
                    val others = active.values.toList()
                    val retained = others.firstOrNull { other ->
                        other.retained || demandOwner != null && other.demand.keys.any { it?.group !== demandOwner.group }
                    }
                    if (retained != null) return@synchronized retained
                    others.forEach(::cancel)
                }
                current?.also {
                    it.addDemand(demandOwner)
                    publishCessation()
                } ?: run {
                    val view = local(programmeId)
                    limited(programmeId, time, explicit)?.let { (status, until) ->
                        return PreviewRefreshResult(status, view, retryAt = until)
                    }
                    if (!explicit && !runtimeAssets && view.lastCompleteSuccess?.let { it <= time && Duration.between(it, time) < TTL } == true) {
                        return PreviewRefreshResult(PreviewRefreshStatus.FRESH_LOCAL, view)
                    }
                    val next = Refresh(programme, resourceIdentity, preserveOtherDemand || runtimeAssets, route)
                    next.addDemand(demandOwner)
                    active[programmeId] = next
                    outstanding += next
                    next.result = scope.async(start = CoroutineStart.LAZY) { runRefresh(next) }
                    publishCessation()
                    next.result.invokeOnCompletion {
                        synchronized(lock) {
                            active.remove(programmeId, next)
                            outstanding.remove(next)
                            publishCessation()
                        }
                    }
                    next.result.start()
                    next
                }
            }
            if (work.programme.id == programmeId && (route == null || work.route == route)) return awaitRefresh(work, demandOwner)
            work.result.join()
        }
    }

    private suspend fun awaitRefresh(work: Refresh, owner: DefaultDnsOwner?): PreviewRefreshResult =
        try {
            work.result.await()
        } finally {
            synchronized(lock) {
                work.removeDemand(owner)
                if (active[work.programme.id] === work && work.demand.isEmpty()) cancel(work) else publishCessation()
            }
        }

    fun cancelRefresh(programmeId: String? = null) = synchronized(lock) {
        active.values.filter { programmeId == null || it.programme.id == programmeId }.forEach(::cancel)
    }

    /** Wait for the repository's own retiring operations after their Setup demand has been withdrawn. */
    suspend fun awaitWithdrawnRefreshes() {
        val retiring = synchronized(lock) { outstanding.filter { it.demand.isEmpty() }.map { it.result } }
        for (worker in retiring) worker.join()
    }

    private fun cancel(work: Refresh) {
        active.remove(work.programme.id, work)
        work.control.stop("The Preview catalogue refresh was cancelled.")
        publishCessation()
    }

    private suspend fun runRefresh(work: Refresh): PreviewRefreshResult {
        val id = work.programme.id
        try {
            return requestGate.withLock {
                synchronized(lock) {
                    if (active[id] !== work) return@synchronized PreviewRefreshResult(PreviewRefreshStatus.CANCELLED,
                        local(id))
                    // A superseded request may have received a server limit before releasing the gate.
                    limited(id, now(), explicit = true)?.let { (status, until) ->
                        PreviewRefreshResult(status, local(id), retryAt = until)
                    }.also { limited ->
                        if (limited == null) {
                            work.running = true
                            publishCessation()
                        }
                    }
                }?.let { return@withLock it }
                val outcome = try {
                    discovery.discover(work.programme, work.control)
                } catch (error: IOException) {
                    return@withLock synchronized(lock) {
                        val time = now()
                        retryDeadline((error as? DiscoveryFailure)?.retryAfter, time)?.let { until ->
                            rateLimit = maxOf(rateLimit ?: until, until)
                        }
                        val status = if (active[id] !== work) PreviewRefreshStatus.CANCELLED else {
                            cooldowns[id] = time.plus(FAILURE_COOLDOWN)
                            PreviewRefreshStatus.FAILED
                        }
                        PreviewRefreshResult(status, local(id), retryAt = rateLimit?.takeIf { it > time },
                            requestFailure = (error as? DiscoveryFailure)?.requestFailure)
                    }
                }
                currentCoroutineContext().ensureActive()
                val previous = synchronized(lock) {
                    if (active[id] !== work) return@withLock PreviewRefreshResult(PreviewRefreshStatus.CANCELLED, local(id))
                    state
                }
                val time = now()
                val (updated, complete) = previous.reconcile(bundled, programmes, outcome, time)
                val staged = try {
                    updated.takeIf { it != previous }?.encode()?.takeIf { it != previous.encode() }?.let { text ->
                        settle(work, PreviewSettlement.PENDING)
                        storage.stage(text)
                    }
                } catch (_: PreviewCatalogueSettlementFailure) {
                    settle(work, PreviewSettlement.NOT_CONFIRMABLE)
                    return@withLock storageFailure(work)
                } catch (_: IOException) {
                    settle(work, PreviewSettlement.SETTLED)
                    return@withLock storageFailure(work)
                } catch (failure: RuntimeException) {
                    if (work.settlement == PreviewSettlement.PENDING) settle(work, PreviewSettlement.NOT_CONFIRMABLE)
                    throw failure
                }
                try {
                    currentCoroutineContext().ensureActive()
                    synchronized(lock) {
                        if (active[id] !== work) return@synchronized PreviewRefreshResult(PreviewRefreshStatus.CANCELLED, local(id))
                        try {
                            staged?.commit()
                        } catch (_: IOException) {
                            return@synchronized storageFailure(work)
                        }
                        state = updated
                        if (complete) cooldowns.remove(id) else cooldowns[id] = now().plus(FAILURE_COOLDOWN)
                        val catalogue = local(id)
                        val verified = catalogue.selectable.map { it.metadata.id }.toSet()
                        val result = PreviewRefreshResult(if (complete) PreviewRefreshStatus.COMPLETE else PreviewRefreshStatus.PARTIAL,
                            catalogue, outcome.assets.filterKeys { it in verified }, route = work.route)
                        runtime.remove(id)
                        outcome.assetsFreshUntil?.takeIf { it > now() }?.let { runtime[id] = it to result }
                        result
                    }
                } finally {
                    if (staged != null) {
                        try {
                            staged.close()
                            settle(work, PreviewSettlement.SETTLED)
                        } catch (_: IOException) {
                            settle(work, PreviewSettlement.NOT_CONFIRMABLE)
                        } catch (failure: RuntimeException) {
                            settle(work, PreviewSettlement.NOT_CONFIRMABLE)
                            throw failure
                        }
                    }
                }
            }
        } finally {
            synchronized(lock) {
                if (active.remove(id, work)) {
                    publishCessation()
                }
            }
        }
    }

    private fun settle(work: Refresh, settlement: PreviewSettlement) = synchronized(lock) {
        work.settlement = settlement
        if (settlement == PreviewSettlement.NOT_CONFIRMABLE && unconfirmedSettlement == null) {
            unconfirmedSettlement = work.control.defaultDnsOwner
        }
        publishCessation()
    }

    private fun publishCessation() {
        cessation = PreviewCatalogueCessation(outstanding.map {
            PreviewRefreshWork(it.control.defaultDnsOwner, active[it.programme.id] === it, it.running,
                it.control.stopped != null, it.demand.toMap(), it.settlement)
        }, unconfirmedSettlement)
    }

    private fun storageFailure(work: Refresh): PreviewRefreshResult = synchronized(lock) {
        val id = work.programme.id
        val status = if (active[id] !== work) PreviewRefreshStatus.CANCELLED else {
            cooldowns[id] = now().plus(FAILURE_COOLDOWN)
            PreviewRefreshStatus.STORAGE_FAILED
        }
        PreviewRefreshResult(status, local(id))
    }

    private fun limited(id: String, time: Instant, explicit: Boolean): Pair<PreviewRefreshStatus, Instant>? {
        rateLimit?.takeIf { it > time }?.let { return PreviewRefreshStatus.RATE_LIMITED to it }
        if (!explicit) cooldowns[id]?.takeIf { it > time }?.let { return PreviewRefreshStatus.COOLDOWN to it }
        return null
    }

    private fun readState(): PreviewCatalogueState = try {
        storage.read()?.let { PreviewCatalogueState.decode(it, bundled, programmes) } ?: PreviewCatalogueState()
    } catch (_: IOException) {
        PreviewCatalogueState()
    } catch (_: JSONException) {
        PreviewCatalogueState()
    } catch (_: IllegalArgumentException) {
        PreviewCatalogueState()
    } catch (_: DateTimeException) {
        PreviewCatalogueState()
    }

    private class Refresh(val programme: Programme, owner: Any, val retained: Boolean, val route: Any?) {
        val control = ProbeControl(DefaultDnsOwner(owner))
        val demand = mutableMapOf<DefaultDnsOwner?, Int>()
        var running = false
        var settlement = PreviewSettlement.NONE
        lateinit var result: Deferred<PreviewRefreshResult>

        fun addDemand(owner: DefaultDnsOwner?) {
            demand[owner] = (demand[owner] ?: 0) + 1
        }

        fun removeDemand(owner: DefaultDnsOwner?) {
            val count = demand.getValue(owner)
            if (count == 1) demand.remove(owner) else demand[owner] = count - 1
        }
    }

    private companion object {
        val TTL: Duration = Duration.ofHours(24)
        val FAILURE_COOLDOWN: Duration = Duration.ofSeconds(60)
    }
}

internal fun retryDeadline(header: String?, now: Instant): Instant? {
    val value = header?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return try {
        if (value.all { it in '0'..'9' }) {
            val seconds = value.toLongOrNull() ?: Long.MAX_VALUE
            minOf(seconds, Instant.MAX.epochSecond - now.epochSecond).let(now::plusSeconds)
        } else {
            ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        }
    } catch (_: DateTimeException) {
        null
    }
}
