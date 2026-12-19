package io.github.aud_sin.presto.tv.network

import android.net.Network
import io.github.aud_sin.presto.tv.measurement.HttpPayload
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.SocketEvidence
import io.github.aud_sin.presto.tv.measurement.Transfer
import io.github.aud_sin.presto.tv.measurement.safeHeaders
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.UnknownHostException
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.SocketFactory
import kotlinx.coroutines.CompletableDeferred
import okhttp3.Call
import okhttp3.CacheControl
import okhttp3.Connection
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

internal const val HTTPS_TIMEOUT_MS = 8_000
internal const val HTTP_BODY_LIMIT = 64L * 1024

internal data class HttpsObservation(
    val target: Inet4Address,
    val local: String?,
    val peer: String?,
    val httpStatus: Int?,
    val tlsVerified: Boolean,
    val tlsVersion: String?,
    val sniHostname: String?,
    val httpHost: String?,
    val receivedBytes: Long,
    val tcpMs: Long?,
    val tlsMs: Long?,
    val headersMs: Long?,
    val firstBodyMs: Long?,
    val elapsedMs: Long,
    val failure: String?,
)

internal fun probeHttps(network: Network, url: HttpUrl, target: Inet4Address, control: ProbeControl): HttpsObservation {
    val transfer = httpsExchange(HttpTask(url, "diagnostics", HTTP_BODY_LIMIT, target),
        network.socketFactory, "selected_android_network", HTTP_BODY_LIMIT, HTTPS_TIMEOUT_MS, control).transfer
    return HttpsObservation(target, transfer.route.local, transfer.route.peer, transfer.status, transfer.tlsVerified,
        transfer.route.tlsVersion, transfer.route.sni, transfer.route.httpHost, transfer.bytes,
        transfer.tcpSeconds.millis(), transfer.tlsSeconds.millis(), transfer.headersSeconds.millis(),
        transfer.firstBodySeconds.millis(), transfer.totalSeconds.millis() ?: 0, transfer.detail)
}

