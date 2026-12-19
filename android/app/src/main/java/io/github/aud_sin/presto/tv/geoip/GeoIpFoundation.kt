package io.github.aud_sin.presto.tv.geoip

import io.github.aud_sin.presto.tv.cdn.NativePopLocation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Application-owned storage and coordination. Callers supply current Playback facts and explicit demand. */
internal class GeoIpFoundation(
    private val resolver: GeoIpLocationResolver,
    private val lookup: GeoIpLookup,
    private val storage: GeoIpStorage,
    private val clock: GeoIpClock,
    noticeVersion: String,
    private val scope: CoroutineScope,
    private val waitForInterval: suspend (Long) -> Unit = { delay(it) },
) {
    private val snapshots = GeoIpSnapshots(storage, noticeVersion.also { require(it.isNotBlank()) })
    private var consent = snapshots.consent(clock.utcMs())
    private var consentGeneration = 0L
    private var grantedAtElapsedMs: Long? = null
    @Volatile private var validConsentGeneration = 0L.takeIf { granted() }
    private var diskGrantGeneration = 0L.takeIf { granted() }
    private var consentDirty = false
    private var purgePending = !granted()
    private var lastDenial = consent?.takeIf { it.state == GeoIpConsentState.DENIED }

    private val positive = LinkedHashMap<GeoIpKey, GeoIpRecord>(16, 0.75f, true)
    private val negative = LinkedHashMap<GeoIpKey, Negative>(16, 0.75f, true)
    private var cacheRevision = 0L
    private var cacheDirty = false
    private var storedCooldown = snapshots.cooldown()
    private var persistentDeadline = storedCooldown?.let {
        geoIpDeadline(clock.elapsedMs(), (it.retryNotBeforeUtcMs - clock.utcMs()).coerceAtLeast(0))
    }
    private var transientDeadline: Long? = null
    private var cooldownDirty = false
    private var lastStart: Long? = null

    private var session: Long? = null
    private var network: Long? = null
    private var peerGeneration = 0L
    private var delivery: GeoIpVideoDelivery? = null
    private var native: NativePopLocation? = null
    private var target: GeoIpKey? = null
    private var association: GeoIpAssociation? = null
    private var foreground = false

    private var active: Active? = null
    private var pending: Demand? = null
    private var interval: Job? = null
    private val writeSignals = Channel<Unit>(Channel.CONFLATED)
    private val revision = MutableStateFlow(0L)
    private val consentRevision = MutableStateFlow(0L)
    private val deletionFailure = MutableStateFlow(false)

    /** Re-read currentLocation after a change, and again at an estimate's expiry. */
    val changes = revision.asStateFlow()
    val consentChanges = consentRevision.asStateFlow()
    val withdrawalStorageFailed = deletionFailure.asStateFlow()

    init {
        if (granted()) {
            for (record in snapshots.records(clock.utcMs(), clock.elapsedMs())) {
                positive[record.key] = record
                trim(positive)
            }
        }
        prune()
        if (purgePending) writeSignals.trySend(Unit)
        scope.launch {
            for (signal in writeSignals) persist()
        }
    }

    @Synchronized
    fun consentState() = consent?.state ?: GeoIpConsentState.UNDECIDED

    /** Supply an explicit applicable decision under the approved 18+ self-declaration policy. */
    @Synchronized
    fun grantConsent() {
        if (!granted()) {
            consentGeneration++
            consent = GeoIpConsent(GeoIpConsentState.GRANTED, clock.utcMs())
            grantedAtElapsedMs = clock.elapsedMs()
            validConsentGeneration = consentGeneration
            consentRevision.value = consentGeneration
            consentDirty = true
            changed()
        }
        writeSignals.trySend(Unit)
    }

    @Synchronized
    fun withdrawConsent() {
        consentGeneration++
        val denial = GeoIpConsent(GeoIpConsentState.DENIED, clock.utcMs())
        consent = denial
        validConsentGeneration = null
        consentRevision.value = consentGeneration
        lastDenial = denial
        consentDirty = true
        diskGrantGeneration = null
        purgePending = true
        cancelWork()
        positive.clear()
        negative.clear()
        cacheRevision++
        cacheDirty = false
        changed()
        writeSignals.trySend(Unit)
    }

    @Synchronized
    fun setSession(id: Long?) {
        if (session == id) return
        session = id
        foreground = false
        resetDelivery()
    }

    @Synchronized
    fun setNetwork(generation: Long?) {
        if (network == generation) return
        network = generation
        resetDelivery()
    }

    /** Retire only the still-current borrowed context. An older owner cannot clear a new Session. */
    @Synchronized
    fun retireContext(sessionId: Long, networkGeneration: Long) {
        if (session != sessionId || network != networkGeneration) return
        network = null
        setSession(null)
    }

    /** The transport has already sealed its associations. Retire the Call on the worker. */
    fun retirePlaybackContext(sessionId: Long, networkGeneration: Long) {
        scope.launch { retireContext(sessionId, networkGeneration) }
    }

    @Synchronized
    fun setDelivery(current: GeoIpVideoDelivery?, observation: GeoIpAssociation? = null) {
        if (current != null && (session == null || network == null)) return
        if (delivery == current && association === observation) return
        val oldPeer = delivery?.attribution?.socketPeer
        val oldTarget = target
        delivery = current
        native = resolver.native(current)
        target = resolver.target(current, native)
        association = observation
        if (oldPeer != current?.attribution?.socketPeer) peerGeneration++
        if (oldTarget != target) clearPending()
        changed()
    }

    @Synchronized
    fun attachContext(sessionId: Long, networkGeneration: Long) {
        setSession(sessionId)
        setNetwork(networkGeneration)
    }

    @Synchronized
    fun receivePlaybackDelivery(
        sessionId: Long, networkGeneration: Long, current: GeoIpVideoDelivery?, observation: GeoIpAssociation?, demand: Boolean,
        deliveredAtMs: Long? = null,
    ) {
        if (session != sessionId || network != networkGeneration || !foreground) return
        setDelivery(current, observation)
        if (!granted() || grantedAtElapsedMs?.let { deliveredAtMs != null && deliveredAtMs <= it } == true) return
        if (observation != null) {
            prune()
            observation.receive(cachedEstimate())
        }
        if (demand) requestLocation()
    }

    @Synchronized
    fun playbackForeground(sessionId: Long, networkGeneration: Long, value: Boolean) {
        if (session == sessionId && network == networkGeneration) setForeground(value)
    }

    @Synchronized
    fun setForeground(value: Boolean) {
        foreground = value
        if (!value) cancelWork()
    }

    @Synchronized
    fun cancel() = cancelWork()

    /** Demand is an explicit event. Setting context, granting consent and expiry never generate it. */
    @Synchronized
    fun requestLocation() {
        clearPending()
        val key = target ?: return
        val demand = Demand(key, session ?: return, network ?: return, peerGeneration, consentGeneration,
            association, delivery?.anycast)
        if (!canStart(demand) || active?.let { !it.invalidated && it.demand.key == key } == true) return
        pending = demand
        pump()
    }

    @Synchronized
    fun currentLocation(): GeoIpResolution {
        prune()
        val local = native
        val result = if (local?.geography != null) {
            GeoIpLocation.Native(local)
        } else {
            val estimate = if (association != null) association?.estimate()?.takeIf(::estimateIsValid)
                else cachedEstimate()
            if (estimate == null) {
                GeoIpLocation.Unknown(local)
            } else {
                GeoIpLocation.Estimated(estimate)
            }
        }
        return GeoIpResolution(delivery, local, result)
    }

    /** Revalidate a retained estimate on withdrawal and expiry. Observation association stays with the caller. */
    fun estimateIsValid(estimate: GeoIpEstimate): Boolean =
        estimateValidityMs(estimate) > 0

    fun estimateValidityMs(estimate: GeoIpEstimate): Long =
        if (estimate.consentGeneration == validConsentGeneration) minOf(
            estimate.expiresAtUtcMs - clock.utcMs(), estimate.expiresAtElapsedMs - clock.elapsedMs(),
        ).coerceAtLeast(0) else 0

    private fun granted() = consent?.state == GeoIpConsentState.GRANTED

    private fun cachedEstimate(): GeoIpEstimate? {
        if (!granted()) return null
        val record = target?.let(positive::get) ?: return null
        record.lastAccessUtcMs = maxOf(record.lastAccessUtcMs, clock.utcMs())
        return record.estimate(delivery?.anycast, consentGeneration)
    }

    private fun changed() {
        revision.value++
    }

    private fun resetDelivery() {
        delivery = null
        native = null
        target = null
        association = null
        peerGeneration++
        cancelWork()
        changed()
    }

    private fun clearPending() {
        pending = null
        interval?.cancel()
        interval = null
    }

    private fun cancelWork() {
        clearPending()
        active?.let {
            it.invalidated = true
            if (it.started) scope.launch { it.job.cancel() }
        }
    }

    private fun canStart(demand: Demand): Boolean {
        prune()
        if (!granted() || !foreground || !currentGenerations(demand) || demand.peer != peerGeneration ||
            demand.key != target || demand.observation?.eligible == false) return false
        val cached = positive[demand.key]
        if (cached != null) {
            cached.lastAccessUtcMs = maxOf(cached.lastAccessUtcMs, clock.utcMs())
            return false
        }
        val elapsed = clock.elapsedMs()
        return negative[demand.key] == null &&
            elapsed >= (persistentDeadline ?: Long.MIN_VALUE) && elapsed >= (transientDeadline ?: Long.MIN_VALUE)
    }

    private fun currentGenerations(demand: Demand) =
        demand.session == session && demand.network == network && demand.consent == consentGeneration

    private fun pump() {
        val demand = pending ?: return
        if (active != null || interval != null) return
        if (!canStart(demand)) {
            clearPending()
            return
        }
        val remaining = lastStart?.let { geoIpDeadline(it, START_INTERVAL_MS) - clock.elapsedMs() } ?: 0L
        if (remaining > 0) {
            val timer = scope.launch(start = CoroutineStart.LAZY) {
                waitForInterval(remaining)
                synchronized(this@GeoIpFoundation) {
                    if (interval !== coroutineContext[Job]) return@synchronized
                    interval = null
                    pump()
                }
            }
            interval = timer
            timer.start()
            return
        }
        pending = null
        val query = Active(demand)
        active = query
        query.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val outcome = lookup.lookup(demand.key.address) { enqueue -> begin(query, enqueue) }
                complete(query, outcome)
            } finally {
                synchronized(this@GeoIpFoundation) {
                    active = null
                    pump()
                }
            }
        }
        query.job.start()
    }

    @Synchronized
    private fun begin(query: Active, enqueue: () -> Unit): Boolean {
        if (query.invalidated || !canStart(query.demand)) return false
        val start = {
            lastStart = clock.elapsedMs()
            query.started = true
            enqueue()
        }
        return query.demand.observation?.whileEligible(start) ?: run { start(); true }
    }

    @Synchronized
    private fun complete(query: Active, outcome: GeoIpOutcome) {
        if (!query.started || query.invalidated || !granted() || !currentGenerations(query.demand)) return
        val observation = query.demand.observation
        if (observation == null) completeEligible(query, outcome)
        else observation.whileEligible { completeEligible(query, outcome) }
    }

    private fun completeEligible(query: Active, outcome: GeoIpOutcome) {
        prune()
        val key = query.demand.key
        val utc = clock.utcMs()
        val elapsed = clock.elapsedMs()
        when (outcome) {
            is GeoIpOutcome.Success -> {
                val record = GeoIpRecord(key, outcome.geography, utc, geoIpDeadline(elapsed, POSITIVE_TTL_MS))
                positive[key] = record
                query.demand.observation?.receive(record.estimate(query.demand.anycast, consentGeneration))
                trim(positive)
                dirtyCache()
                changed()
            }
            is GeoIpOutcome.Failure -> {
                negative[key] = Negative(outcome.category, geoIpDeadline(elapsed, NEGATIVE_TTL_MS))
                trim(negative)
                applyCooldown(outcome, utc, elapsed)
            }
            GeoIpOutcome.Cancelled -> Unit
        }
    }

    private fun applyCooldown(failure: GeoIpOutcome.Failure, utc: Long, elapsed: Long) {
        val cooldown = geoIpCooldown(failure, utc) ?: return
        if (cooldown.durationMs == 0L) return
        val deadline = geoIpDeadline(elapsed, cooldown.durationMs)
        if (cooldown.persistent) {
            if (deadline <= (persistentDeadline ?: Long.MIN_VALUE)) return
            storedCooldown = StoredGeoIpCooldown(utc, geoIpDeadline(utc, cooldown.durationMs))
            persistentDeadline = deadline
            cooldownDirty = true
            writeSignals.trySend(Unit)
        } else {
            transientDeadline = maxOf(transientDeadline ?: Long.MIN_VALUE, deadline)
        }
    }

    private fun prune() {
        val utc = clock.utcMs()
        val elapsed = clock.elapsedMs()
        if (positive.values.removeAll { it.expired(utc, elapsed) }) {
            dirtyCache()
            changed()
        }
        negative.values.removeAll { elapsed >= it.expiresElapsedMs }
        if (persistentDeadline?.let { elapsed >= it } == true) {
            storedCooldown = null
            persistentDeadline = null
            cooldownDirty = true
            writeSignals.trySend(Unit)
        }
    }

    private fun dirtyCache() {
        cacheRevision++
        cacheDirty = true
        writeSignals.trySend(Unit)
    }

    private fun trim(entries: MutableMap<GeoIpKey, *>) {
        if (entries.size > GEO_IP_CAPACITY) {
            val oldest = entries.keys.iterator()
            oldest.next()
            oldest.remove()
        }
    }

    private fun persist() {
        val generation = synchronized(this) { consentGeneration }
        if (synchronized(this) { purgePending }) purge(generation)
        persistConsent(generation)
        persistCache(generation)
        persistCooldown()
    }

    private fun purge(generation: Long) {
        val denial = synchronized(this) { lastDenial.takeIf { consentGeneration == generation } }
        val protectedDecision = if (denial != null) {
            val saved = write(GeoIpFile.CONSENT, snapshots.encodeConsent(denial)) { commit ->
                // A durable denial is safe while the same writer is still purging the old grant's cache.
                commit()
                if (consent == denial) consentDirty = false
            }
            saved || runCatching { storage.delete(GeoIpFile.CONSENT) }.isSuccess
        } else true
        val deleted = runCatching { storage.delete(GeoIpFile.CACHE) }.isSuccess
        deletionFailure.value = !deleted || !protectedDecision
        if (deleted && protectedDecision) {
            synchronized(this) {
                if (consentGeneration == generation) {
                    purgePending = false
                    lastDenial = null
                }
            }
        }
    }

    private fun persistConsent(generation: Long) {
        val decision = synchronized(this) {
            consent.takeIf { consentDirty && consentGeneration == generation && !purgePending }
        } ?: return
        write(GeoIpFile.CONSENT, snapshots.encodeConsent(decision)) { commit ->
            if (consentGeneration == generation) {
                commit()
                consentDirty = false
                if (granted()) diskGrantGeneration = generation
            }
        }
    }

    private fun persistCache(generation: Long) {
        val (version, entries) = synchronized(this) {
            if (!cacheDirty || consentGeneration != generation || diskGrantGeneration != generation) return
            prune()
            cacheRevision to positive.values.map { it.copy() }
        }
        write(GeoIpFile.CACHE, snapshots.encodeRecords(entries)) { commit ->
            if (consentGeneration == generation && cacheRevision == version) {
                commit()
                cacheDirty = false
            }
        }
    }

    private fun persistCooldown() {
        val current = synchronized(this) {
            if (!cooldownDirty) return
            storedCooldown
        }
        if (current == null) {
            if (runCatching { storage.delete(GeoIpFile.COOLDOWN) }.isSuccess) {
                synchronized(this) { if (storedCooldown == null) cooldownDirty = false }
            }
        } else {
            write(GeoIpFile.COOLDOWN, snapshots.encodeCooldown(current)) { commit ->
                if (current == storedCooldown) {
                    commit()
                    cooldownDirty = false
                }
            }
        }
    }

    private fun write(file: GeoIpFile, text: String, finish: (() -> Unit) -> Unit): Boolean =
        runCatching {
            storage.stage(file, text).use { staged ->
                synchronized(this) { finish(staged::commit) }
            }
        }.isSuccess

    private data class Negative(val category: GeoIpFailure, val expiresElapsedMs: Long)

    private data class Demand(val key: GeoIpKey, val session: Long, val network: Long, val peer: Long, val consent: Long,
        val observation: GeoIpAssociation?, val anycast: Boolean?)

    private class Active(val demand: Demand) {
        lateinit var job: Job
        var started = false
        var invalidated = false
    }

    private companion object {
        const val START_INTERVAL_MS = 2_000L
    }
}
