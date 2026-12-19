package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.cdn.CdnHttpEvidence
import io.github.aud_sin.presto.tv.cdn.CdnPeerRoute
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.appleAsset
import io.github.aud_sin.presto.tv.measurement.parseAddress
import java.io.Closeable
import java.io.IOException
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.util.WeakHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CompletableDeferred
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Connection
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource
import okio.Buffer
import okio.ForwardingSource
import okio.buffer

internal data class PlaybackResolution(
    val addresses: List<InetAddress>,
    val evidence: List<io.github.aud_sin.presto.tv.measurement.DnsLookup> = emptyList(),
    val expiryByAddress: Map<InetAddress, Long> = emptyMap(),
)

internal data class PlaybackCallUsage(val started: Long, val ended: Long, val failed: Long)

internal interface PlaybackHttpAdmission {
    fun register(url: HttpUrl, mayContainMedia: Boolean = false): PlaybackHttpPermit
    fun closeAdmission()
    fun retired()
    fun socketOpened(socket: Socket) {}
    fun socketRetirement(sockets: List<Socket>) {}
}

internal interface PlaybackHttpPermit {
    val deadlineMs: Long?
    fun check(url: HttpUrl)
    fun checkOrigin(origin: HttpUrl)
    fun platformDns() {}
    fun connect(peer: InetSocketAddress)
    fun connectFinished(connected: Boolean) {}
    fun exchange(url: HttpUrl): PlaybackBodyPermit
    fun associatedExchange(url: HttpUrl, call: Long, exchange: Long, connection: Long) {}
    fun callTerminal(event: String) {}
    fun finish()
}

internal interface PlaybackDnsPermit : PlaybackHttpPermit {
    fun <T> dns(host: String, endpoint: InetSocketAddress, protocol: DnsProtocol,
        timeoutMs: Int, query: (Int) -> T): T
}

internal interface PlaybackBodyPermit {
    /** Qualify the response and return a readable prefix limit, if one applies. */
    fun length(headers: okhttp3.Headers, successful: Boolean = true): Long?
    fun checkRead()
    fun consumed(bytes: Long)
}

/** Scope for the actual call, including a redirect's route selection and cancellable resolution. */
internal class PlaybackHttpWork(val resolverEndpoint: Pair<String, InetAddress>?, val identity: Long,
    val readTicket: PlaybackReadTicket?, val mayContainMedia: Boolean) {
    val control = io.github.aud_sin.presto.tv.network.ProbeControl()
    @Volatile var destination: HttpUrl? = null
    @Volatile var resolution: Pair<String, PlaybackResolution>? = null
    @Volatile var connectionSocket: Socket? = null
    @Volatile var terminal = false
    var permit: PlaybackHttpPermit? = null
}

