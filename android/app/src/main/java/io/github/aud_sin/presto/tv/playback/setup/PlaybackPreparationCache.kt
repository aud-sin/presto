package io.github.aud_sin.presto.tv.playback.setup

import io.github.aud_sin.presto.tv.measurement.DiscoveryFailure
import io.github.aud_sin.presto.tv.measurement.HlsManifest
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.PublicRequestFailure
import io.github.aud_sin.presto.tv.measurement.parseHlsManifest
import io.github.aud_sin.presto.tv.measurement.readPublicMetadata
import io.github.aud_sin.presto.tv.measurement.retryDeadline
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl

/** Bounded process memory for anonymous Playback metadata. Calls share the Main owner. */
internal class PlaybackPreparationCache(
    private val route: () -> Any?,
    private val now: () -> Instant = Instant::now,
    private val elapsedMs: () -> Long,
) {
    private data class Master(val route: Any?, val url: HttpUrl)
    private val bodies = PreparationMemory<Master, HttpReply>(24 * 1024 * 1024, { it.body.size }) {
        it.freshUntilUtc?.let { until -> until > now() } == true
    }
    private val masters = PreparationMemory<Master, SetupMaterialEvidence>(10) { fresh(it) }
    private val retryAfter = mutableMapOf<String, Instant>()

    fun fresh(evidence: SetupMaterialEvidence) = evidence.freshness?.current(now(), elapsedMs()) == true &&
        evidence.preparationRoute == route()

    suspend fun master(url: HttpUrl, previous: HlsManifest? = null, refresh: Boolean = false,
        read: suspend (HttpTask) -> HttpReply): SetupMaterialEvidence {
        val context = route()
        val evidence = masters.receive(Master(context, url), refresh) {
            var expiry: SetupMasterFreshness? = null
            val (body, effective) = readPublicMetadata(url, "master_playlist") { task ->
                receive(context, task, refresh, read).also { reply ->
                    expiry = reply.freshUntilUtc?.let {
                        SetupMasterFreshness(it, elapsedMs() + Duration.between(now(), it).toMillis())
                    }
                }
            }
            val manifest = withContext(Dispatchers.Default) { parseHlsManifest(body, effective, previous) }
            SetupMaterialEvidence(url, manifest, body,
                expiry.takeIf { context != null && route() == context && effective == url }, context)
        }
        if (context != route()) throw DiscoveryFailure("The Playback preparation network changed.")
        return evidence
    }

    private suspend fun receive(context: Any?, task: HttpTask, refresh: Boolean,
        read: suspend (HttpTask) -> HttpReply): HttpReply =
        bodies.receive(Master(context, task.url), refresh,
            retain = { context != null && it.transfer.outcome == Outcome.COMPLETE }) {
            val time = now()
            retryAfter.values.removeAll { it <= time }
            if (task.url.host in retryAfter) throw DiscoveryFailure("The media service requested a delay.",
                requestFailure = PublicRequestFailure.RATE_LIMITED)
            read(task).also { reply ->
                retryDeadline(reply.retryAfter, now())?.let { retryAfter[task.url.host] = it }
            }
        }
}

/** A cancelled leading demand releases the flight. A remaining waiter may then take ownership. */
internal class PreparationMemory<K, V>(
    private val capacity: Int,
    private val weight: (V) -> Int = { 1 },
    private val current: (V) -> Boolean,
) {
    private val saved = LinkedHashMap<K, V>(16, 0.75f, true)
    private val running = mutableMapOf<K, CompletableDeferred<V>>()
    private var size = 0

    suspend fun receive(key: K, refresh: Boolean = false, retain: (V) -> Boolean = { true },
        load: suspend () -> V): V {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!refresh) saved[key]?.let { value ->
                if (current(value)) return value
                saved.remove(key)
                size -= weight(value)
            }
            val pending = running[key]
            if (pending != null) {
                try {
                    return pending.await()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            val result = CompletableDeferred<V>()
            running[key] = result
            try {
                val value = load()
                currentCoroutineContext().ensureActive()
                saved.remove(key)?.let { size -= weight(it) }
                val bytes = weight(value)
                if (bytes in 1..capacity && current(value) && retain(value)) {
                    saved[key] = value
                    size += bytes
                    val oldest = saved.values.iterator()
                    while (size > capacity) {
                        size -= weight(oldest.next())
                        oldest.remove()
                    }
                }
                result.complete(value)
                return value
            } catch (failure: Throwable) {
                result.completeExceptionally(failure)
                throw failure
            } finally {
                running.remove(key)
            }
        }
    }
}
