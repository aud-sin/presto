package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.cdn.AssociatedCdnDns
import io.github.aud_sin.presto.tv.cdn.CdnAttribution
import io.github.aud_sin.presto.tv.cdn.CdnDeliveryExchange
import io.github.aud_sin.presto.tv.cdn.CdnHttpEvidence
import io.github.aud_sin.presto.tv.cdn.CdnPeerRoute
import io.github.aud_sin.presto.tv.cdn.CdnProviderAttribution
import io.github.aud_sin.presto.tv.cdn.NativePopLocation
import io.github.aud_sin.presto.tv.cdn.NativePopResolver
import io.github.aud_sin.presto.tv.cdn.ObservedCdnPeer
import io.github.aud_sin.presto.tv.geoip.GeoIpFoundation
import io.github.aud_sin.presto.tv.measurement.DnsLookup
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsRecordType
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.family
import io.github.aud_sin.presto.tv.measurement.parseAddress
import java.net.InetAddress
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong

internal enum class PlaybackLoadRole { VIDEO, AUDIO, VIDEO_CONTAINING, INITIALISATION, PLAYLIST, OTHER, UNKNOWN }
internal enum class PlaybackLoadPhase { STARTED, COMPLETED, FAILED, CANCELLED }

internal data class PlaybackLoadResult(val id: Long, val role: PlaybackLoadRole, val phase: PlaybackLoadPhase,
    val occurredAtMs: Long? = null, val mediaTimeMs: LongRange? = null)

internal data class PlaybackDeliveryDns(val profile: String, val status: DnsStatus, val recordType: DnsRecordType?,
    val protocol: DnsProtocol?, val resolverFamily: Int?, val verifiedBinding: Boolean?)

internal class PlaybackReadOccurrence internal constructor(val atMs: Long, internal val tick: Long,
    private val worker: Any, internal val order: Long) {
    // A worker returns from its read observation before beginning its next read.
    fun isAfter(other: PlaybackReadOccurrence): Boolean =
        tick > other.tick || (tick == other.tick && worker === other.worker && order > other.order)
}

internal data class PlaybackDelivery(
    val loadId: Long,
    val callId: Long,
    val exchangeId: Long,
    val connectionId: Long,
    val hostname: String,
    val peer: InetAddress,
    val httpStatus: Int,
    val occurrence: PlaybackReadOccurrence,
    val httpBodyBytes: Long,
    val effectiveBytes: Long,
    val completeObjectBytes: Long?,
    val outcome: PlaybackLoadPhase,
    val dns: PlaybackDeliveryDns?,
    val attribution: CdnAttribution,
    val nativePop: NativePopLocation?,
) {
    val firstReadAtMs get() = occurrence.atMs
}

internal data class PlaybackEvidenceSnapshot(
    val scope: PlaybackEvidenceScope,
    val cutOffMs: Long?,
    val latest: PlaybackDelivery?,
    val qualified: List<PlaybackDelivery>,
    val transfers: List<PlaybackTransferObservation>,
    val exchanges: List<PlaybackExchangeObservation>,
    val bodyIncrements: List<PlaybackBodyIncrement>,
    val bodyEvidenceLostThroughMs: Long?,
)

/** Internal lifetime identity. The system handle is never written to durable evidence. */
internal data class PlaybackEvidenceScope(val session: Long, val networkHandle: Long?)

internal data class PlaybackTransferObservation(val loadId: Long?, val role: PlaybackLoadRole,
    val exchangeId: Long?, val effectiveBytes: Long, val outcome: PlaybackLoadPhase?,
    val readId: Long, val firstReadAtMs: Long?, val mediaTimeMs: LongRange?, val effectiveRange: LongRange?, val completeRange: LongRange?,
    val completedAtMs: Long?)

internal data class PlaybackExchangeObservation(val id: Long, val callId: Long, val connectionId: Long,
    val hostname: String, val peer: InetAddress, val status: Int?, val bodyBytes: Long)

/** Bytes returned at the application HTTP body boundary, with the eligible media subset when known. */
internal data class PlaybackBodyIncrement(val occurredAtMs: Long, val readId: Long?, val loadId: Long?,
    val role: PlaybackLoadRole, val callId: Long, val exchangeId: Long, val connectionId: Long,
    val bodyOffset: Long, val bytes: Long, val mediaBytes: Long?)

internal enum class PlaybackDownloadActivity { WAITING_FOR_DATA, NO_DOWNLOAD_ACTIVITY }