/** One privately owned client, connection pool and admission boundary for one attempt. */
internal class PlaybackHttpSession(
    private val bind: (Socket) -> Unit,
    private val resolve: (String, PlaybackHttpWork) -> PlaybackResolution,
    private val elapsedMs: () -> Long,
    private val cancelOn: Executor,
    private val validLocal: (InetAddress) -> Boolean = { true },
    tls: Pair<SSLSocketFactory, X509TrustManager>? = null,
    private val evidence: PlaybackTransportEvidence? = null,
    private val admission: PlaybackHttpAdmission? = null,
    private val publicPreview: Boolean = false,
    private val onDnsReceipt: ((String, PlaybackHttpWork, PlaybackResolution) -> Unit)? = null,
) : Closeable {
    // A reused connection keeps its route without owning the originating Call or its DataSpec.
    private data class RouteAdmission(val work: WeakReference<PlaybackHttpWork>, val peer: InetSocketAddress, val host: String,
        val resolution: PlaybackResolution?, val id: Long)

    private val monitor = Any()
    private var active = true
    private var retirementReturned = false
    private val retirement = CompletableDeferred<Unit>()
    private val exchangesInFlight = mutableSetOf<PlaybackHttpWork>()
    private var startedCalls = 0L
    private var endedCalls = 0L
    private var failedCalls = 0L
    private val calls = mutableMapOf<PlaybackHttpWork, TrackedCall>()
    private val verifiedSockets = WeakHashMap<Socket, RouteAdmission>()
    private val pool = ConnectionPool()
    // Each hand-off is consumed synchronously within the calling 5.3.2 RouteSelector or ConnectPlan.
    private val dnsEntry = ThreadLocal<Pair<PlaybackHttpWork, String>>()
    private val connectEntry = ThreadLocal<RouteAdmission>()
    private val platform = OkHttpClient.Builder()
    private val defaults = platform.build()
    private val verifier = defaults.hostnameVerifier
    private val client = platform
        .proxy(Proxy.NO_PROXY)
        .connectionPool(pool)
        .followSslRedirects(false)
        .hostnameVerifier { host, ssl -> verifier.verify(host, ssl) }
        .sslSocketFactory(VerificationSockets(tls?.first ?: defaults.sslSocketFactory),
            tls?.second ?: requireNotNull(defaults.x509TrustManager))
        .socketFactory(BoundSockets())
        .eventListenerFactory { Events() }
        .dns(Dns(::lookup))
        .addInterceptor { chain ->
            val scope = work(chain.call())
            val request = chain.request()
            checkActive(scope)
            scope.permit?.check(request.url)
            chain.proceed(if (scope.permit == null && !publicPreview) request
                else request.newBuilder().header("Accept-Encoding", "identity").build())
        }
        .addNetworkInterceptor(::exchange)
        .build()
    private val noRedirects by lazy {
        client.newBuilder().followRedirects(false).retryOnConnectionFailure(false)
            .addNetworkInterceptor(::preparationServiceResponse).build()
    }

    init {
        evidence?.startBodyObservation()
    }

    fun newCall(request: Request, endpoint: Pair<String, InetAddress>? = null, ticket: PlaybackReadTicket? = null,
        mayContainMedia: Boolean = true, followRedirects: Boolean = true): Call {
        if (!request.url.isHttps || request.url.username.isNotEmpty() || request.url.password.isNotEmpty()) {
            throw IOException("Playback requires anonymous HTTPS.")
        }
        if (publicPreview && endpoint == null && appleAsset(request.url) == null) {
            throw IOException("Playback requires a public Apple asset.")
        }
        val scope = PlaybackHttpWork(endpoint, evidence?.identity() ?: 0, ticket, mayContainMedia && endpoint == null)
        val requestWithScope = request.newBuilder().tag(PlaybackHttpWork::class.java, scope).build()
        val tracked = TrackedCall((if (followRedirects) client else noRedirects).newCall(requestWithScope), scope,
            followRedirects)
        if (publicPreview) tracked.timeout().timeout(15, TimeUnit.SECONDS)
        synchronized(monitor) {
            if (!active) throw inactive()
            scope.permit = admission?.register(request.url, scope.mayContainMedia)
            scope.permit?.deadlineMs?.let { deadline ->
                tracked.timeout().deadlineNanoTime(System.nanoTime() +
                    TimeUnit.MILLISECONDS.toNanos((deadline - elapsedMs()).coerceAtLeast(0)))
            }
            calls[scope] = tracked
        }
        return tracked
    }

    fun checkActive() = synchronized(monitor) { if (!active) throw inactive() }

    fun downloadSpeed(): PlaybackDownloadSpeed = synchronized(monitor) {
        val sink = evidence ?: return PlaybackDownloadSpeed.Unavailable
        val activeRequests = calls.entries.filter { (work, call) ->
            work.mayContainMedia && !work.terminal && call.isExecuted() && !call.isCanceled()
        }.map { (work, _) -> work.readTicket }
        sink.downloadSpeed(activeRequests)
    }

    private fun checkActive(scope: PlaybackHttpWork) = synchronized(monitor) {
        if (!active || calls[scope]?.isCanceled() != false || scope.control.stopped != null) throw inactive()
    }

    private fun work(call: Call): PlaybackHttpWork = call.request().tag(PlaybackHttpWork::class.java) ?: throw inactive()

    private fun lookup(host: String): List<InetAddress> {
        val entry = dnsEntry.get()
        dnsEntry.remove()
        if (entry == null || entry.second != host) throw UnknownHostException("Playback resolution was not associated with its Call.")
        val scope = entry.first
        checkActive(scope)
        scope.permit?.checkOrigin(scope.destination ?: throw inactive())
        val direct = scope.resolverEndpoint
        val result = if (direct == null) resolve(host, scope) else {
            if (direct.first != host) throw UnknownHostException("Unexpected resolver endpoint hostname.")
            PlaybackResolution(listOf(direct.second))
        }
        checkActive(scope)
        if (direct == null) onDnsReceipt?.invoke(host, scope, result)
        if (result.addresses.isEmpty()) throw UnknownHostException("No eligible address was resolved for Playback.")
        scope.resolution = host to result
        return result.addresses
    }

    private inner class Events : EventListener() {
        override fun callStart(call: Call) {
            if (publicPreview) synchronized(monitor) {
                if (exchangesInFlight.add(work(call))) startedCalls++
            }
        }

        override fun proxySelectStart(call: Call, url: HttpUrl) {
            val scope = work(call)
            scope.destination = url
            scope.resolution = null
        }

        override fun dnsStart(call: Call, domainName: String) {
            dnsEntry.set(work(call) to domainName)
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            val scope = work(call)
            val target = scope.destination
            val discovered = scope.resolution?.takeIf { it.first == target?.host }?.second
            val peer = inetSocketAddress.address
            val literal = peer != null && target?.host?.let(::parseAddress) == peer
            if (proxy != Proxy.NO_PROXY || target == null || !target.isHttps || target.port != inetSocketAddress.port ||
                (!literal && (discovered == null || peer !in discovered.addresses))) {
                connectEntry.remove()
            } else {
                connectEntry.set(RouteAdmission(WeakReference(scope), inetSocketAddress, target.host, discovered,
                    evidence?.identity() ?: 0))
            }
        }

        override fun canceled(call: Call) {
            work(call).control.stop("The Playback call was cancelled.")
        }

        override fun connectionAcquired(call: Call, connection: Connection) {
            work(call).connectionSocket = connection.socket()
        }

        override fun connectionReleased(call: Call, connection: Connection) {
            val scope = work(call)
            if (scope.connectionSocket === connection.socket()) scope.connectionSocket = null
        }

        override fun callEnd(call: Call) {
            val scope = work(call)
            scope.terminal = true
            synchronized(monitor) { if (exchangesInFlight.remove(scope)) endedCalls++ }
            scope.permit?.let { it.callTerminal("callEnd"); it.finish() }
        }

        override fun callFailed(call: Call, ioe: IOException) {
            val scope = work(call)
            scope.terminal = true
            synchronized(monitor) { if (exchangesInFlight.remove(scope)) failedCalls++ }
            scope.permit?.let { it.callTerminal("callFailed"); it.finish() }
        }
    }

    private inner class BoundSockets : SocketFactory() {
        override fun createSocket(): Socket {
            val admission = connectEntry.get()
            connectEntry.remove()
            return BoundSocket(admission ?: throw IOException("Playback connection admission was unavailable.")).also {
                this@PlaybackHttpSession.admission?.socketOpened(it)
            }
        }

        override fun createSocket(host: String, port: Int): Socket = throw unsupportedSocket()
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw unsupportedSocket()
        override fun createSocket(host: InetAddress, port: Int): Socket = throw unsupportedSocket()
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw unsupportedSocket()
    }

    private inner class BoundSocket(val admission: RouteAdmission) : Socket() {
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            val work = admission.work.get() ?: throw inactive()
            checkActive(work)
            if (endpoint != admission.peer || admission.resolution?.expiryByAddress?.get(admission.peer.address)
                    ?.let { elapsedMs() >= it } == true) {
                throw IOException("The Playback connection route has expired or changed.")
            }
            val permit = work.permit
            permit?.checkOrigin(work.destination ?: throw inactive())
            bind(this)
            checkActive(work)
            permit?.connect(admission.peer)
            val bounded = permit?.deadlineMs?.let { deadline ->
                minOf(timeout.takeIf { it > 0 } ?: Int.MAX_VALUE,
                    (deadline - elapsedMs()).coerceIn(1, Int.MAX_VALUE.toLong()).toInt())
            } ?: timeout
            try {
                super.connect(endpoint, bounded)
            } finally {
                permit?.connectFinished(isConnected)
            }
            if (!validLocal(localAddress)) throw unsupportedSocket()
        }
    }

    private inner class VerificationSockets(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            val admission = (socket as? BoundSocket)?.admission ?: throw unsupportedSocket()
            checkActive(admission.work.get() ?: throw inactive())
            if (host != admission.host || port != admission.peer.port) throw unsupportedSocket()
            val secure = delegate.createSocket(socket, host, port, autoClose)
            synchronized(monitor) { if (active) verifiedSockets[secure] = admission }
            return secure
        }

        override fun getDefaultCipherSuites() = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites() = delegate.supportedCipherSuites
        override fun createSocket(host: String, port: Int): Socket = throw unsupportedSocket()
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw unsupportedSocket()
        override fun createSocket(host: InetAddress, port: Int): Socket = throw unsupportedSocket()
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw unsupportedSocket()
    }

    private fun exchange(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val connection = chain.connection() ?: throw inactive()
        val socket = connection.socket()
        val scope = work(chain.call())
        if (publicPreview && scope.resolverEndpoint == null && appleAsset(request.url) == null) throw unsupportedSocket()
        val route = synchronized(monitor) {
            checkActive(scope)
            val route = verifiedSockets[socket] ?: throw IOException("The Playback socket was not associated with its route.")
            if (scope.connectionSocket !== socket || !request.url.isHttps || request.url.username.isNotEmpty() || request.url.password.isNotEmpty() ||
                request.url.host != route.host || request.url.port != route.peer.port ||
                socket.inetAddress != route.peer.address || connection.handshake() == null) throw unsupportedSocket()
            route
        }
        val exchangeId = evidence?.identity() ?: 0
        val permit = scope.permit?.exchange(request.url)
        scope.permit?.associatedExchange(request.url, scope.identity, exchangeId, route.id)
        val response = try {
            chain.proceed(request)
        } catch (failure: IOException) {
            if (scope.resolverEndpoint == null) evidence?.let { sink ->
                sink.exchange(PlaybackExchange(scope.identity, exchangeId, route.id, route.host, socket.inetAddress,
                    null, null, null, false, false, sink.readIdentity(scope.readTicket), mayContainMedia = false))
            }
            throw failure
        }
        return try {
            checkActive(scope)
            val allowed = when {
                permit != null -> PermittedBody(response.body, permit, permit.length(response.headers, response.isSuccessful))
                publicPreview && scope.resolverEndpoint == null && response.isSuccessful ->
                    PublicPreviewBody(response.body, if (scope.mayContainMedia) 64L * 1024 * 1024 else 8L * 1024 * 1024)
                else -> response.body
            }
            val body = if (response.isSuccessful) allowed else LimitedErrorBody(allowed)
            val tracked = observeResponse(route, socket.inetAddress, scope, exchangeId, response, body)
            validatePartialResponse(request, response)
            if (response.isSuccessful) tracked else tracked.newBuilder().message("").build()
        } catch (failure: IOException) {
            response.close()
            throw failure
        }
    }

    private fun observeResponse(route: RouteAdmission, peer: InetAddress, scope: PlaybackHttpWork, id: Long,
        response: Response, body: ResponseBody): Response {
        val sink = evidence ?: return response.newBuilder().body(body).build()
        if (scope.resolverEndpoint != null) return response.newBuilder().body(body).build()
        val rangeFields = response.headers("Content-Range")
        val lengthFields = response.headers("Content-Length")
        val encodings = response.headers("Content-Encoding")
        val range = rangeFields.singleOrNull()?.let(rangeResponse::matchEntire)?.groupValues
        val length = lengthFields.singleOrNull()?.toLongOrNull()?.takeIf { it >= 0 }
        val start = range?.get(1)?.toLongOrNull()
        val end = range?.get(2)?.toLongOrNull()
        val total = range?.get(3)?.toLongOrNull()
        val delivered = if (start != null && end != null && start <= end && end < Long.MAX_VALUE) start..end else null
        val validRange = when (response.code) {
            200 -> rangeFields.isEmpty()
            206 -> delivered != null && (range?.get(3) == "*" || total != null && delivered.last < total) &&
                (length == null || length == delivered.last - delivered.first + 1)
            else -> false
        }
        val validFraming = validRange && (lengthFields.isEmpty() || length != null) &&
            (encodings.isEmpty() || encodings.singleOrNull().equals("identity", ignoreCase = true))
        val headers = CdnHttpEvidence(response.selected("X-Served-By"), response.selected("X-Cache"),
            response.selected("Via"), response.selected("Server"), response.selected("X-Cache-Hits"))
        val observation = PlaybackExchange(scope.identity, id, route.id, route.host, peer,
            response.code, length, delivered, total != null && end == total - 1, validFraming,
            sink.readIdentity(scope.readTicket), scope.mayContainMedia && response.isSuccessful,
            CdnPeerRoute.DIRECT)
        sink.exchange(observation, headers, route.resolution)
        val request = response.request.newBuilder().tag(PlaybackExchange::class.java, observation).build()
        return response.newBuilder().request(request).body(ObservedBody(body, sink, observation)).build()
    }

    private inner class TrackedCall(private val call: Call, private val scope: PlaybackHttpWork,
        private val followRedirects: Boolean) : Call by call {
        private var body: OwnedBody? = null

        private fun accept(response: Response): Response {
            synchronized(monitor) {
                if (active && calls[scope] === this && !isCanceled()) {
                    val owned = OwnedBody(response.body)
                    body = owned
                    val exchange = response.networkResponse?.request?.tag(PlaybackExchange::class.java)
                    if (response.cacheResponse == null && exchange != null &&
                        exchange.callId == scope.identity && exchange.status == response.code) {
                        evidence?.handoff(scope.readTicket, exchange)
                    }
                    return response.newBuilder().body(owned).build()
                }
            }
            response.close()
            throw inactive()
        }

        override fun execute(): Response {
            checkActive(scope)
            scope.permit?.check(request().url)
            return accept(call.execute())
        }

        override fun enqueue(responseCallback: Callback) {
            try {
                checkActive(scope)
                scope.permit?.check(request().url)
            } catch (failure: IOException) {
                responseCallback.onFailure(this, failure)
                return
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = responseCallback.onFailure(this@TrackedCall, e)
                override fun onResponse(call: Call, response: Response) {
                    val accepted = try {
                        accept(response)
                    } catch (failure: IOException) {
                        responseCallback.onFailure(this@TrackedCall, failure)
                        return
                    }
                    responseCallback.onResponse(this@TrackedCall, accepted)
                }
            })
        }

        override fun clone(): Call = newCall(call.request(), scope.resolverEndpoint, scope.readTicket, scope.mayContainMedia,
            followRedirects)
        override fun cancel() = retire()

        fun cancelNetwork() = call.cancel()

        fun retire() {
            val responseBody = synchronized(monitor) {
                calls.remove(scope)
                body.also { body = null }
            }
            call.cancel()
            responseBody?.retire()
            if (!call.isExecuted()) scope.permit?.finish()
        }
    }

    override fun close() {
        seal()
    }

    fun isRetired(): Boolean = synchronized(monitor) { !active && retirementReturned && exchangesInFlight.isEmpty() }

    fun callUsage(): PlaybackCallUsage = synchronized(monitor) { PlaybackCallUsage(startedCalls, endedCalls, failedCalls) }

    suspend fun awaitRetirement(): Boolean {
        retirement.await()
        return isRetired()
    }

    fun seal(cutOffMs: Long? = null): Long? {
        val cutOff: Long
        val retiring = synchronized(monitor) {
            if (!active) return null
            cutOff = if (cutOffMs == null) {
                evidence?.sealNow() ?: elapsedMs()
            } else {
                evidence?.seal(cutOffMs)
                evidence?.sealedCutOffMs ?: cutOffMs
            }
            active = false
            admission?.closeAdmission()
            admission?.socketRetirement(verifiedSockets.keys.toList())
            verifiedSockets.clear()
            calls.values.toList().also { calls.clear() }
        }
        cancelOn.execute {
            try {
                retiring.forEach { it.cancelNetwork() }
                retiring.forEach { it.retire() }
                pool.evictAll()
                admission?.retired()
                synchronized(monitor) { retirementReturned = true }
            } finally {
                retirement.complete(Unit)
            }
        }
        return cutOff
    }
}

