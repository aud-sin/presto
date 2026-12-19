package io.github.aud_sin.presto.tv.playback.artwork

import io.github.aud_sin.presto.tv.measurement.ArtworkMetadata
import io.github.aud_sin.presto.tv.measurement.ArtworkRepresentation
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.Executor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.asStateFlow

internal data class ArtworkIdentity(val programmeId: String, val previewId: String? = null)

internal data class ArtworkRequest(
    val identity: ArtworkIdentity,
    val reference: ArtworkMetadata.Usable,
    val representation: ArtworkRepresentation,
    val displayWidth: Int,
) {
    init {
        require(reference.source == representation.source && displayWidth in 0..representation.width)
        require((identity.previewId == null) == (representation == ArtworkRepresentation.POSTER))
    }
}

internal enum class ArtworkPriority { BACKGROUND, VISIBLE, NEARBY, PRELOAD }

internal sealed interface ArtworkResult<out T> {
    data object Pending : ArtworkResult<Nothing>
    data object Prepared : ArtworkResult<Nothing>
    class Failed : ArtworkResult<Nothing>
    data object Withdrawn : ArtworkResult<Nothing>
    data class Ready<T>(val image: T) : ArtworkResult<T>
}

internal data class ArtworkResponse<T>(val image: T, val bytes: Int, val freshUntilMs: Long?)

internal data class ArtworkCessation(
    val admissionClosed: Boolean,
    val demandCount: Int,
    val queuedCount: Int,
    val workers: Int,
    val cancellationRequested: Int,
    val reusableBytes: Int,
) {
    val workStopped get() = workers == 0 && queuedCount == 0
    val activeResourcesReleased get() = workStopped && demandCount == 0
    val resourcesReleased get() = activeResourcesReleased && reusableBytes == 0
}

internal data class ScopedArtworkCessation(
    val admissionRevision: Any,
    val owned: ArtworkCessation,
    val otherWorkers: Int,
    val releaseFailed: Boolean,
    val otherReleaseFailed: Boolean,
) {
    val activeResourcesReleased get() = owned.activeResourcesReleased && !releaseFailed
}

/** The transport installs a cancellation hook. Only the worker's return confirms cessation. */
internal class ArtworkCancellation {
    @Volatile var requested = false
        private set
    private var cancelCall: (() -> Unit)? = null

    @Synchronized
    fun attach(cancel: () -> Unit) {
        if (requested) cancel() else cancelCall = cancel
    }

    @Synchronized
    fun detach() {
        cancelCall = null
    }

    @Synchronized
    fun request() {
        requested = true
        cancelCall?.invoke()
    }
}

