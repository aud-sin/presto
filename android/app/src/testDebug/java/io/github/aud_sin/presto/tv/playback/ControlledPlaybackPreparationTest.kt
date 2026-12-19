package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.network.ProbeControl
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ControlledPlaybackPreparationTest {
    private val catalogue = "https://uts-api.itunes.apple.com/catalogue?token=private-fixture".toHttpUrl()
    private val task = HttpTask(catalogue, "catalogue", 1_000, keepBody = true)
    private var now = 0L

    @Test fun catalogueCompletesAcrossMultipleReadsWithinTheNewDeadline() {
        val control = ProbeControl()
        now = 100
        var reads = 0
        val completed = read(control) { request ->
            assertEquals(TimeUnit.SECONDS.toNanos(20), timeout().timeoutNanos())
            response(request, 12) { sink ->
                when (reads++) {
                    0 -> {
                        now = 9_000
                        sink.writeUtf8("public")
                        6L
                    }
                    1 -> {
                        now = 17_000
                        sink.writeUtf8(" sheet")
                        6L
                    }
                    else -> -1L
                }
            }
        }
        assertEquals(Outcome.COMPLETE, completed.reply.transfer.outcome)
        assertEquals(12L, completed.reply.transfer.bytes)
        assertArrayEquals("public sheet".encodeToByteArray(), completed.reply.body)
        assertEquals(100L, completed.callStartedMs)
        assertEquals(17_000L, completed.callFinishedMs)
        assertNull(completed.failure)
    }

    @Test fun timeoutCategoriesDoNotConfuseReadStallsDeadlinesAndExplicitCancellation() {
        val stall = read { request ->
            response(request, 12) { throw SocketTimeoutException("private-fixture") }
        }
        assertEquals(PlaybackPreparationFailure.READ_TIMEOUT, stall.failure)
        assertEquals(Outcome.TIMEOUT, stall.reply.transfer.outcome)

        val deadline = read(expiredDeadline = true) {
            cancel()
            throw InterruptedIOException("timeout")
        }
        assertEquals(PlaybackPreparationFailure.CALL_DEADLINE, deadline.failure)

        val control = ProbeControl()
        val cancelled = read(control, expiredDeadline = true) { request ->
            response(request, 12) {
                control.stop("private-fixture")
                throw InterruptedIOException("private-fixture")
            }
        }
        assertEquals(PlaybackPreparationFailure.CANCELLED, cancelled.failure)
        assertEquals(Outcome.INTERRUPTED, cancelled.reply.transfer.outcome)
    }

    @Test fun incompleteAndInterruptedBodiesKeepSafePartialEvidence() {
        for ((error, classification) in listOf(
            null to PlaybackPreparationFailure.INCOMPLETE_RESPONSE,
            ProtocolException("unexpected end of stream") to PlaybackPreparationFailure.INCOMPLETE_RESPONSE,
            SocketException("http://private.example/?token=private-fixture") to PlaybackPreparationFailure.CONNECTION_INTERRUPTION,
        )) {
            var sent = false
            val partial = read { request ->
                response(request, 12) { sink ->
                    if (sent) {
                        if (error != null) throw error
                        -1L
                    } else {
                        sent = true
                        sink.writeUtf8("sample")
                        6L
                    }
                }
            }
            assertEquals(classification, partial.failure)
            assertEquals(200, partial.reply.transfer.status)
            assertEquals(6L, partial.reply.transfer.bytes)
            assertEquals(catalogue.host, partial.reply.transfer.hostname)
            assertNull(partial.reply.transfer.detail)
            assertEquals(0, partial.reply.body.size)
            assertFalse(partial.failure.toString().contains("private-fixture"))
        }
    }

    @Test fun admissionRefusalReportsThatNoCallStarted() {
        val refused = readPlaybackPreparation(task, ProbeControl(), 20_000, { now }, { it.run() },
            { PlaybackPreparationFailure.ADMISSION_REFUSAL }) {
            throw IOException("https://private.example/?token=private-fixture")
        }
        assertEquals(PlaybackPreparationFailure.ADMISSION_REFUSAL, refused.failure)
        assertEquals(Outcome.BUDGET_LIMITED, refused.reply.transfer.outcome)
        assertNull(refused.reply.transfer.status)
        assertNull(refused.reply.transfer.detail)
        assertNull(refused.callStartedMs)
        assertNull(refused.callFinishedMs)
    }

    @Test fun metadataHasAnIndependentCallDeadlineAndMediaHasNoWholeCallDeadline() {
        val grant = ControlledPlaybackAuthority.read("p v 101 hinet/udp/4", 100)
        val gate = ControlledPlaybackAdmission(grant) { now }
        gate.prepare(task, catalogue)
        val publicCatalogue = gate.register(catalogue)
        assertEquals(20_000L, publicCatalogue.deadlineMs)
        now = 20_000
        assertThrows(PlaybackRequestDeadline::class.java) { publicCatalogue.check(catalogue) }
        assertNull(gate.stopReason.value)
        publicCatalogue.finish()

        now = 91_000
        val masterUri = "https://play-edge.itunes.apple.com/fixture.m3u8".toHttpUrl()
        gate.prepare(HttpTask(masterUri, "master_playlist", 1_000), catalogue)
        val master = gate.register(masterUri)
        assertEquals(111_000L, master.deadlineMs)
        master.finish()

        gate.beginPlayback()
        now = 120_000
        val url = "https://vod-ap-aoc.tv.apple.com/fixture.m4s".toHttpUrl()
        val media = gate.register(url)
        assertNull(media.deadlineMs)
        now += 30_000
        media.check(url)
        media.finish()
    }

    private fun read(control: ProbeControl = ProbeControl(), expiredDeadline: Boolean = false,
        respond: ScriptedCall.(Request) -> Response): PlaybackPreparationResult =
        readPlaybackPreparation(task, control, 20_000, { now }, { it.run() }, { null }) { request ->
            ScriptedCall(request, respond).apply {
                if (expiredDeadline) timeout().deadlineNanoTime(System.nanoTime() - 1)
            }
        }

    private fun response(request: Request, length: Long, read: (Buffer) -> Long): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(object : ResponseBody() {
                private val content = object : Source {
                    override fun read(sink: Buffer, byteCount: Long) = read(sink)
                    override fun timeout() = Timeout.NONE
                    override fun close() = Unit
                }.buffer()

                override fun contentType() = null
                override fun contentLength() = length
                override fun source(): BufferedSource = content
            }).build()

    private class ScriptedCall(private val request: Request, private val respond: ScriptedCall.(Request) -> Response) :
        Call by client.newCall(request) {
        private val limits = Timeout()
        private var cancelled = false
        private var executed = false
        override fun request() = request
        override fun execute(): Response {
            executed = true
            return respond(request)
        }
        override fun enqueue(responseCallback: Callback) { error("A preparation Call executes synchronously.") }
        override fun cancel() { cancelled = true }
        override fun isCanceled() = cancelled
        override fun isExecuted() = executed
        override fun timeout() = limits
        override fun clone(): Call = error("A preparation Call is not retried.")

        private companion object {
            val client = OkHttpClient()
        }
    }
}