private class PublicPreviewBody(private val upstream: ResponseBody, private val limit: Long) : ResponseBody() {
    private val bounded = object : ForwardingSource(upstream.source()) {
        private var remaining = limit

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (byteCount == 0L) return 0
            if (remaining == 0L) {
                if (super.read(Buffer(), 1) == -1L) return -1L
                throw IOException("The Playback object exceeded its size limit.")
            }
            return super.read(sink, minOf(byteCount, remaining)).also { count ->
                if (count > 0) remaining -= count
            }
        }
    }.buffer()

    init {
        if (upstream.contentLength() > limit) throw IOException("The Playback object exceeded its size limit.")
    }

    override fun contentType() = upstream.contentType()
    override fun contentLength() = upstream.contentLength()
    override fun source() = bounded
}

/** The Call interrupts a blocked read before retirement closes its source. */
private class OwnedBody(private val upstream: ResponseBody) : ResponseBody() {
    private val lock = Any()
    private val delegate = upstream.source()
    private var retired = false
    private val reader = object : ForwardingSource(delegate) {
        override fun read(sink: okio.Buffer, byteCount: Long): Long = synchronized(lock) {
            if (retired) throw inactive()
            super.read(sink, byteCount)
        }

        override fun close() = retire()
    }.buffer()

    fun retire() = synchronized(lock) {
        if (retired) return
        retired = true
        upstream.close()
    }