internal sealed interface PlaybackDownloadSpeed {
    data class Measured(val mbps: Double, val startNanos: Long, val endNanos: Long,
        val activity: PlaybackDownloadActivity?) : PlaybackDownloadSpeed
    data object WaitingForData : PlaybackDownloadSpeed
    data object Unknown : PlaybackDownloadSpeed
    data object Unavailable : PlaybackDownloadSpeed
}

/** Identity-only link to the originating DataSpec within this Session. */
internal class PlaybackReadTicket internal constructor(val id: Long, internal val session: Long,
    val spec: Any, val position: Long, val length: Long)

internal class PlaybackExchange internal constructor(
    val callId: Long,
    val exchangeId: Long,
    val connectionId: Long,
    val hostname: String,
    val peer: InetAddress,
    val status: Int?,
    val contentLength: Long?,
    val responseRange: LongRange?,
    val completeRangeEnd: Boolean,
    val validFraming: Boolean,
    internal var readId: Long? = null,
    internal val mayContainMedia: Boolean = true,
    internal val peerRoute: CdnPeerRoute = CdnPeerRoute.UNKNOWN,
) {
    internal var session: Long? = null
    internal var bytes = 0L
    internal var lastBodyAtMs: Long? = null
    internal var endAtMs: Long? = null
    internal var passive: PlaybackPassiveEvidence? = null
}

/** Owned by the one body wrapper for this physical read. Completion consumes the observation. */
internal class PlaybackBodyRead internal constructor(internal val exchange: PlaybackExchange) {
    internal var pending = true
}

internal data class PlaybackPassiveEvidence(val dns: PlaybackDeliveryDns?, val attribution: CdnAttribution)

