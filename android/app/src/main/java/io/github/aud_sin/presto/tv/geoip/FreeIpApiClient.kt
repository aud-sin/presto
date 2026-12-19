package io.github.aud_sin.presto.tv.geoip

import java.io.IOException
import java.io.InterruptedIOException
import java.nio.charset.CharacterCodingException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer

internal enum class GeoIpFailure { HTTP, BODY_LIMIT, INVALID_RESPONSE, TRANSPORT, TIMEOUT }

internal sealed interface GeoIpOutcome {
    data class Success(val geography: GeoIpGeography) : GeoIpOutcome
    data class Failure(
        val category: GeoIpFailure,
        val status: Int? = null,
        val retryAfter: String? = null,
    ) : GeoIpOutcome
    data object Cancelled : GeoIpOutcome
}

internal fun interface GeoIpLookup {
    /** The start gate must approve and invoke the non-blocking enqueue operation atomically. */
    suspend fun lookup(address: GeoIpAddress, start: (() -> Unit) -> Boolean): GeoIpOutcome
}

internal class FreeIpApiClient private constructor(
    private val origin: HttpUrl,
    events: EventListener,
    private val bodyRead: (Long) -> Unit,
) : GeoIpLookup {
    constructor(events: EventListener = EventListener.NONE, bodyRead: (Long) -> Unit = {}) :
        this(HttpUrl.Builder().scheme("https").host("free.freeipapi.com").build(), events, bodyRead)

    private val http = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequests = 1 })
        .eventListener(events)
        .callTimeout(DEADLINE_MS, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // Prevent OkHttp's status-based follow-ups, including 503 with Retry-After: 0.
            if (response.code != 200) {
                val failure = HttpFailure(response.code, response.headers.values("Retry-After").singleOrNull())
                chain.call().cancel()
                response.close()
                throw failure
            }
            response
        }
        .build()

    override suspend fun lookup(address: GeoIpAddress, start: (() -> Unit) -> Boolean): GeoIpOutcome =
        withTimeoutOrNull(DEADLINE_MS) { exchange(address, start) }
            ?: GeoIpOutcome.Failure(GeoIpFailure.TIMEOUT)

    private suspend fun exchange(address: GeoIpAddress, start: (() -> Unit) -> Boolean): GeoIpOutcome {
        val finished = CompletableDeferred<Unit>()
        try {
            return awaitExchange(address, start, finished)
        } finally {
            // A cancelled waiter does not free the worker slot until the Call callback has retired.
            withContext(NonCancellable) { finished.await() }
        }
    }

    private suspend fun awaitExchange(address: GeoIpAddress, start: (() -> Unit) -> Boolean,
        finished: CompletableDeferred<Unit>): GeoIpOutcome = suspendCancellableCoroutine { continuation ->
            val url = origin.newBuilder().addPathSegments("api/v1/json").addPathSegment(address.text).build()
            val request = Request.Builder().url(url).header("User-Agent", "Presto/0.1.0").header("Accept", "application/json")
                .header("Accept-Encoding", "identity").get().build()
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            val started = start {
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DEADLINE_MS)
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        try {
                            continuation.resume(withDeadline(deadline, failure(e)))
                        } finally {
                            finished.complete(Unit)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val outcome = response.use {
                                try {
                                    if (continuation.isActive) decode(call, it, address) else GeoIpOutcome.Cancelled
                                } catch (error: IOException) {
                                    failure(error)
                                }
                            }
                            continuation.resume(withDeadline(deadline, outcome))
                        } finally {
                            finished.complete(Unit)
                        }
                    }
                })
            }
            if (!started) {
                finished.complete(Unit)
                continuation.resume(GeoIpOutcome.Cancelled)
            }
        }

    private fun decode(call: Call, response: Response, address: GeoIpAddress): GeoIpOutcome {
        val body = response.body
        val length = body.contentLength()
        if (length > MAX_BODY) {
            call.cancel()
            return GeoIpOutcome.Failure(GeoIpFailure.BODY_LIMIT)
        }
        if (response.header("Content-Encoding")?.equals("identity", ignoreCase = true) == false) {
            call.cancel()
            return invalidResponse()
        }
        val source = body.source()
        val bytes = Buffer()
        while (bytes.size < MAX_BODY) {
            val read = source.read(bytes, MAX_BODY - bytes.size)
            if (read == -1L) break
            bodyRead(read)
        }
        if (bytes.size == MAX_BODY && length != MAX_BODY) {
            // Without declared framing, confirming EOF would require reading beyond the limit.
            call.cancel()
            return GeoIpOutcome.Failure(GeoIpFailure.BODY_LIMIT)
        }
        val text = try {
            bytes.readByteArray().decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            return invalidResponse()
        }
        val json = strictGeoIpJson(text) ?: return invalidResponse()
        val returned = (json.opt("ipAddress") as? String)?.let(GeoIpAddress::parse)
        val family = when (val value = json.opt("ipVersion")) {
            4, 6 -> value as Int
            else -> return invalidResponse()
        }
        if (returned != address || returned.family != family) return invalidResponse()
        val countryCode = geoIpCountryCode(json.opt("countryCode")) ?: return invalidResponse()
        return GeoIpOutcome.Success(GeoIpGeography(
            countryCode,
            geoIpPlace(json.opt("countryName")),
            geoIpPlace(json.opt("regionName")),
            geoIpPlace(json.opt("cityName")),
            json.opt("isProxy") as? Boolean,
        ))
    }

    private fun withDeadline(deadline: Long, outcome: GeoIpOutcome) =
        if (System.nanoTime() - deadline >= 0) GeoIpOutcome.Failure(GeoIpFailure.TIMEOUT) else outcome

    private fun failure(error: IOException): GeoIpOutcome.Failure = when (error) {
        is HttpFailure -> GeoIpOutcome.Failure(GeoIpFailure.HTTP, error.status, error.retryAfter)
        is InterruptedIOException -> GeoIpOutcome.Failure(GeoIpFailure.TIMEOUT)
        else -> GeoIpOutcome.Failure(GeoIpFailure.TRANSPORT)
    }

    private fun invalidResponse() = GeoIpOutcome.Failure(GeoIpFailure.INVALID_RESPONSE)

    private class HttpFailure(val status: Int, val retryAfter: String?) : IOException()

    companion object {
        private const val DEADLINE_MS = 3_000L
        private const val MAX_BODY = 32 * 1024L
    }
}
