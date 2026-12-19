package io.github.aud_sin.presto.tv.playback

import android.net.Network
import android.os.Build
import android.os.SystemClock
import io.github.aud_sin.presto.tv.measurement.BootstrapEvidence
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsAttempt
import io.github.aud_sin.presto.tv.measurement.DnsBootstrap
import io.github.aud_sin.presto.tv.measurement.DnsLookup
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsRecordType
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.PlatformDnsEvidence
import io.github.aud_sin.presto.tv.measurement.PlatformDnsResult
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.bootstrapAddress
import io.github.aud_sin.presto.tv.measurement.family
import io.github.aud_sin.presto.tv.measurement.lookupDns
import io.github.aud_sin.presto.tv.measurement.parseAddress
import io.github.aud_sin.presto.tv.network.DNS_MEDIA_TYPE
import io.github.aud_sin.presto.tv.network.LocalLinkDetails
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.addressIssue
import io.github.aud_sin.presto.tv.network.decodeDnsReply
import io.github.aud_sin.presto.tv.network.dnsExchange
import io.github.aud_sin.presto.tv.network.dnsQuestion
import io.github.aud_sin.presto.tv.network.legacyNetworkDns
import io.github.aud_sin.presto.tv.network.queryAndroidDns
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CompletableDeferred
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xbill.DNS.Message

private const val DNS_TIMEOUT_MS = 3_000

