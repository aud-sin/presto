package io.github.aud_sin.presto.tv.playback.artwork

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import java.io.IOException
import java.time.Instant
import io.github.aud_sin.presto.tv.measurement.retryDeadline
import io.github.aud_sin.presto.tv.playback.preparationServiceResponse
import okhttp3.HttpUrl
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import okhttp3.CacheControl
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import okio.BufferedSource

/** Private, ordinary HTTPS traffic on Android's default route. */
internal fun openArtworkLoader(): ArtworkLoader<Bitmap> {
    val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .fastFallback(false)
        .addNetworkInterceptor(::preparationServiceResponse)
        .connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
        .callTimeout(12, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()
    val encoded = EncodedArtwork()
    fun receive(request: ArtworkRequest, cancellation: ArtworkCancellation): ArtworkResponse<ByteArray>? {
        val url = checkNotNull(request.reference.url(request.representation))
        return encoded.receive(url, cancellation) {
            fetchArtwork(client, url, cancellation, encoded)
        }
    }
    return ArtworkLoader(Dispatchers.IO.asExecutor(), SystemClock::elapsedRealtime, Bitmap::recycle,
        fetchEncoded = { request, cancellation -> receive(request, cancellation) != null },
        retireConnections = { client.connectionPool.evictAll() }) { request, cancellation ->
        val response = receive(request, cancellation) ?: return@ArtworkLoader null
        val bitmap = decodeArtwork(response.image, request, cancellation) ?: return@ArtworkLoader null
        ArtworkResponse(bitmap, bitmap.allocationByteCount, response.freshUntilMs)
    }
}

private fun fetchArtwork(client: OkHttpClient, url: HttpUrl, cancellation: ArtworkCancellation,
    encoded: EncodedArtwork): ArtworkResponse<ByteArray>? {
    if (encoded.limited()) return null
    val call = client.newCall(Request.Builder().url(url).header("Accept", "image/jpeg").build())
    val started = SystemClock.elapsedRealtime()
    cancellation.attach(call::cancel)
    return try {
        call.execute().use { response ->
            encoded.defer(response.header("Retry-After"))
            if (response.code != 200 || cancellation.requested) return@use null
            val received = SystemClock.elapsedRealtime()
            val freshFor = artworkFreshnessMs(response.headers, System.currentTimeMillis(), received - started)
            val body = response.body
            val type = body.contentType()
            if (type?.type != "image" || type.subtype != "jpeg") return@use null
            val bytes = readArtworkBody(body.source(), body.contentLength(), cancellation) ?: return@use null
            ArtworkResponse(bytes, bytes.size, freshFor?.let { received + it })
        }
    } finally {
        cancellation.detach()
    }
}

internal fun readArtworkBody(source: BufferedSource, length: Long, cancellation: ArtworkCancellation): ByteArray? {
    if (length > MAX_ENCODED_BYTES) return null
    val buffer = Buffer()
    while (!cancellation.requested) {
        val remaining = MAX_ENCODED_BYTES + 1 - buffer.size
        if (source.read(buffer, minOf(32 * 1024L, remaining)) == -1L) break
        if (buffer.size > MAX_ENCODED_BYTES) throw IOException("Artwork exceeds the response size limit.")
    }
    return if (cancellation.requested || length >= 0 && length != buffer.size) null else buffer.readByteArray()
}

/** Use only explicitly fresh, unvaried responses for memory reuse. */
internal fun artworkFreshnessMs(headers: Headers, receivedWallMs: Long, responseDelayMs: Long): Long? {
    val controls = CacheControl.parse(headers)
    if (controls.noCache || controls.noStore || controls.maxAgeSeconds < 0 ||
        headers.values("Vary").isNotEmpty() || headers.values("Set-Cookie").isNotEmpty() ||
        headers.values("Cache-Control").size != 1 ||
        Regex("""(?i)(?:^|,)\s*max-age\s*=""").findAll(headers["Cache-Control"].orEmpty()).count() != 1
    ) return null
    val date = headers.getDate("Date")?.time ?: return null
    if (headers.values("Date").size != 1 || headers.values("Age").size > 1 || date > receivedWallMs) return null
    val ageSeconds = headers["Age"]?.let { it.toLongOrNull()?.takeIf { age -> age in 0..Int.MAX_VALUE } ?: return null } ?: 0
    val ageMs = maxOf(receivedWallMs - date, ageSeconds * 1000L + responseDelayMs)
    val remainingFreshness = controls.maxAgeSeconds * 1000L - ageMs
    return remainingFreshness.takeIf { it > 0 }?.coerceAtMost(MAX_MEMORY_FRESHNESS_MS)
}

private fun decodeArtwork(bytes: ByteArray, request: ArtworkRequest, cancellation: ArtworkCancellation): Bitmap? {
    if (bytes.size < 4 || bytes[0] != 0xff.toByte() || bytes[1] != 0xd8.toByte() ||
        bytes[bytes.lastIndex - 1] != 0xff.toByte() || bytes.last() != 0xd9.toByte()) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val width = bounds.outWidth
    val height = bounds.outHeight
    if (width !in 1..4096 || height !in 1..4096 || width * height > MAX_SOURCE_PIXELS ||
        kotlin.math.abs(width.toDouble() / height / (request.representation.width.toDouble() / request.representation.height) - 1) > 0.02 ||
        cancellation.requested) return null
    var sample = 1
    while (width / (sample * 2) >= (request.displayWidth * 3 / 4).coerceAtLeast(1)) sample *= 2
    val options = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.let {
        if (cancellation.requested) {
            it.recycle()
            null
        } else it
    }
}

private const val MAX_ENCODED_BYTES = 5L * 1024 * 1024
private const val MAX_SOURCE_PIXELS = 4 * 1024 * 1024
private const val MAX_MEMORY_FRESHNESS_MS = 15L * 60 * 1000

/** Store encoded representations across Setup visits and decode only for display leases. */
private class EncodedArtwork {
    private val locks = Array(16) { Any() }
    private val saved = LinkedHashMap<HttpUrl, ArtworkResponse<ByteArray>>(16, 0.75f, true)
    private var size = 0
    private var retryAt: Instant? = null

    fun receive(url: HttpUrl, cancellation: ArtworkCancellation,
        fetch: () -> ArtworkResponse<ByteArray>?): ArtworkResponse<ByteArray>? =
        synchronized(locks[(url.hashCode() and Int.MAX_VALUE) % locks.size]) {
            if (cancellation.requested) return@synchronized null
            fresh(url)?.let { return@synchronized it }
            fetch()?.also { if (!cancellation.requested) remember(url, it) }
        }

    @Synchronized
    fun limited() = retryAt?.isAfter(Instant.now()) == true

    @Synchronized
    fun defer(header: String?) {
        retryDeadline(header, Instant.now())?.let { retryAt = maxOf(retryAt ?: it, it) }
    }

    @Synchronized
    private fun fresh(url: HttpUrl): ArtworkResponse<ByteArray>? {
        val now = SystemClock.elapsedRealtime()
        saved.values.removeAll {
            val expired = (it.freshUntilMs ?: 0) <= now
            if (expired) size -= it.bytes
            expired
        }
        return saved[url]
    }

    @Synchronized
    private fun remember(url: HttpUrl, response: ArtworkResponse<ByteArray>) {
        if ((response.freshUntilMs ?: 0) <= SystemClock.elapsedRealtime()) return
        saved.put(url, response)?.let { size -= it.bytes }
        size += response.bytes
        val oldest = saved.values.iterator()
        while (size > 20 * 1024 * 1024) {
            size -= oldest.next().bytes
            oldest.remove()
        }
    }
}
