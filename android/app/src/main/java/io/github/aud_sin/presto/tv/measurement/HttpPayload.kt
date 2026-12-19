package io.github.aud_sin.presto.tv.measurement

import java.io.ByteArrayOutputStream
import java.io.InputStream

private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""")
private val observedHeaders = setOf(
    "content-length", "content-range", "content-type", "age", "via", "x-cache", "x-cache-hits",
    "x-served-by", "cf-cache-status", "server", "accept-ranges", "cache-control",
)
private val privateHeader = Regex("""(?i)(://|\?|%3f|\b(?:bearer|basic)\s+\S+)""")

internal fun safeHeaders(headers: Map<String, List<String>>): Map<String, String> =
    headers.filterKeys { it in observedHeaders }.mapValues { (_, values) ->
        values.joinToString(", ") { if (privateHeader.containsMatchIn(it)) "[redacted]" else it }
    }

internal class HttpPayload(
    private val task: HttpTask,
    private val limit: Long,
    private val receive: (Int) -> Unit,
) {
    private val saved = if (task.keepBody) ByteArrayOutputStream() else null
    var bytes = 0L
        private set
    var expectedBytes: Long? = null
        private set
    var rangeResourceBytes: Long? = null
        private set
    var detail: String? = null
        private set

    fun body(): ByteArray = saved?.toByteArray() ?: byteArrayOf()

    fun read(
        status: Int,
        headers: Map<String, List<String>>,
        input: () -> InputStream,
        onFirstRead: () -> Unit = {},
    ): Outcome {
        if (status !in 200..299) return fail(Outcome.HTTP_ERROR, "HTTP $status.")
        val encoding = headers["content-encoding"]?.singleOrNull()
        if ("content-encoding" in headers && !encoding.equals("identity", ignoreCase = true)) {
            return fail(Outcome.INVALID_RESPONSE, "The server used an unexpected content encoding.")
        }
        val lengths = headers["content-length"].orEmpty().distinct()
        val transferEncoding = headers["transfer-encoding"].orEmpty()
        val length = lengths.singleOrNull()?.toLongOrNull()
        if (lengths.size > 1 || (lengths.isNotEmpty() && (length == null || length < 0 || transferEncoding.isNotEmpty()))) {
            return fail(Outcome.INVALID_RESPONSE, "The response supplied invalid or conflicting length information.")
        }
        val span = task.span
        if (span == null) {
            if (status != 200) return fail(Outcome.INVALID_RESPONSE, "A complete object requires HTTP 200.")
            expectedBytes = length
        } else {
            val match = headers["content-range"]?.singleOrNull()?.let(contentRange::matchEntire)
            val first = match?.groupValues?.get(1)?.toLongOrNull()
            val last = match?.groupValues?.get(2)?.toLongOrNull()
            val total = match?.groupValues?.get(3)
            val size = total?.toLongOrNull()
            if (status != 206 || first != span.start || last != span.end ||
                (total != "*" && (size == null || size <= span.end)) ||
                (length != null && length != span.length) || (length == null && transferEncoding.isNotEmpty())
            ) return fail(Outcome.INVALID_RANGE, "The response did not match the requested byte range.")
            expectedBytes = span.length
            rangeResourceBytes = size
        }

        val stream = input()
        val buffer = ByteArray(65_536)
        val expected = expectedBytes
        val cap = minOf(limit, expected ?: limit)
        var eof = false
        while (bytes < cap) {
            val count = stream.read(buffer, 0, minOf(buffer.size.toLong(), cap - bytes).toInt())
            if (count == -1) {
                eof = true
                break
            }
            if (bytes == 0L && count > 0) onFirstRead()
            receive(count)
            bytes += count
            saved?.write(buffer, 0, count)
        }
        if (bytes > 0 && (bytes == expected || (expected == null && eof))) return Outcome.COMPLETE
        if (bytes == limit) {
            val outcome = if (limit < task.cap) Outcome.BUDGET_LIMITED else Outcome.PAYLOAD_LIMIT
            return fail(outcome, "The payload limit was reached before completion.")
        }
        return fail(Outcome.INCOMPLETE, "The response ended before the expected payload arrived.")
    }

    private fun fail(outcome: Outcome, reason: String): Outcome {
        detail = reason
        return outcome
    }
}
