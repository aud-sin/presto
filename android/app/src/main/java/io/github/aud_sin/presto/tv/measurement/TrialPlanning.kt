package io.github.aud_sin.presto.tv.measurement

import java.net.InetAddress
import okhttp3.HttpUrl

private data class RequestKey(
    val host: String, val port: Int, val path: String, val query: String,
    val address: InetAddress, val span: ByteSpan?,
)

internal class DownloadJob(val url: HttpUrl, val address: InetAddress, val span: ByteSpan?) {
    val profiles = linkedSetOf<String>()
    val segments = mutableListOf<SegmentIdentity>()

    fun evidence() = JobEvidence(url.host, address.hostAddress.orEmpty(), span, profiles.sorted(), segments.map { it.sequence })
}

internal fun planDownloads(
    segments: List<MediaSegment>,
    profiles: List<DnsSelection>,
    endpoints: Map<Pair<String, String>, List<InetAddress>>,
    settings: BenchmarkSettings,
    round: Int,
    group: String = DEFAULT_GROUP,
    family: Int = 4,
): List<DownloadJob> {
    val jobs = linkedMapOf<RequestKey, DownloadJob>()
    for (segment in segments) {
        val identity = segment.identity
        val resource = segment.resource
        val url = resource.url
        val declared = resource.span
        val range = if (settings.mode == BenchmarkMode.QUICK) {
            ByteSpan(declared?.start ?: 0L, minOf(settings.quickRange, declared?.length ?: settings.quickRange))
        } else declared
        for (profile in profiles) {
            val addresses = endpoints[url.host to profile.id].orEmpty()
                .filter { it.family == family }.distinct().sortedWith(addressOrder)
            for (address in addresses) {
                val key = RequestKey(url.host, url.port, url.encodedPath, url.encodedQuery.orEmpty(), address, range)
                val job = jobs.getOrPut(key) { DownloadJob(url, address, range) }
                job.profiles += profile.id
                if (job.segments.lastOrNull() != identity) job.segments += identity
            }
        }
    }
    return jobs.values.groupBy { it.segments.first().sequence }.flatMap { (sequence, chunk) ->
        orderCandidates(chunk, settings.order, settings.seed, round, "media|$group|$family|0|$sequence")
    }
}

internal fun describeSample(job: DownloadJob, transfer: Transfer, mode: BenchmarkMode): Sample {
    val segments = job.segments.map { segment ->
        val whole = transfer.usable && (mode == BenchmarkMode.STANDARD || job.span == segment.resource.span ||
            (segment.resource.span == null && job.span?.start == 0L && job.span.length == transfer.rangeResourceBytes))
        val delivery = segmentDelivery(transfer.totalSeconds, segment.durationSeconds, whole)
        SegmentResult(segment.sequence, segment.durationSeconds, whole, delivery.ratio,
            if (mode == BenchmarkMode.QUICK && !whole) null else delivery.onTime)
    }
    return Sample(job.evidence(), transfer, segments)
}