internal class PlaybackDns(
    private val network: Network,
    private val link: LocalLinkDetails,
    private val selection: DnsSelection,
    worker: Executor,
    private val admit: () -> Unit,
    private val http: () -> PlaybackHttpSession,
    private val fixturePeer: InetAddress? = null,
    private val fixtureAnswer: InetAddress? = null,
) : Closeable {
    private val bootstrap = PlaybackBootstrap(worker) { control ->
        val profile = selection as ResolverProfile
        val type = DnsRecordType.entries.single { it.family == profile.family }
        val host = requireNotNull(profile.tlsHostname)
        val result = platform(host, type, control)
        val address = bootstrapAddress(result, profile.family)
            ?: throw UnknownHostException("The resolver bootstrap returned no eligible address.")
        BootstrapEvidence(host, DnsStatus.RESOLVED, address, durationMs = result.elapsedMs, startedUtc = result.startedUtc)
    }

    fun lookup(host: String, work: PlaybackHttpWork): PlaybackResolution = when (val policy = selection) {
        CurrentNetworkDns -> current(host, work)
        is ResolverProfile -> explicit(host, policy, work)
    }

    private fun current(host: String, work: PlaybackHttpWork): PlaybackResolution {
        val control = work.control
        val types = if (Build.VERSION.SDK_INT >= 29) DnsRecordType.entries else listOf(null)
        val evidence = types.map { type ->
            val platform = PlatformDnsEvidence(platform(host, type, control) { work.permit?.platformDns() },
                type?.let(::listOf) ?: DnsRecordType.entries)
            DnsLookup(host, selection.id, platform.status(), platform.usable.mapNotNull { it.hostAddress },
                emptyList(), recordType = type, platform = platform) to platform.usable
        }
        admit()
        requireActive(control)
        return PlaybackResolution(evidence.flatMap { it.second }.distinct(), evidence.map { it.first })
    }

    private fun explicit(host: String, profile: ResolverProfile, work: PlaybackHttpWork): PlaybackResolution {
        val control = work.control
        val bootstrapEvidence = if (profile.bootstrap == DnsBootstrap.Dynamic) {
            requireCompatiblePlaybackDns(link, profile, Build.VERSION.SDK_INT >= 28)
            bootstrap.await(control)
        } else null
        val endpoint = when (val dns = profile.bootstrap) {
            DnsBootstrap.Dynamic -> requireNotNull(requireNotNull(bootstrapEvidence).address)
            is DnsBootstrap.Static -> dns.address
            null -> requireNotNull(profile.address)
        }
        if (endpoint.family != profile.family) throw UnknownHostException("The resolver endpoint family changed.")
        if (fixturePeer != null && (endpoint != fixturePeer || profile.protocol != DnsProtocol.TCP ||
                profile.bootstrap != null)) throw UnknownHostException("The controlled DNS route changed.")
        requireCompatiblePlaybackDns(link, profile, Build.VERSION.SDK_INT >= 28, endpoint)
        val deadlines = mutableMapOf<InetAddress, Long>()
        val lookups = DnsRecordType.entries.map { type ->
            val started = SystemClock.elapsedRealtime()
            lookupDns(host, profile, type, { name, protocol ->
                admit()
                requireActive(control)
                if (protocol == DnsProtocol.DOH) doh(name, type, profile, endpoint, control) else {
                    val target = InetSocketAddress(endpoint, protocol.port)
                    val exchange: (Int) -> DnsAttempt = { timeout ->
                        dnsExchange(target, name, type, protocol, timeout, control,
                            validSource = { local -> link.addresses.any { it.address == local?.address } },
                            bindDatagram = network::bindSocket, streamSocket = network.socketFactory::createSocket,
                            tlsHostname = profile.tlsHostname.takeIf { protocol == DnsProtocol.DOT })
                    }
                    playbackWireDns(work.permit, fixturePeer != null, name, target, protocol, exchange)
                }
            }, control, acceptsAddress = { address ->
                if (fixturePeer == null) addressIssue(address) == null else address == fixturePeer || address == fixtureAnswer
            }).also { lookup ->
                val records = lookup.evidence.attempts.flatMap { it.records }
                for (address in lookup.addresses) {
                    val ttl = records.filter { it.type == "CNAME" || parseAddress(it.value) == address }.minOfOrNull { it.ttl }
                    if (ttl != null && ttl > 0) deadlines[address] = started + TimeUnit.SECONDS.toMillis(ttl)
                }
            }
        }
        admit()
        requireActive(control)
        return PlaybackResolution(lookups.flatMap { it.addresses }.distinct(),
            lookups.map { it.evidence.copy(bootstrap = bootstrapEvidence) }, deadlines.toMap())
    }

    private fun platform(host: String, type: DnsRecordType?, control: ProbeControl,
        submitted: () -> Unit = {}): PlatformDnsResult {
        val begin = { admit(); requireActive(control); submitted(); true }
        return if (Build.VERSION.SDK_INT >= 29) queryAndroidDns(network, host, requireNotNull(type), DNS_TIMEOUT_MS, control, begin)
        else legacyNetworkDns.lookup(DNS_TIMEOUT_MS, control, begin) { network.getAllByName(host).toList() }
    }

    private fun doh(host: String, type: DnsRecordType, profile: ResolverProfile, endpoint: InetAddress, control: ProbeControl): DnsAttempt {
        val query = dnsQuestion(host, type)
        val request = Request.Builder().url(requireNotNull(profile.endpoint))
            .header("Accept", DNS_MEDIA_TYPE)
            .post(query.toWire().toRequestBody(DNS_MEDIA_TYPE.toMediaType())).build()
        val call = http().newCall(request, requireNotNull(profile.tlsHostname) to endpoint)
        call.timeout().timeout(DNS_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        return try {
            control.during(call::cancel) {
                call.execute().use { response ->
                    val source = response.body?.source()
                    if (!response.isSuccessful) DnsAttempt(host, DnsProtocol.DOH, DnsStatus.HTTP_ERROR, httpStatus = response.code)
                    else if (source == null || response.header("Content-Type")?.substringBefore(';')?.trim() != DNS_MEDIA_TYPE ||
                        source.request(65_536L)) DnsAttempt(host, DnsProtocol.DOH, DnsStatus.INVALID_RESPONSE)
                    else decodeDnsReply(host, DnsProtocol.DOH, query, Message(source.readByteArray()))
                        .copy(tlsVerified = response.handshake != null, httpStatus = response.code)
                }
            }
        } catch (_: IOException) {
            DnsAttempt(host, DnsProtocol.DOH, if (control.stopped == null) DnsStatus.NETWORK_ERROR else DnsStatus.INTERRUPTED)
        } finally {
            call.cancel()
        }
    }

    override fun close() = bootstrap.close()

    fun retired(): Boolean = bootstrap.retired()

    suspend fun awaitRetirement() = bootstrap.awaitRetirement()
}

internal fun playbackWireDns(
    permit: PlaybackHttpPermit?, requiresPermit: Boolean, host: String, target: InetSocketAddress,
    protocol: DnsProtocol, exchange: (Int) -> DnsAttempt,
): DnsAttempt = when {
    permit is PlaybackDnsPermit -> permit.dns(host, target, protocol, DNS_TIMEOUT_MS, exchange)
    permit == null && !requiresPermit -> exchange(DNS_TIMEOUT_MS)
    else -> throw IOException("The controlled DNS attempt has no wire admission.")
}

/** Shares one platform bootstrap while its requesters are valid. A departed waiter owns no shared cancellation. */
internal class PlaybackBootstrap(private val worker: Executor, private val query: (ProbeControl) -> BootstrapEvidence) : Closeable {
    private class Flight {
        val control = ProbeControl()
        val result = CompletableFuture<BootstrapEvidence>()
        var waiters = 0
    }

    private val lock = Any()
    private var flight: Flight? = null
    private var cached: BootstrapEvidence? = null
    private var closed = false
    private var workers = 0
    private val retirement = CompletableDeferred<Unit>()

    fun await(caller: ProbeControl): BootstrapEvidence {
        requireActive(caller)
        val (current, start) = synchronized(lock) {
            if (closed) throw UnknownHostException("Playback bootstrap is closed.")
            cached?.let { return it.copy(cacheHit = true) }
            val old = flight
            val pending = old ?: Flight().also { flight = it; workers++ }
            pending.waiters++
            pending to (old == null)
        }
        try {
            if (start) {
                try {
                    worker.execute {
                        try {
                            execute(current)
                        } finally {
                            workerReturned()
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    workerReturned()
                    throw UnknownHostException("Playback bootstrap could not start.")
                }
            }
            val cancelled = CompletableFuture<BootstrapEvidence>()
            return caller.during({ cancelled.completeExceptionally(UnknownHostException("Bootstrap wait cancelled.")) }) {
                val result = CompletableFuture.anyOf(current.result, cancelled)
                    .get(DNS_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS) as BootstrapEvidence
                requireActive(caller)
                synchronized(lock) { if (closed) throw UnknownHostException("Playback bootstrap is closed.") }
                result
            }
        } catch (_: TimeoutException) {
            throw UnknownHostException("Playback bootstrap timed out.")
        } catch (_: ExecutionException) {
            throw UnknownHostException("Playback bootstrap did not produce an eligible endpoint.")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw UnknownHostException("Playback bootstrap wait was interrupted.")
        } finally {
            val abandon = synchronized(lock) {
                current.waiters--
                if (flight === current && current.waiters == 0) {
                    flight = null
                    true
                } else false
            }
            if (abandon) current.control.stop("The bootstrap has no remaining Playback waiters.")
        }
    }

    private fun execute(current: Flight) {
        try {
            requireActive(current.control)
            val result = query(current.control)
            val admitted = synchronized(lock) {
                if (closed || flight !== current || current.waiters == 0) false else {
                    cached = result
                    flight = null
                    true
                }
            }
            if (!admitted) throw UnknownHostException("Playback bootstrap context changed.")
            current.result.complete(result)
        } catch (failure: Exception) {
            current.result.completeExceptionally(failure)
        }
    }

    override fun close() {
        val pending = synchronized(lock) {
            closed = true
            cached = null
            flight.also { flight = null }
        }
        pending?.result?.completeExceptionally(UnknownHostException("Playback bootstrap is closed."))
        pending?.control?.stop("Playback bootstrap is closed.")
        if (retired()) retirement.complete(Unit)
    }

    fun retired(): Boolean = synchronized(lock) { closed && workers == 0 }

    suspend fun awaitRetirement() = retirement.await()

    private fun workerReturned() {
        val retired = synchronized(lock) {
            workers--
            closed && workers == 0
        }
        if (retired) retirement.complete(Unit)
    }
}

internal enum class PlaybackDnsValidity { PENDING, POLICY_COMPATIBLE, INCOMPATIBLE }

internal fun playbackDnsValidity(
    link: LocalLinkDetails?,
    selection: DnsSelection,
    canObservePrivateDns: Boolean,
    address: InetAddress? = (selection as? ResolverProfile)?.address,
): PlaybackDnsValidity {
    if (link == null) return PlaybackDnsValidity.PENDING
    if (selection == CurrentNetworkDns) return PlaybackDnsValidity.POLICY_COMPATIBLE
    val profile = selection as ResolverProfile
    val policy = link.privateDns
    val encrypted = profile.protocol == DnsProtocol.DOH || profile.protocol == DnsProtocol.DOT
    val named = policy.serverName
    return when {
        named != null -> if (encrypted && named.equals(profile.tlsHostname, ignoreCase = true)) {
            PlaybackDnsValidity.POLICY_COMPATIBLE
        } else PlaybackDnsValidity.INCOMPATIBLE
        policy.active == null && canObservePrivateDns -> PlaybackDnsValidity.PENDING
        policy.active != true -> PlaybackDnsValidity.POLICY_COMPATIBLE
        !encrypted -> PlaybackDnsValidity.INCOMPATIBLE
        // An opportunistic resolver must match a configured address. Dynamic Bootstrap alone supplies no proof.
        address == null && profile.bootstrap == DnsBootstrap.Dynamic -> PlaybackDnsValidity.PENDING
        address != null && link.configuredDns.any { parseAddress(it.substringBefore('%')) == address } ->
            PlaybackDnsValidity.POLICY_COMPATIBLE
        else -> PlaybackDnsValidity.INCOMPATIBLE
    }
}

private fun requireCompatiblePlaybackDns(
    link: LocalLinkDetails,
    profile: ResolverProfile,
    canObservePrivateDns: Boolean,
    address: InetAddress? = profile.address,
) {
    if (playbackDnsValidity(link, profile, canObservePrivateDns, address) != PlaybackDnsValidity.POLICY_COMPATIBLE) {
        throw UnknownHostException("The explicit resolver is incompatible with the selected Private DNS policy.")
    }
}

private fun requireActive(control: ProbeControl) {
    if (control.stopped != null) throw UnknownHostException("The Playback resolution is no longer valid.")
}
