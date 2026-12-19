package io.github.aud_sin.presto.tv.playback

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.BackgroundExecutor
import androidx.media3.common.util.NetworkTypeObserver
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal enum class PlaybackMeterFailure { EXPIRED, REJECTED, FAILED }

internal class PlaybackMeterAdmissionException(val reason: PlaybackMeterFailure) :
    IllegalStateException("Playback Meter initialisation ${reason.name.lowercase()}.")

@androidx.annotation.OptIn(UnstableApi::class)
internal fun playbackMeterAdmission(context: Context, upstreamDeadlineMs: Long = Long.MAX_VALUE,
    onConstructed: ((Long) -> Unit)? = null):
    PlaybackMeterAdmission<DefaultBandwidthMeter> {
    val deadline = minOf(SystemClock.elapsedRealtime() + 2_000, upstreamDeadlineMs)
    val (app, executor) = try {
        context.applicationContext to BackgroundExecutor.get()
    } catch (_: Exception) {
        throw PlaybackMeterAdmissionException(PlaybackMeterFailure.FAILED)
    }
    return PlaybackMeterAdmission(executor, SystemClock::elapsedRealtime, deadline, acquire = {
        val observer = NetworkTypeObserver.getInstance(app)
        PlaybackMeterObserver({ observer.networkType != C.NETWORK_TYPE_UNKNOWN }) { observer.register(it, executor) }
    }) {
        DefaultBandwidthMeter.Builder(app).setResetOnNetworkTypeChange(false).build().also {
            onConstructed?.invoke(SystemClock.elapsedRealtime())
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackMeterObserver(
    val known: () -> Boolean,
    val register: (NetworkTypeObserver.Listener) -> Unit,
)

/** One request, consumed by its Main owner. Native work can outlive the delivery right. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackMeterAdmission<T : Any>(
    private val executor: Executor,
    private val now: () -> Long,
    private val deadline: Long,
    private val acquire: () -> PlaybackMeterObserver,
    private val build: () -> T,
) {
    private val lock = Any()
    private var started = false
    private var closed = false
    private var work = 0
    private var receiver: CancellableContinuation<Unit>? = null
    private var waiting: NetworkTypeObserver.Listener? = null
    private var result: Result<T>? = null

    fun retired(): Boolean = synchronized(lock) { closed && work == 0 }

    fun cancel() {
        val cancelled = synchronized(lock) {
            closed = true
            waiting = null
            result = null
            receiver.also { receiver = null }
        }
        cancelled?.resume(Unit)
    }

    suspend fun receive(qualified: suspend () -> Boolean): T? {
        synchronized(lock) {
            check(!started)
            started = true
        }
        try {
            val accepted = withTimeoutOrNull(deadline - now()) {
                awaitCandidate()
                currentCoroutineContext().ensureActive()
                if (now() >= deadline) expired()
                !synchronized(lock) { closed } && qualified()
            } ?: expired()
            currentCoroutineContext().ensureActive()
            if (!accepted) return null
            return synchronized(lock) {
                if (closed) return null
                if (now() >= deadline) expired()
                checkNotNull(result).getOrThrow()
            }
        } finally {
            cancel()
        }
    }

    private suspend fun awaitCandidate() = suspendCancellableCoroutine<Unit> { continuation ->
        continuation.invokeOnCancellation { cancel() }
        val registered = synchronized(lock) {
            if (closed) false else {
                receiver = continuation
                true
            }
        }
        if (registered) {
            submit {
                val observer = acquire()
                // This task also settles the queue position behind native Observer initialisation.
                submit(afterAcquisition = true) { checkNetwork(observer) }
            }
        } else {
            continuation.resume(Unit)
        }
    }

    private fun checkNetwork(observer: PlaybackMeterObserver) {
        // Notifications trigger a fresh check here, on the qualified Executor.
        if (observer.known()) {
            if (synchronized(lock) { pending() }) complete(Result.success(build()))
        } else {
            val listener = synchronized(lock) {
                if (!pending() || waiting != null) return
                NetworkTypeObserver.Listener { if (reserveWork()) runWork { checkNetwork(observer) } }
                    .also { waiting = it }
            }
            observer.register(listener)
        }
    }

    private fun submit(afterAcquisition: Boolean = false, task: () -> Unit) {
        if (!reserveWork(afterAcquisition)) return
        try {
            executor.execute { runWork(task) }
        } catch (failure: Exception) {
            try {
                fail(failure)
            } finally {
                finishWork()
            }
        }
    }

    private fun reserveWork(afterAcquisition: Boolean = false): Boolean = synchronized(lock) {
        if (!afterAcquisition && !pending()) return false
        work++
        true
    }

    private fun pending() = !closed && result == null && now() < deadline

    private fun runWork(task: () -> Unit) {
        try {
            if (synchronized(lock) { pending() }) task()
        } catch (failure: Exception) {
            fail(failure)
        } finally {
            finishWork()
        }
    }

    private fun finishWork() {
        synchronized(lock) { work-- }
    }

    private fun complete(value: Result<T>) {
        val confirmed = synchronized(lock) {
            if (!pending()) return
            result = value
            waiting = null
            receiver.also { receiver = null }
        }
        confirmed?.resume(Unit)
    }

    private fun fail(failure: Exception) {
        val reason = if (failure is RejectedExecutionException) PlaybackMeterFailure.REJECTED else PlaybackMeterFailure.FAILED
        complete(Result.failure(PlaybackMeterAdmissionException(reason)))
    }

    private fun expired(): Nothing = throw PlaybackMeterAdmissionException(PlaybackMeterFailure.EXPIRED)
}
