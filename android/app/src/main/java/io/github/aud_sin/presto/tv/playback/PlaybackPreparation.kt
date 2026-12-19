package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpPayload
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.SocketEvidence
import io.github.aud_sin.presto.tv.measurement.Transfer
import io.github.aud_sin.presto.tv.measurement.appleAsset
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.StopKind
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.time.Instant
import io.github.aud_sin.presto.tv.network.masterResponseFreshness
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Request
import okhttp3.Interceptor
import okio.Buffer
import io.github.aud_sin.presto.tv.playback.setup.SETUP_AUDIO_MAP

internal class PlaybackRequestDeadline : IOException("The controlled request deadline elapsed.")

internal enum class PlaybackPreparationFailure(val outcome: Outcome) {
    CALL_DEADLINE(Outcome.TIMEOUT),
    WINDOW_DEADLINE(Outcome.TIMEOUT),
    READ_TIMEOUT(Outcome.TIMEOUT),
    PRE_RESPONSE_TIMEOUT(Outcome.TIMEOUT),
    CONNECTION_INTERRUPTION(Outcome.NETWORK_ERROR),
    INCOMPLETE_RESPONSE(Outcome.INCOMPLETE),
    ADMISSION_REFUSAL(Outcome.BUDGET_LIMITED),
    CANCELLED(Outcome.INTERRUPTED),
    IO_UNCLASSIFIED(Outcome.NETWORK_ERROR),
}

internal class PlaybackPreparationResult(
    val reply: HttpReply,
    val callStartedMs: Long?,
    val callFinishedMs: Long?,
    val failure: PlaybackPreparationFailure?,
)

/** Read one metadata Call. Report only bounded observations and fixed failure categories. */
internal fun readPlaybackPreparation(
    task: HttpTask,
    control: ProbeControl,
    timeoutMs: Int,
    elapsedMs: () -> Long,
    cancelOn: Executor,
    stopFailure: () -> PlaybackPreparationFailure?,
    transportRoute: String = "playback_bound_client",
    newCall: (Request) -> Call,
): PlaybackPreparationResult {
    require(appleAsset(task.url) != null && task.keepBody && task.dnsMessage == null &&
        (task.span == null || task.kind == SETUP_AUDIO_MAP && task.span.length <= task.cap))
    val request = Request.Builder().url(task.url).apply {
        task.origin?.let { header("Origin", it) }
        task.span?.let { header("Range", "bytes=${it.start}-${it.end}") }
    }.build()
    val buffer = Buffer()
    val route = SocketEvidence(transportRoute)
    var call: Call? = null
    var startedMs: Long? = null
    var expiresNanos: Long? = null
    var finishedMs: Long?
    var status: Int? = null
    var tlsVerified = false
    var readingBody = false
    var failure: PlaybackPreparationFailure? = null
    fun transfer(outcome: Outcome) = Transfer(task.url.host, outcome, route = route, status = status,
        bytes = buffer.size, tlsVerified = tlsVerified)

    val reply = try {
        val active = newCall(request).also { call = it }
        val timeout = active.timeout().timeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
        control.during({ cancelOn.execute(active::cancel) }) {
            startedMs = elapsedMs()
            val startNanos = System.nanoTime()
            val requestedNanos = startNanos + timeout.timeoutNanos()
            expiresNanos = if (timeout.hasDeadline() && timeout.deadlineNanoTime() - requestedNanos < 0) {
                timeout.deadlineNanoTime()
            } else requestedNanos
            active.execute().use { response ->
                status = response.code
                tlsVerified = response.handshake != null
                fun freshness() = if (tlsVerified) masterResponseFreshness(response.headers, Instant.now(),
                    System.nanoTime() - startNanos) else null
                if (task.span != null) {
                    readingBody = true
                    val payload = HttpPayload(task, task.cap) {}
                    val outcome = try {
                        payload.read(response.code, response.headers.toMultimap().mapKeys { it.key.lowercase() },
                            response.body::byteStream)
                    } finally {
                        buffer.write(payload.body())
                    }
                    return@use HttpReply(transfer(outcome),
                        if (outcome == Outcome.COMPLETE) buffer.readByteArray() else byteArrayOf(),
                        retryAfter = response.header("Retry-After"),
                        freshUntilUtc = freshness().takeIf { outcome == Outcome.COMPLETE })
                }
                var outcome = Outcome.HTTP_ERROR
                if (response.code == 200) {
                    readingBody = true
                    val declaredLength = response.body.contentLength()
                    val source = response.body.source()
                    while (buffer.size <= task.cap) {
                        val count = source.read(buffer, minOf(8_192, task.cap + 1 - buffer.size))
                        if (count == -1L) break
                        if (count == 0L) throw IOException("The metadata body did not make progress.")
                    }
                    outcome = when {
                        buffer.size > task.cap -> {
                            active.cancel()
                            Outcome.PAYLOAD_LIMIT
                        }
                        declaredLength >= 0L && buffer.size != declaredLength -> {
                            failure = PlaybackPreparationFailure.INCOMPLETE_RESPONSE
                            Outcome.INCOMPLETE
                        }
                        else -> Outcome.COMPLETE
                    }
                }
                HttpReply(transfer(outcome), if (outcome == Outcome.COMPLETE) buffer.readByteArray() else byteArrayOf(),
                    response.header("Location"), response.header("Retry-After"),
                    freshness().takeIf { outcome == Outcome.COMPLETE })
            }
        }
    } catch (error: IOException) {
        val classified = stopFailure() ?: when (control.stopped?.kind) {
            StopKind.DEADLINE -> PlaybackPreparationFailure.WINDOW_DEADLINE
            null -> preparationIoFailure(error, call, startedMs != null, expiresNanos, readingBody)
            else -> PlaybackPreparationFailure.CANCELLED
        }
        failure = classified
        HttpReply(transfer(classified.outcome))
    } finally {
        // Capture the Call boundary before retiring it. Retirement cancels even completed Calls.
        finishedMs = startedMs?.let { elapsedMs() }
        call?.cancel()
    }
    return PlaybackPreparationResult(reply, startedMs, finishedMs, failure)
}