    override fun contentType() = upstream.contentType()
    override fun contentLength() = upstream.contentLength()
    override fun source() = reader
}

/** The permission is checked before consumption at the HTTP body boundary. */
private class PermittedBody(private val upstream: ResponseBody, permit: PlaybackBodyPermit, count: Long?) : ResponseBody() {
    private val reader = object : ForwardingSource(upstream.source()) {
        private var remaining = count

        override fun read(sink: okio.Buffer, byteCount: Long): Long {
            if (byteCount == 0L) return 0L
            if (remaining == 0L) return -1L
            permit.checkRead()
            val readSize = remaining?.let { minOf(it, byteCount) } ?: byteCount
            return super.read(sink, readSize).also { bytes ->
                if (bytes > 0) {
                    remaining = remaining?.minus(bytes)
                    permit.consumed(bytes)
                }
            }
        }
    }.buffer()

    override fun contentType() = upstream.contentType()
    override fun contentLength() = upstream.contentLength()
    override fun source() = reader
}

private fun Response.selected(name: String): List<String> = headers.values(name).take(8).map { it.take(256) }

private class ObservedBody(private val upstream: ResponseBody, evidence: PlaybackTransportEvidence,
    exchange: PlaybackExchange) : ResponseBody() {
    private val reader = object : ForwardingSource(upstream.source()) {
        override fun read(sink: okio.Buffer, byteCount: Long): Long {
            val read = evidence.beginBodyRead(exchange)
            var count: Long? = null
            try {
                return super.read(sink, byteCount).also { count = it }
            } finally {
                evidence.finishBodyRead(read, count)
            }
        }
    }.buffer()

    override fun contentType() = upstream.contentType()
    override fun contentLength() = upstream.contentLength()
    override fun source() = reader
}