internal fun httpsExchange(
    task: HttpTask,
    sockets: SocketFactory?,
    route: String,
    limit: Long,
    timeoutMs: Int,
    control: ProbeControl,
    validSource: (InetSocketAddress?) -> Boolean = { true },
    receive: (Int) -> Unit = {},
    clientBuilder: OkHttpClient.Builder = OkHttpClient.Builder(),
    defaultLookup: Dns = Dns.SYSTEM,
): HttpReply {
    val evidence = HttpsEvents(task.target, task.url.port, validSource)
    val expectedHost = if (task.url.port == 443) task.url.host else "${task.url.host}:${task.url.port}"
    var exchanges = 0
    var retryAfter: String? = null
    val client = clientBuilder
        .apply { if (sockets != null) socketFactory(sockets) }
        .proxy(Proxy.NO_PROXY)
        .dns { host ->
            if (host != task.url.host) throw UnknownHostException("Unexpected HTTPS hostname.")
            listOf(task.target ?: defaultIpv4(host, evidence.start, timeoutMs, control, defaultLookup))
        }
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .fastFallback(false)
        .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .eventListener(evidence)
        .addNetworkInterceptor { chain ->
            if (++exchanges > 1 || control.stopReason != null) throw ProtocolException("HTTPS exchange was stopped.")
            if (!evidence.tlsVerified || (task.target != null && !evidence.verifiedBinding)) {
                throw ProbeFailure("HTTPS connected peer or local route could not be verified.")
            }
            val host = chain.request().header("Host")
            if (host != expectedHost) throw ProbeFailure("HTTPS request did not retain the original HTTP Host.")
            evidence.httpHost = host
            val response = chain.proceed(chain.request())
            if (response.code == 429 || response.code == 503) {
                retryAfter = response.headers.values("Retry-After").singleOrNull()
            }
            // OkHttp can follow a 503 with Retry-After: 0 even when connection retries are off.
            if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
        }
        .build()
    val request = Request.Builder().url(task.url)
        .header("Accept-Encoding", "identity")
        .header("Connection", "close")
        .apply {
            task.origin?.let { header("Origin", it) }
            task.span?.let { header("Range", "bytes=${it.start}-${it.end}") }
            task.dnsMessage?.let {
                header("Accept", DNS_MEDIA_TYPE)
                post(it.toRequestBody(DNS_MEDIA_TYPE.toMediaType()))
            }
        }
        .build()
    val call = client.newCall(request)
    val payload = HttpPayload(task, limit, receive)
    var status: Int? = null
    var location: String? = null
    var headers = emptyMap<String, String>()
    var firstBody: Double? = null
    var detail: String? = null
    var freshUntilUtc: Instant? = null
    val start = System.nanoTime()
    evidence.start = start
    val outcome = try {
        control.during(call::cancel) {
            call.execute().use { response ->
                status = response.code
                val rawHeaders = response.headers.toMultimap().mapKeys { it.key.lowercase() }
                headers = safeHeaders(rawHeaders)
                location = response.header("Location")
                try {
                    payload.read(response.code, rawHeaders, response.body::byteStream) { firstBody = secondsSince(start) }
                        .also { read ->
                            if (read != Outcome.COMPLETE) call.cancel()
                            if (read == Outcome.COMPLETE && task.kind == "master_playlist" && evidence.tlsVerified) {
                                freshUntilUtc = masterResponseFreshness(response.headers, Instant.now(), System.nanoTime() - start)
                            }
                        }
                } catch (error: IOException) {
                    // Abort the socket before closing an unread body so it cannot be drained.
                    call.cancel()
                    throw error
                }
            }
        }
    } catch (error: IOException) {
        val classified = when (error) {
            is ProbeFailure -> if (evidence.tlsVerified && task.target != null && !evidence.verifiedBinding) {
                Outcome.ROUTE_UNVERIFIED to error.message
            } else {
                Outcome.INVALID_RESPONSE to error.message
            }
            is SSLPeerUnverifiedException -> Outcome.TLS_ERROR to "HTTPS hostname verification failed."
            is SSLException -> Outcome.TLS_ERROR to "HTTPS TLS handshake or certificate verification failed."
            is InterruptedIOException -> Outcome.TIMEOUT to "HTTPS timed out."
            else -> if (status == null) Outcome.NETWORK_ERROR to "The HTTPS connection failed."
                else Outcome.INCOMPLETE to "The connection ended before the response was complete."
        }
        detail = classified.second
        classified.first
    } finally {
        client.connectionPool.evictAll()
    }
    val stop = control.stopped
    return HttpReply(Transfer(
        hostname = task.url.host, outcome = if (stop == null) outcome else Outcome.INTERRUPTED,
        detail = stop?.reason ?: detail ?: payload.detail, route = SocketEvidence(
            route, socketAddress(evidence.local), socketAddress(evidence.peer), evidence.sniHostname,
            evidence.httpHost, evidence.tlsVersion, evidence.verifiedBinding,
        ),
        status = status, bytes = payload.bytes, expectedBytes = payload.expectedBytes,
        rangeResourceBytes = payload.rangeResourceBytes, tlsVerified = evidence.tlsVerified,
        tcpSeconds = evidence.tcpSeconds, tlsSeconds = evidence.tlsSeconds,
        headersSeconds = evidence.headersSeconds, firstBodySeconds = firstBody, totalSeconds = secondsSince(start),
        headers = headers,
    ), payload.body(), location, retryAfter, freshUntilUtc.takeIf { stop == null })
}