/** Holds only bounded, in-memory observations. Seal retires all URI-bearing correlation keys. */
internal class PlaybackTransportEvidence(private val clock: () -> Long, private val popResolver: NativePopResolver? = null,
    networkHandle: Long? = null, private val clockNanos: (() -> Long)? = null) {
    private data class ConfirmedRead(val occurrence: PlaybackReadOccurrence, val effective: Long, val httpBytes: Long)

    private data class Load(val first: PlaybackLoadResult, val latest: PlaybackLoadResult, val failedOrCancelled: Boolean)

    private class Progress {
        var exchange: PlaybackExchange? = null
        var conflictingExchange = false
        var effective = 0L
        var firstRead: PlaybackReadOccurrence? = null
        var confirmed: ConfirmedRead? = null
        var lastReadAt: Long? = null
        var failedAt: Long? = null
        var initialisationAtMs: Long? = null
    }

    private data class CapturedRead(val id: Long, val native: PlaybackLoadResult?, val position: Long, val length: Long,
        val exchange: PlaybackExchange?, val httpBytes: Long, val cleanEnd: Boolean, val effective: Long,
        val firstRead: PlaybackReadOccurrence?, val confirmed: ConfirmedRead?, val failed: Boolean,
        val role: PlaybackLoadRole = native?.role ?: PlaybackLoadRole.UNKNOWN)

    private data class BodyRead(val exchange: PlaybackExchange, val atNanos: Long, val offset: Long, val bytes: Long) {
        val atMs get() = atNanos / NANOS_PER_MILLISECOND
    }

    private data class Capture(val cutOff: Long?, val reads: List<CapturedRead>, val exchanges: List<PlaybackExchangeObservation>,
        val bodyIncrements: List<PlaybackBodyIncrement>, val bodyEvidenceLostThroughMs: Long?)

    private val loads = IdentityHashMap<Any, Load>()
    private val reads = linkedMapOf<PlaybackReadTicket, Progress>()
    private val ambiguous = IdentityHashMap<Any, Unit>()
    private val exchanges = ArrayDeque<PlaybackExchange>()
    private val bodyReads = ArrayDeque<BodyRead>()
    private var bodyEvidenceLostThroughMs: Long? = null
    private var mediaBodyEvidenceLostThroughNanos: Long? = null
    private var observedSinceNanos: Long? = null
    private var pendingMediaReads = 0
    private var next = 0L
    private var sealed: Capture? = null
    private val scope = PlaybackEvidenceScope(scopes.incrementAndGet(), networkHandle)
    private val cdn = PlaybackCdnObservations(scope)

    @Synchronized
    fun receiveGeoIpContext(foundation: GeoIpFoundation) {
        if (sealed == null) cdn.attach(foundation, resolve(capture(null)).latest)
    }

    @Synchronized
    fun geoIpForeground(value: Boolean) {
        if (sealed == null) cdn.foreground(value, if (value) resolve(capture(null)).latest else null)
    }

    @Synchronized
    fun cdnEvidence(): PlaybackCdnEvidence = cdn.evidence()

    @Synchronized
    fun networkReadout(): PlaybackNetworkReadout? = resolve(sealed ?: capture(null)).latest?.let { latest ->
        cdn.networkObservation(latest)?.let(latest::networkReadout)
    }

    @Synchronized
    fun identity(): Long = ++next

    fun readIdentity(ticket: PlaybackReadTicket?): Long? = ticket?.takeIf { it.session == scope.session }?.id

    @Synchronized
    fun begin(spec: Any, position: Long, length: Long): PlaybackReadTicket? {
        if (sealed != null || position < 0 || length == 0L || length < -1) return null
        if (reads.size == 64) {
            // Keep the latest evidence and any same-tick contenders through unrelated loads.
            val currentTick = reads.maxOf { (ticket, progress) -> qualifyingTick(ticket, progress) }
            val removable = reads.entries.firstOrNull { (ticket, progress) ->
                qualifyingTick(ticket, progress) != currentTick || currentTick == Long.MIN_VALUE
            } ?: return null
            reads.remove(removable.key)
        }
        return PlaybackReadTicket(++next, scope.session, spec, position, length).also { reads[it] = Progress() }
    }

    private fun qualifyingTick(ticket: PlaybackReadTicket, progress: Progress): Long =
        progress.confirmed?.occurrence?.tick?.takeIf {
            !progress.conflictingExchange && ticket.spec !in ambiguous && loads[ticket.spec]?.first?.role?.isVideo == true
        } ?: Long.MIN_VALUE

    @Synchronized
    fun load(spec: Any, result: PlaybackLoadResult) {
        if (sealed != null) return
        val existing = loads[spec]
        val old = existing?.latest
        val conflictingSpec = loads.entries.firstOrNull { it.key !== spec && it.value.first.id == result.id }?.key
        if (conflictingSpec != null) markAmbiguous(conflictingSpec)
        if (old != null && (old.id != result.id || old.role != result.role || old.mediaTimeMs != result.mediaTimeMs)) {
            markAmbiguous(spec)
            return
        }
        if (old == null && loads.size >= 128) {
            val unused = loads.keys.firstOrNull { key -> reads.keys.none { it.spec === key } }
            if (unused == null) return
            loads.remove(unused)
            ambiguous.remove(unused)
        }
        if (conflictingSpec != null) markAmbiguous(spec)
        val first = existing?.first?.takeUnless { afterCutOff(it.occurredAtMs, result.occurredAtMs) } ?: result
        val latest = old?.takeIf { afterCutOff(it.occurredAtMs, result.occurredAtMs) } ?: result
        val aborted = result.phase == PlaybackLoadPhase.FAILED || result.phase == PlaybackLoadPhase.CANCELLED
        loads[spec] = Load(first, latest, aborted || existing?.failedOrCancelled == true)
        reads.forEach { (ticket, progress) ->
            if (ticket.spec === spec) receiveCdn(ticket, progress)
        }
    }

    private fun markAmbiguous(spec: Any) {
        ambiguous[spec] = Unit
        loads[spec]?.first?.id?.let(cdn::retractLoad)
    }

    @Synchronized
    fun handoff(ticket: PlaybackReadTicket?, exchange: PlaybackExchange?) {
        if (sealed != null || ticket == null || exchange == null || exchange.session != scope.session) return
        val progress = reads[ticket] ?: return
        if (exchange.readId != null && exchange.readId != ticket.id) return
        if (progress.exchange != null && progress.exchange !== exchange) {
            progress.conflictingExchange = true
            progress.exchange?.let { cdn.retract(it.exchangeId) }
            return
        }
        exchange.readId = ticket.id
        progress.exchange = exchange
    }

    @Synchronized
    fun exchange(value: PlaybackExchange, http: CdnHttpEvidence = CdnHttpEvidence(), resolution: PlaybackResolution? = null) {
        if (sealed != null || value.session != null) return
        value.session = scope.session
        if (value.validFraming && (value.status == 200 || value.status == 206)) {
            val dns = resolution?.evidence?.singleOrNull { view ->
                view.host.trimEnd('.').equals(value.hostname.trimEnd('.'), ignoreCase = true) &&
                    (view.status == DnsStatus.ANSWERED || view.status == DnsStatus.RESOLVED) &&
                    view.addresses.any { parseAddress(it.substringBefore('%')) == value.peer }
            }
            // Retain the derived evidence only. The response and resolution retain their own lifetimes.
            val attribution = CdnProviderAttribution.identify(
                CdnDeliveryExchange(value.hostname, http, dns?.cdn(value.peer), ObservedCdnPeer(value.peer, value.peerRoute)),
            )
            value.passive = PlaybackPassiveEvidence(dns?.deliveryDns(value.peer), attribution)
        }
        if (exchanges.size == 128) exchanges.removeFirst()
        exchanges.addLast(value)
    }

    @Synchronized
    fun startBodyObservation() {
        check(observedSinceNanos == null && sealed == null)
        observedSinceNanos = bodyTimeNanos()
    }

    @Synchronized
    fun beginBodyRead(exchange: PlaybackExchange): PlaybackBodyRead? {
        if (sealed != null || exchange.session != scope.session || exchange.endAtMs != null) return null
        if (exchange.mayContainMedia) pendingMediaReads++
        return PlaybackBodyRead(exchange)
    }

    fun finishBodyRead(read: PlaybackBodyRead?, count: Long?, atNanos: Long = bodyTimeNanos()) {
        if (read == null) return
        // Occurrence is sampled at the returning body read, before waiting for the evidence lock.
        synchronized(this) {
            val exchange = read.exchange
            if (sealed != null || exchange.session != scope.session || !read.pending) return
            read.pending = false
            if (exchange.mayContainMedia) pendingMediaReads--
            if (count != null && exchange.endAtMs == null) recordBody(exchange, count, atNanos)
        }
    }

    private fun recordBody(exchange: PlaybackExchange, count: Long, atNanos: Long) {
        val atMs = atNanos / NANOS_PER_MILLISECOND
        if (count == -1L) exchange.endAtMs = atMs
        if (count <= 0) return
        val offset = exchange.bytes
        exchange.bytes = countAtMost(offset, count)
        exchange.lastBodyAtMs = atMs
        // Keep the raw observations bounded and identify any interval for which detail was lost.
        val previous = bodyReads.lastOrNull()
        if (previous != null && previous.exchange === exchange && previous.atNanos == atNanos) {
            bodyReads.removeLast()
            bodyReads.addLast(previous.copy(bytes = countAtMost(previous.bytes, count)))
            return
        }
        if (bodyReads.size == MAX_BODY_INCREMENTS) {
            val dropped = bodyReads.removeFirst()
            bodyEvidenceLostThroughMs = maxOf(bodyEvidenceLostThroughMs ?: dropped.atMs, dropped.atMs)
            if (dropped.exchange.mayContainMedia) {
                mediaBodyEvidenceLostThroughNanos = maxOf(mediaBodyEvidenceLostThroughNanos ?: dropped.atNanos, dropped.atNanos)
            }
        }
        bodyReads.addLast(BodyRead(exchange, atNanos, offset, count))
    }

    @Synchronized
    fun downloadSpeed(activeRequests: List<PlaybackReadTicket?>): PlaybackDownloadSpeed {
        val since = observedSinceNanos ?: return PlaybackDownloadSpeed.Unavailable
        if (sealed != null) return PlaybackDownloadSpeed.Unavailable
        val end = bodyTimeNanos()
        // Reconstruct the latest second from continuous reception, independently of publication delays.
        val start = end - NANOS_PER_SECOND
        if (start < since) return PlaybackDownloadSpeed.WaitingForData
        if (pendingMediaReads != 0 || mediaBodyEvidenceLostThroughNanos?.let { it > start } == true) {
            return PlaybackDownloadSpeed.Unavailable
        }
        val byId = reads.entries.associateBy { it.key.id }
        var bytes = 0L
        for (body in bodyReads) {
            if (body.atNanos <= start || body.atNanos > end || !body.exchange.mayContainMedia) continue
            val read = byId[body.exchange.readId] ?: return PlaybackDownloadSpeed.Unknown
            val role = roleOf(read.key, read.value)
            if (role.excludedFromSpeed) continue
            if (role == PlaybackLoadRole.UNKNOWN || read.value.exchange !== body.exchange ||
                !coversMediaReceipt(body, read.key)) return PlaybackDownloadSpeed.Unknown
            bytes = bytes.plusLength(body.bytes) ?: return PlaybackDownloadSpeed.Unavailable
        }
        val elapsedSeconds = (end - start).toDouble() / NANOS_PER_SECOND
        if (bytes == 0L && activeRequests.any { ticket ->
                ticket == null || reads[ticket]?.let { roleOf(ticket, it) } in setOf(null, PlaybackLoadRole.UNKNOWN)
            }) return PlaybackDownloadSpeed.Unknown
        val activity = if (bytes == 0L) quietActivity(activeRequests) else null
        return PlaybackDownloadSpeed.Measured(8.0 * bytes / elapsedSeconds / 1_000_000, start, end, activity)
    }

    private fun roleOf(ticket: PlaybackReadTicket, progress: Progress): PlaybackLoadRole {
        if (progress.conflictingExchange || ticket.spec in ambiguous) return PlaybackLoadRole.UNKNOWN
        val native = loads[ticket.spec]?.first?.role
        return if (progress.initialisationAtMs != null) {
            if (native == null || native == PlaybackLoadRole.INITIALISATION || native == PlaybackLoadRole.OTHER)
                PlaybackLoadRole.INITIALISATION else PlaybackLoadRole.UNKNOWN
        } else native ?: PlaybackLoadRole.UNKNOWN
    }

    private fun quietActivity(activeRequests: List<PlaybackReadTicket?>): PlaybackDownloadActivity? {
        var possiblyActive = false
        for (ticket in activeRequests) {
            val progress = reads[ticket]
            val role = if (ticket != null && progress != null) roleOf(ticket, progress) else PlaybackLoadRole.UNKNOWN
            if (role.excludedFromSpeed) continue
            possiblyActive = true
            if (role != PlaybackLoadRole.UNKNOWN && (progress?.exchange?.bytes ?: 0L) == 0L) {
                return PlaybackDownloadActivity.WAITING_FOR_DATA
            }
        }
        return PlaybackDownloadActivity.NO_DOWNLOAD_ACTIVITY.takeUnless { possiblyActive }
    }

    private fun coversMediaReceipt(body: BodyRead, ticket: PlaybackReadTicket): Boolean {
        val exchange = body.exchange
        val origin = responseStart(exchange, ticket.position) ?: return false
        val first = origin.plusLength(body.offset) ?: return false
        val afterLast = first.plusLength(body.bytes) ?: return false
        val responseEnd = exchange.responseRange?.last?.plusLength(1) ?: exchange.contentLength ?: Long.MAX_VALUE
        val mediaEnd = if (ticket.length == -1L) Long.MAX_VALUE else ticket.position.plusLength(ticket.length) ?: return false
        // The declared media span qualifies only the bytes it covers, including for an ignored Range.
        return first >= ticket.position && afterLast <= minOf(responseEnd, mediaEnd)
    }

    private fun bodyTimeNanos(): Long = clockNanos?.invoke() ?: clock() * NANOS_PER_MILLISECOND

    fun effective(ticket: PlaybackReadTicket?, count: Int) {
        if (ticket == null || count <= 0) return
        val tick = clockNanos?.invoke() ?: clock()
        val atMs = if (clockNanos == null) tick else tick / 1_000_000
        synchronized(this) {
            if (sealed != null) return
            val progress = reads[ticket] ?: return
            progress.effective = countAtMost(progress.effective, count.toLong())
            progress.lastReadAt = atMs
            if (progress.firstRead == null) {
                val occurrence = PlaybackReadOccurrence(atMs, tick, checkNotNull(workers.get()), ++next)
                progress.firstRead = occurrence
                val exchange = progress.exchange ?: return
                if (exchange.passive != null && effectiveRange(exchange, ticket.position, ticket.length,
                        count.toLong(), exchange.bytes) != null) {
                    progress.confirmed = ConfirmedRead(occurrence, count.toLong(), exchange.bytes)
                    receiveCdn(ticket, progress)
                }
            }
        }
    }

    private fun receiveCdn(ticket: PlaybackReadTicket, progress: Progress) {
        if (progress.conflictingExchange || ticket.spec in ambiguous) return
        val exchange = progress.exchange ?: return
        if (!exchange.mayContainMedia || cdn.observation(exchange.exchangeId) != null) return
        val read = progress.confirmed ?: return
        val load = loads[ticket.spec]?.first ?: return
        if (!load.role.isVideo) return
        qualifyingDelivery(load.id, exchange, read, read.httpBytes, read.effective, null, load.phase)?.let(cdn::receive)
    }

    @Synchronized
    fun failed(ticket: PlaybackReadTicket?) {
        if (sealed == null && ticket != null) reads[ticket]?.let { if (it.failedAt == null) it.failedAt = clock() }
    }

    /** The pinned HLS chunk supplies the actual initialisation Spec, which can share a media DataSource. */
    @Synchronized
    fun observeInitialisation(spec: Any) {
        if (sealed != null) return
        reads.forEach { (ticket, progress) ->
            if (ticket.spec === spec && progress.initialisationAtMs == null) progress.initialisationAtMs = clock()
        }
    }

    @Synchronized
    fun ordinarySegment(spec: Any, loadId: Long, role: PlaybackLoadRole): Pair<PlaybackEvidenceScope, PlaybackTransferObservation>? {
        if (sealed != null || spec in ambiguous) return null
        val load = loads[spec]?.takeUnless { it.failedOrCancelled }?.latest
            ?.takeIf { it.id == loadId && it.phase == PlaybackLoadPhase.COMPLETED } ?: return null
        val compatible = when (role) {
            PlaybackLoadRole.VIDEO -> load.role == PlaybackLoadRole.VIDEO || load.role == PlaybackLoadRole.VIDEO_CONTAINING
            PlaybackLoadRole.AUDIO -> load.role == PlaybackLoadRole.AUDIO || load.role == PlaybackLoadRole.UNKNOWN
            else -> false
        }
        if (!compatible) return null
        val (ticket, progress) = reads.entries.singleOrNull { it.key.spec === spec } ?: return null
        if (progress.initialisationAtMs != null || progress.conflictingExchange || progress.failedAt != null) return null
        val exchange = progress.exchange?.takeIf { it.mayContainMedia } ?: return null
        val read = CapturedRead(ticket.id, load.copy(role = role), ticket.position, ticket.length, exchange,
            exchange.bytes, exchange.endAtMs != null, progress.effective, progress.firstRead, progress.confirmed, false)
        val complete = completeRange(read) ?: return null
        return scope to PlaybackTransferObservation(load.id, role, exchange.exchangeId, progress.effective,
            load.phase, ticket.id, progress.firstRead?.atMs, load.mediaTimeMs, complete, complete, load.occurredAtMs)
    }

    fun snapshot(): PlaybackEvidenceSnapshot = resolve(synchronized(this) { sealed ?: capture(null) })

    val sealedCutOffMs: Long?
        get() = synchronized(this) { sealed?.cutOff }

    @Synchronized
    fun seal(cutOff: Long) {
        if (sealed != null) return
        cdn.retire(cutOff)
        sealed = capture(cutOff)
        reads.clear()
        loads.clear()
        ambiguous.clear()
        exchanges.clear()
        bodyReads.clear()
    }

    @Synchronized
    fun sealNow(): Long {
        sealed?.cutOff?.let { return it }
        val cutOff = clock()
        seal(cutOff)
        return cutOff
    }

    private fun capture(cutOff: Long?): Capture {
        val captured = reads.map { (ticket, read) ->
            val load = loads[ticket.spec].takeUnless { ticket.spec in ambiguous || read.conflictingExchange }
            val native = load?.latest?.takeUnless { afterCutOff(it.occurredAtMs, cutOff) }
                ?: load?.first?.takeUnless { afterCutOff(it.occurredAtMs, cutOff) }
            val role = if (read.initialisationAtMs?.let { !afterCutOff(it, cutOff) } == true &&
                !read.conflictingExchange && ticket.spec !in ambiguous
            ) roleOf(ticket, read) else native?.role ?: PlaybackLoadRole.UNKNOWN
            val exchange = read.exchange.takeUnless { read.conflictingExchange }
            CapturedRead(ticket.id, native, ticket.position, ticket.length, exchange,
                exchange?.takeUnless { afterCutOff(it.lastBodyAtMs, cutOff) }?.bytes ?: 0,
                exchange?.endAtMs?.let { !afterCutOff(it, cutOff) } == true,
                read.effective.takeUnless { afterCutOff(read.lastReadAt, cutOff) } ?: 0,
                read.firstRead, read.confirmed, read.failedAt?.let { !afterCutOff(it, cutOff) } == true, role)
        }
        val responseBodies = exchanges.map { value ->
            PlaybackExchangeObservation(value.exchangeId, value.callId, value.connectionId, value.hostname,
                value.peer, value.status, value.bytes.takeUnless { afterCutOff(value.lastBodyAtMs, cutOff) } ?: 0)
        }
        val byRead = captured.associateBy { it.id }
        val increments = bodyReads.filterNot { afterCutOff(it.atMs, cutOff) }.sortedBy { it.atMs }.map { body ->
            val exchange = body.exchange
            val read = byRead[exchange.readId]
            PlaybackBodyIncrement(body.atMs, exchange.readId, read?.native?.id,
                read?.role ?: PlaybackLoadRole.UNKNOWN, exchange.callId, exchange.exchangeId,
                exchange.connectionId, body.offset, body.bytes, mediaBytes(body, read))
        }
        return Capture(cutOff, captured, responseBodies, increments, bodyEvidenceLostThroughMs)
    }

    private fun resolve(capture: Capture): PlaybackEvidenceSnapshot {
        val cutOff = capture.cutOff
        val complete = capture.reads.sortedBy { it.firstRead?.order }
            .mapNotNull { read -> completeRange(read)?.let { read to it } }
            .distinctBy { it.first.native?.id }.associate { (read, range) -> read.id to range }
        val qualified = capture.reads.mapNotNull { read ->
            val native = read.native ?: return@mapNotNull null
            val exchange = read.exchange ?: return@mapNotNull null
            val first = read.confirmed ?: return@mapNotNull null
            if (!exchange.mayContainMedia || !native.role.isVideo || afterCutOff(first.occurrence.atMs, cutOff)) return@mapNotNull null
            val outcome = if (read.failed) PlaybackLoadPhase.FAILED else native.phase
            qualifyingDelivery(native.id, exchange, first, maxOf(read.httpBytes, first.httpBytes),
                read.effective.takeIf { effectiveRange(read) != null } ?: first.effective,
                complete[read.id]?.let { it.last - it.first + 1 }, outcome)
        }.sortedWith(compareBy({ it.occurrence.tick }, { it.occurrence.order }))
        val latest = qualified.lastOrNull()?.takeIf { candidate ->
            qualified.all { it === candidate || candidate.occurrence.isAfter(it.occurrence) }
        }
        val transfers = capture.reads.map { read ->
            val native = read.native
            val range = complete[read.id]
            PlaybackTransferObservation(native?.id, read.role,
                read.exchange?.exchangeId, read.effective, if (read.failed) PlaybackLoadPhase.FAILED else native?.phase,
                read.id, read.firstRead?.atMs, native?.mediaTimeMs, effectiveRange(read), range,
                native?.occurredAtMs?.takeIf { range != null })
        }
        return PlaybackEvidenceSnapshot(scope, cutOff, latest, qualified, transfers, capture.exchanges,
            capture.bodyIncrements, capture.bodyEvidenceLostThroughMs)
    }

    private fun qualifyingDelivery(load: Long, exchange: PlaybackExchange, first: ConfirmedRead, httpBytes: Long,
        effective: Long, completeBytes: Long?, phase: PlaybackLoadPhase): PlaybackDelivery? {
        val status = exchange.status ?: return null
        val passive = exchange.passive ?: return null
        return PlaybackDelivery(load, exchange.callId, exchange.exchangeId, exchange.connectionId, exchange.hostname,
            exchange.peer, status, first.occurrence, httpBytes, effective, completeBytes, phase, passive.dns,
            passive.attribution, popResolver?.resolve(passive.attribution))
    }

    private fun completeRange(read: CapturedRead): LongRange? {
        val native = read.native ?: return null
        if (read.failed || native.phase != PlaybackLoadPhase.COMPLETED ||
            (read.role != PlaybackLoadRole.VIDEO && read.role != PlaybackLoadRole.AUDIO)) return null
        val exchange = read.exchange ?: return null
        val coverage = effectiveRange(read) ?: return null
        val end = when {
            read.length > 0 -> read.position.plusLength(read.length)
            exchange.status == 206 && exchange.completeRangeEnd -> exchange.responseRange?.last?.plusLength(1)
            exchange.status == 200 -> exchange.contentLength ?: read.httpBytes.takeIf { read.cleanEnd }
            else -> null
        } ?: return null
        if (coverage.last.plusLength(1) != end) return null
        if (exchange.status == 206 && exchange.responseRange?.last?.plusLength(1) != end) return null
        return coverage
    }

    private fun effectiveRange(read: CapturedRead): LongRange? {
        val exchange = read.exchange ?: return null
        return effectiveRange(exchange, read.position, read.length, read.effective, read.httpBytes)
    }

    private fun effectiveRange(exchange: PlaybackExchange, position: Long, length: Long, effective: Long,
        httpBytes: Long): LongRange? {
        val start = responseStart(exchange, position) ?: return null
        val end = position.plusLength(effective) ?: return null
        val responseEnd = exchange.responseRange?.last?.plusLength(1) ?: exchange.contentLength
        if (effective <= 0 || (length > 0 && effective > length) || httpBytes < end - start ||
            (responseEnd != null && end > responseEnd)) return null
        return position until end
    }

    private fun mediaBytes(body: BodyRead, read: CapturedRead?): Long? {
        if (body.exchange.status != 200 && body.exchange.status != 206) return 0
        if (read == null) return null
        when (read.role) {
            PlaybackLoadRole.OTHER, PlaybackLoadRole.INITIALISATION, PlaybackLoadRole.PLAYLIST -> return 0
            PlaybackLoadRole.UNKNOWN -> return null
            else -> Unit
        }
        val responseStart = responseStart(body.exchange, read.position) ?: return null
        val start = responseStart.plusLength(body.offset) ?: return null
        val end = start.plusLength(body.bytes) ?: return null
        val responseEnd = body.exchange.responseRange?.last?.plusLength(1) ?: body.exchange.contentLength
        val requestedEnd = if (read.length > 0) read.position.plusLength(read.length) ?: return null else Long.MAX_VALUE
        return (minOf(end, requestedEnd, responseEnd ?: Long.MAX_VALUE) - maxOf(start, read.position)).coerceAtLeast(0)
    }

    private fun responseStart(exchange: PlaybackExchange, position: Long): Long? {
        if (!exchange.validFraming) return null
        return when (exchange.status) {
            200 -> 0L.takeIf { exchange.responseRange == null }
            206 -> exchange.responseRange?.first?.takeIf { it == position }
            else -> null
        }
    }

    private fun DnsLookup.deliveryDns(peer: InetAddress): PlaybackDeliveryDns {
        val answer = attempts.singleOrNull { it.status == DnsStatus.ANSWERED && peer in it.addresses }
        val resolver = answer?.peer?.substringBeforeLast(':')?.removeSurrounding("[", "]")?.substringBefore('%')
            ?.let(::parseAddress)
        return PlaybackDeliveryDns(profile, status, recordType, answer?.protocol,
            resolver?.family, answer?.verifiedBinding)
    }

    private fun DnsLookup.cdn(peer: InetAddress): AssociatedCdnDns {
        val records = attempts.filter { it.status == DnsStatus.ANSWERED }.flatMap { it.records }.filter { it.type == "CNAME" }
        val aliases = mutableListOf<String>()
        val visited = mutableSetOf<String>()
        var name = host.trimEnd('.').lowercase()
        while (visited.add(name)) {
            val targets = records.filter { it.name.trimEnd('.').equals(name, ignoreCase = true) }
                .map { it.value.trimEnd('.').lowercase() }.distinct()
            if (targets.isEmpty()) return AssociatedCdnDns(aliases, setOf(peer))
            val next = targets.singleOrNull() ?: break
            if (aliases.size == 8) break
            aliases += next
            name = next
        }
        return AssociatedCdnDns(terminalAddresses = setOf(peer))
    }

    private companion object {
        const val MAX_BODY_INCREMENTS = 4096
        const val NANOS_PER_MILLISECOND = 1_000_000L
        const val NANOS_PER_SECOND = 1_000_000_000L
        val scopes = AtomicLong()
        val workers = ThreadLocal.withInitial { Any() }
    }
}

private val PlaybackLoadRole.isVideo get() = this == PlaybackLoadRole.VIDEO || this == PlaybackLoadRole.VIDEO_CONTAINING

private fun countAtMost(current: Long, count: Long): Long = if (Long.MAX_VALUE - current < count) Long.MAX_VALUE else current + count
private fun Long.plusLength(length: Long): Long? = if (length <= Long.MAX_VALUE - this) this + length else null
private fun afterCutOff(atMs: Long?, cutOffMs: Long?): Boolean = atMs != null && cutOffMs != null && atMs > cutOffMs

private val PlaybackLoadRole.excludedFromSpeed get() =
    this == PlaybackLoadRole.OTHER || this == PlaybackLoadRole.INITIALISATION || this == PlaybackLoadRole.PLAYLIST