private class LimitedErrorBody(private val upstream: ResponseBody) : ResponseBody() {
    private val reader = object : ForwardingSource(upstream.source()) {
        private var remaining = 64 * 1024L

        override fun read(sink: okio.Buffer, byteCount: Long): Long {
            if (remaining == 0L) return -1
            val count = super.read(sink, minOf(remaining, byteCount))
            if (count > 0) remaining -= count
            return count
        }
    }.buffer()

    override fun contentType() = upstream.contentType()
    override fun contentLength() = -1L
    override fun source(): BufferedSource = reader
}

private fun validatePartialResponse(request: Request, response: Response) {
    if (response.code != 206) return
    val requested = request.header("Range")?.let(rangeRequest::matchEntire)
    val delivered = response.header("Content-Range")?.let(rangeResponse::matchEntire)
    val start = delivered?.groupValues?.get(1)?.toLongOrNull()
    val end = delivered?.groupValues?.get(2)?.toLongOrNull()
    val total = delivered?.groupValues?.get(3)?.toLongOrNull()
    val requestedEnd = requested?.groupValues?.get(2)?.toLongOrNull()
    if (start == null || end == null || start > end || (total != null && end >= total) ||
        requested?.groupValues?.get(1)?.toLongOrNull() != start || (requestedEnd != null && end > requestedEnd)) {
        throw IOException("Invalid Playback Content-Range.")
    }
}

private val rangeRequest = Regex("bytes=([0-9]+)-([0-9]*)")
private val rangeResponse = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)")
private fun unsupportedSocket() = IOException("Playback requires a lawful bound HTTPS route.")
private fun inactive() = IOException("Playback transport no longer admits this work.")