private fun preparationIoFailure(error: IOException, call: Call?, started: Boolean, expiresNanos: Long?,
    readingBody: Boolean): PlaybackPreparationFailure = when {
    error is PlaybackRequestDeadline -> PlaybackPreparationFailure.CALL_DEADLINE
    !started -> PlaybackPreparationFailure.ADMISSION_REFUSAL
    error is InterruptedIOException && error !is SocketTimeoutException && call?.isCanceled() == true &&
        expiresNanos != null && System.nanoTime() - expiresNanos >= 0 -> PlaybackPreparationFailure.CALL_DEADLINE
    call?.isCanceled() == true -> PlaybackPreparationFailure.CANCELLED
    error is SocketTimeoutException -> if (readingBody) PlaybackPreparationFailure.READ_TIMEOUT
        else PlaybackPreparationFailure.PRE_RESPONSE_TIMEOUT
    // OkHttp 5.3.2 reports premature HTTP body EOF with this fixed ProtocolException message.
    readingBody && (error is EOFException || error is ProtocolException && error.message == "unexpected end of stream") ->
        PlaybackPreparationFailure.INCOMPLETE_RESPONSE
    error is SocketException || error is EOFException -> PlaybackPreparationFailure.CONNECTION_INTERRUPTION
    else -> PlaybackPreparationFailure.IO_UNCLASSIFIED
}

/** Give immediate service retries a short backoff and let the preparation owner schedule them. */
internal fun preparationServiceResponse(chain: Interceptor.Chain): okhttp3.Response {
    val response = chain.proceed(chain.request())
    return if (response.code == 503 && response.header("Retry-After")?.toLongOrNull() == 0L) {
        response.newBuilder().header("Retry-After", "1").build()
    } else response
}