/** Use explicit HTTP freshness with conservative age and request duration, in memory only. */
internal fun masterResponseFreshness(headers: Headers, received: Instant, requestNanos: Long): Instant? {
    val policy = CacheControl.parse(headers)
    if (policy.noCache || policy.noStore || policy.maxAgeSeconds <= 0 || requestNanos < 0 ||
        headers.values("Vary").isNotEmpty() || headers.values("Set-Cookie").isNotEmpty()) return null
    val lifetimes = headers.values("Cache-Control").flatMap { it.split(',') }
        .filter { it.substringBefore('=').trim().equals("max-age", ignoreCase = true) }
    if (lifetimes.size != 1) return null
    val date = try {
        val field = headers.values("Date").singleOrNull() ?: return null
        ZonedDateTime.parse(field, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
    } catch (_: DateTimeParseException) {
        return null
    }
    val ages = headers.values("Age")
    val age = if (ages.isEmpty()) 0L
        else ages.singleOrNull()?.toLongOrNull()?.takeIf { it in 0..policy.maxAgeSeconds.toLong() } ?: return null
    val deadline = minOf(date.plusSeconds(policy.maxAgeSeconds.toLong()),
        received.plusSeconds(policy.maxAgeSeconds.toLong() - age).minusNanos(requestNanos))
    return deadline.takeIf { it > received }
}

private class HttpsEvents(
    private val target: InetAddress?,
    private val port: Int,
    private val validSource: (InetSocketAddress?) -> Boolean,
) : EventListener() {
    var start = 0L
    var tcpSeconds: Double? = null
        private set
    var tlsSeconds: Double? = null
        private set
    var headersSeconds: Double? = null
        private set
    var tlsVerified = false
        private set
    var verifiedBinding = false
        private set
    var tlsVersion: String? = null
        private set
    var sniHostname: String? = null
        private set
    var httpHost: String? = null
    var local: InetSocketAddress? = null
        private set
    var peer: InetSocketAddress? = null
        private set

    override fun secureConnectStart(call: Call) {
        tcpSeconds = secondsSince(start)
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        headersSeconds = secondsSince(start)
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        val socket = connection.socket()
        local = socket.localSocketAddress as? InetSocketAddress
        peer = socket.remoteSocketAddress as? InetSocketAddress
        val handshake = connection.handshake() ?: return
        tlsSeconds = secondsSince(start)
        tlsVerified = true
        verifiedBinding = target != null && peer?.address == target && peer?.port == port && validSource(local)
        tlsVersion = handshake.tlsVersion.javaName
        sniHostname = (socket as? SSLSocket)?.sslParameters?.serverNames
            ?.filterIsInstance<SNIHostName>()?.singleOrNull()?.asciiName
    }
}

private fun secondsSince(start: Long): Double = (System.nanoTime() - start) / 1_000_000_000.0
private fun Double?.millis(): Long? = this?.let { (it * 1000).toLong() }

private val defaultDnsSlot = Semaphore(1)
private val defaultDnsLock = Any()
private var outstandingLookup: DefaultDnsLookup? = null

internal enum class DefaultDnsExit { RETURNED, NOT_STARTED }

internal class DefaultDnsLookup(val owner: DefaultDnsOwner) {
    private val exit = CompletableDeferred<DefaultDnsExit>()

    suspend fun awaitExit(): DefaultDnsExit = exit.await()

    internal fun complete(outcome: DefaultDnsExit) {
        exit.complete(outcome)
    }
}

internal fun outstandingDefaultDns(): DefaultDnsLookup? = synchronized(defaultDnsLock) { outstandingLookup }

private fun defaultIpv4(host: String, start: Long, timeoutMs: Int, control: ProbeControl, resolver: Dns): Inet4Address {
    val work = DefaultDnsLookup(control.defaultDnsOwner)
    synchronized(defaultDnsLock) {
        if (!defaultDnsSlot.tryAcquire()) throw UnknownHostException("The default resolver is still busy.")
        outstandingLookup = work
    }
    val lookup = try {
        FutureTask {
            try {
                resolver.lookup(host).filterIsInstance<Inet4Address>().firstOrNull { it.isPublicProbePeer() }
            } finally {
                releaseDefaultDnsSlot(work, DefaultDnsExit.RETURNED)
            }
        }.also {
            Thread(it, "Presto default DNS").apply { isDaemon = true }.start()
        }
    } catch (failure: Throwable) {
        releaseDefaultDnsSlot(work, DefaultDnsExit.NOT_STARTED)
        throw failure
    }
    // An Android system lookup may outlast this call. Only one can be outstanding.
    while (control.stopped == null) {
        val remaining = timeoutMs - elapsedMs(start)
        if (remaining <= 0) break
        try {
            return lookup.get(minOf(100, remaining), TimeUnit.MILLISECONDS)
                ?: throw UnknownHostException("No usable default-route IPv4 address.")
        } catch (_: TimeoutException) {
            continue
        } catch (_: ExecutionException) {
            throw UnknownHostException("The default resolver failed.")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            break
        }
    }
    throw InterruptedIOException("The default DNS lookup was stopped.")
}

private fun releaseDefaultDnsSlot(work: DefaultDnsLookup, outcome: DefaultDnsExit) {
    synchronized(defaultDnsLock) {
        outstandingLookup = null
        defaultDnsSlot.release()
    }
    work.complete(outcome)
}