/** Process-local workers shared across visits and serialised across Setup admissions. */
internal class ArtworkLoader<T>(
    private val executor: Executor,
    private val nowMs: () -> Long,
    private val discardUnpublished: (T) -> Unit = {},
    private val fetchEncoded: ((ArtworkRequest, ArtworkCancellation) -> Boolean)? = null,
    private val retireConnections: () -> Unit = {},
    private val fetch: (ArtworkRequest, ArtworkCancellation) -> ArtworkResponse<T>?,
) {
    private val lock = Any()
    private var admission: Admission? = null
    private val leases = mutableSetOf<Lease>()
    private val pending = linkedMapOf<ArtworkRequest, Work>()
    private val running = mutableSetOf<Work>()
    private val cache = LinkedHashMap<ArtworkRequest, ArtworkResponse<T>>(16, 0.75f, true)
    private var cacheBytes = 0
    private var unconfirmedRelease: Any? = null

    fun open(suspended: Boolean = false): Admission = synchronized(lock) {
        check(admission == null)
        Admission(suspended).also { admission = it }
    }

    fun cessation(): ArtworkCessation = synchronized(lock) {
        ArtworkCessation(admission?.demandGeneration?.value == null, leases.size, pending.size, running.size,
            running.count { it.cancellation.requested }, cacheBytes)
    }

    inner class Admission internal constructor(suspended: Boolean) : Closeable {
        private val generation = MutableStateFlow<Any?>(if (suspended) null else Any())
        val demandGeneration = generation.asStateFlow()
        private val identity = Any()
        private var revision = Any()
        private var releaseFailed = false

        fun suspendDemand() = synchronized(lock) {
            if (admission === this && generation.value != null) {
                generation.value = null
                revision = Any()
                leases.toList().forEach { it.withdraw() }
                purgeExpired()
            }
        }

        fun resumeDemand() = synchronized(lock) {
            if (admission === this && generation.value == null) {
                revision = Any()
                generation.value = Any()
            }
        }

        fun cessation(): ScopedArtworkCessation = synchronized(lock) {
            val workers = running.filter { it.owner === this }
            val current = admission === this
            ScopedArtworkCessation(revision, ArtworkCessation(!current || generation.value == null,
                if (current) leases.size else 0, pending.values.count { it.owner === this }, workers.size,
                workers.count { it.cancellation.requested }, if (current) cacheBytes else 0),
                running.size - workers.size, releaseFailed, unconfirmedRelease?.let { it !== identity } == true)
        }

        /** A closed admission can still own fetch or decode work until the worker returns. */
        suspend fun awaitWithdrawnWorkers() {
            val retiring = synchronized(lock) { running.filter { it.cancellation.requested }.map { it.exit } }
            for (worker in retiring) worker.await()
            withContext(Dispatchers.IO) { retireConnections() }
        }

        internal fun receiveReleaseFailure() {
            releaseFailed = true
            if (unconfirmedRelease == null) unconfirmedRelease = identity
        }

        fun demand(request: ArtworkRequest, priority: ArtworkPriority): Lease? = synchronized(lock) {
            if (admission !== this || generation.value == null || leases.size >= MAX_CONSUMERS) return@synchronized null
            purgeExpired()
            revision = Any()
            val lease = Lease(priority)
            leases += lease
            val reused = cache[request]
            if (reused != null) {
                lease.state.value = ArtworkResult.Ready(reused.image)
            } else {
                val work = running.firstOrNull {
                    it.owner === this && it.request == request && !it.cancellation.requested
                } ?: pending.getOrPut(request) { Work(this, request) }
                lease.work = work
                work.consumers += lease
                schedule()
            }
            lease
        }

        override fun close() = synchronized(lock) {
            if (admission === this) {
                admission = null
                generation.value = null
                revision = Any()
                leases.toList().forEach { it.withdraw() }
                cache.clear()
                cacheBytes = 0
            }
        }
    }

    inner class Lease internal constructor(internal var priority: ArtworkPriority) : Closeable {
        internal val state = MutableStateFlow<ArtworkResult<T>>(ArtworkResult.Pending)
        val result = state.asStateFlow()
        internal var work: Work? = null

        fun prioritise(priority: ArtworkPriority) = synchronized(lock) {
            this.priority = priority
        }

        override fun close() = synchronized(lock) { withdraw() }

        internal fun withdraw() {
            if (!leases.remove(this)) return
            state.value = ArtworkResult.Withdrawn
            work?.let {
                it.consumers.remove(this)
                if (it.consumers.isEmpty()) {
                    if (!pending.remove(it.request, it)) it.cancellation.request()
                }
            }
            work = null
        }
    }

    internal inner class Work(val owner: Admission, val request: ArtworkRequest) {
        val cancellation = ArtworkCancellation()
        val exit = CompletableDeferred<Unit>()
        val consumers = mutableSetOf<Lease>()
        val priority get() = consumers.minOf { it.priority }
    }

    private fun schedule() {
        while (running.size < MAX_WORKERS) {
            val next = pending.values.filter { queued -> running.none { it.request == queued.request } }
                .minByOrNull { it.priority } ?: return
            pending.remove(next.request)
            running += next
            executor.execute { run(next) }
        }
    }

    private fun run(work: Work) {
        var response: ArtworkResponse<T>? = null
        var prepared = false
        try {
            if (!work.cancellation.requested) {
                if (work.request.displayWidth == 0) prepared = fetchEncoded?.invoke(work.request, work.cancellation) == true
                else response = fetch(work.request, work.cancellation)
            }
        } catch (_: IOException) {
            // Request details are private and the consumer receives a bounded failure state.
        } finally {
            val received = response
            synchronized(lock) {
                try {
                    if (!work.cancellation.requested && work.consumers.isNotEmpty()) {
                        if (received != null) remember(work.request, received)
                        for (lease in work.consumers) {
                            if (lease in leases && lease.work === work) {
                                lease.work = null
                                lease.state.value = when {
                                    received != null -> ArtworkResult.Ready(received.image)
                                    prepared -> ArtworkResult.Prepared
                                    else -> ArtworkResult.Failed()
                                }
                            }
                        }
                        work.consumers.clear()
                    } else if (received != null) {
                        discardUnpublished(received.image)
                    }
                } catch (failure: RuntimeException) {
                    work.owner.receiveReleaseFailure()
                    throw failure
                } finally {
                    running.remove(work)
                    try {
                        schedule()
                    } finally {
                        work.exit.complete(Unit)
                    }
                }
            }
        }
    }

    private fun purgeExpired() {
        val now = nowMs()
        cache.values.removeAll {
            val expired = (it.freshUntilMs ?: 0L) <= now
            if (expired) cacheBytes -= it.bytes
            expired
        }
    }

    private fun remember(request: ArtworkRequest, response: ArtworkResponse<T>) {
        purgeExpired()
        if (response.bytes !in 1..MAX_CACHE_BYTES || (response.freshUntilMs ?: 0L) <= nowMs()) return
        cache.put(request, response)?.let { cacheBytes -= it.bytes }
        cacheBytes += response.bytes
        while (cacheBytes > MAX_CACHE_BYTES) {
            val first = cache.entries.iterator()
            cacheBytes -= first.next().value.bytes
            first.remove()
        }
    }

    private companion object {
        const val MAX_WORKERS = 2
        const val MAX_CONSUMERS = 24
        const val MAX_CACHE_BYTES = 12 * 1024 * 1024
    }
}
