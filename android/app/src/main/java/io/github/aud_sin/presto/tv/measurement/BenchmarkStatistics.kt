package io.github.aud_sin.presto.tv.measurement

import java.math.BigDecimal
import java.math.MathContext
import kotlin.math.sqrt

internal data class Distribution(
    val count: Int,
    val mean: Double? = null,
    val median: Double? = null,
    val p10: Double? = null,
    val cv: Double? = null,
)

internal fun distribution(values: List<Double>): Distribution {
    if (values.isEmpty()) return Distribution(0)
    val sorted = values.sorted()
    val average = values.mean()
    val offset = sorted.lastIndex / 10
    val fraction = sorted.lastIndex % 10
    val p10 = if (sorted.size > 1) (sorted[offset] * (10 - fraction) + sorted[offset + 1] * fraction) / 10 else null
    val cv = if (values.size > 1 && average > 0) {
        sqrt(values.sumOf { (it - average) * (it - average) } / values.size) / average
    } else null
    return Distribution(values.size, average, sorted.sortedMedian(), p10, cv)
}

// Sum the binary inputs exactly, as statistics.mean does, before rounding back to Double.
private fun List<Double>.mean(): Double {
    val sum = fold(BigDecimal.ZERO) { total, value -> total + BigDecimal(value) }
    return sum.divide(BigDecimal(size), MathContext(sum.precision() + 20)).toDouble()
}

private fun List<Double>.meanOrNull(): Double? = takeIf { it.isNotEmpty() }?.mean()

private fun List<Double>.sortedMedian(): Double {
    val middle = size / 2
    return if (size % 2 == 0) (this[middle - 1] + this[middle]) / 2 else this[middle]
}

private fun fraction(count: Int, total: Int): Double? = if (total == 0) null else count.toDouble() / total
private fun Double?.onTime() = this != null && this <= 1.0

private fun List<Sample>.deliveryRatios(): List<Double?> = flatMap { sample ->
    sample.segments.map { part -> part.downloadToDuration.takeIf { sample.transfer.usable && part.complete } }
}

internal data class DnsDiagnostics(
    val lookups: Int,
    val testedLookups: Int,
    val resolvedLookups: Int,
    val resolutionRate: Double?,
    val lookupOutcomes: Map<String, Int>,
    val attemptOutcomes: Map<String, Int>,
    val issues: Map<String, Int>,
    val tcpFallbackOutcomes: Map<String, Int>,
    val latencyMs: Distribution,
)

private fun dnsDiagnostics(lookups: List<DnsLookup>): DnsDiagnostics {
    val resolved = lookups.filter { it.status == DnsStatus.RESOLVED }
    val tested = lookups.count {
        val platform = it.platform
        if (platform == null) it.status != DnsStatus.BUDGET_LIMITED && it.status != DnsStatus.NETWORK_UNAVAILABLE
        else platform.result.startedUtc != null
    }
    val attempts = lookups.flatMap { it.attempts }
    val platformAttempts = lookups.mapNotNull { lookup ->
        lookup.platform?.takeIf { it.result.startedUtc != null && lookup.recordType == it.recordTypes.first() }
    }
    val fallbacks = attempts.filter { it.fallbackCause != null }
    return DnsDiagnostics(lookups.size, tested, resolved.size, fraction(resolved.size, tested),
        lookups.groupingBy { it.reportStatus }.eachCount(),
        (attempts.map { it.reportStatus } + platformAttempts.map { it.reportStatus })
            .groupingBy { it }.eachCount(),
        (attempts.flatMap { it.issues } + platformAttempts.flatMap { it.issues }).groupingBy { it }.eachCount(),
        fallbacks.groupingBy { it.reportStatus }.eachCount(),
        distribution(resolved.map { it.elapsedMs.toDouble() }))
}

internal data class NodeStatistics(
    val hostname: String,
    val address: String,
    val observedRounds: Int,
    val eligibleRounds: Int,
    val attempted: Int,
    val completed: Int,
    val transferSuccessRate: Double,
    val onTimeRate: Double?,
    val deliveryRatio: Distribution,
    val endToEndMbps: Distribution,
)

internal data class ResolverStatistics(
    val profile: String,
    val comparisonRounds: Int,
    val successfulRounds: Int,
    val attempted: Int,
    val completed: Int,
    val successRate: Double?,
    val transferSuccessRate: Double?,
    val onTimeRate: Double?,
    val attemptedOnTimeRate: Double?,
    val onTimeSegments: Int?,
    val attemptedSegmentSlots: Int?,
    val completeSegments: Int?,
    val endToEndMbps: Distribution,
    val payloadMbps: Distribution,
    val deliveryRatio: Distribution,
    val roundMedianDeliveryRatio: Distribution,
    val dns: DnsDiagnostics,
    val nodes: List<NodeStatistics>,
    val bestNodes: List<NodeStatistics>,
    val provisional: Boolean,
    val rank: Int? = null,
)

private data class Node(val hostname: String, val address: String)

private fun nodeStatistics(
    node: Node, rounds: List<List<Sample>>, eligibleRounds: Int, quick: Boolean,
): NodeStatistics {
    val samples = rounds.flatten()
    val good = samples.filter { it.transfer.usable }
    val ratios = samples.deliveryRatios().filterNotNull()
    val onTime = if (quick) null else rounds.map {
        val slots = it.deliveryRatios()
        fraction(slots.count { ratio -> ratio.onTime() }, slots.size) ?: 0.0
    }.mean()
    return NodeStatistics(node.hostname, node.address, rounds.size, eligibleRounds, samples.size, good.size,
        good.size.toDouble() / samples.size, onTime, distribution(ratios),
        distribution(good.mapNotNull { it.transfer.e2eMbps }))
}

private val bestNodeOrder = compareByDescending<NodeStatistics> { it.onTimeRate ?: 0.0 }
    .thenByDescending { it.transferSuccessRate }
    .thenBy { it.deliveryRatio.median ?: Double.POSITIVE_INFINITY }
    .thenByDescending { it.observedRounds }
    .thenByDescending { it.endToEndMbps.median ?: 0.0 }

private fun resolverStatistics(rounds: List<RoundResult>, profile: String, quick: Boolean): ResolverStatistics {
    val dns = dnsDiagnostics(rounds.flatMap { round ->
        val type = DnsRecordType.entries.single { it.family == round.family }
        round.dns.filter { it.profile == profile }.mapNotNull { it.forRecordType(type) }
    })
    val comparable = rounds.filter { it.comparable }
    val observations = mutableListOf<Sample>()
    val ratios = mutableListOf<Double?>()
    val roundMedians = mutableListOf<Double>()
    val httpRates = mutableListOf<Double>()
    val onTimeRates = mutableListOf<Double>()
    val eligibleRounds = mutableMapOf<String, Int>()
    val nodeRounds = linkedMapOf<Node, MutableList<List<Sample>>>()
    var successfulRounds = 0
    for (round in comparable) {
        val samples = round.samples.filter { profile in it.job.profiles && it.segments.isNotEmpty() }
        for ((node, jobs) in samples.groupBy { Node(it.job.hostname, it.job.address) }) {
            nodeRounds.getOrPut(node) { mutableListOf() } += jobs
        }
        val byHost = samples.groupBy { it.job.hostname }
        val hosts = round.segments.map { it.resource.hostname }.distinct()
        val hostSamples = hosts.map { byHost[it].orEmpty() }
        val hostRatios = hostSamples.map { it.deliveryRatios() }
        if (hosts.isNotEmpty()) {
            httpRates += hostSamples.map { fraction(it.count { job -> job.transfer.usable }, it.size) ?: 0.0 }.mean()
            onTimeRates += hostRatios.map { fraction(it.count { ratio -> ratio.onTime() }, it.size) ?: 0.0 }.mean()
        }
        for (host in hosts) eligibleRounds[host] = eligibleRounds.getOrDefault(host, 0) + 1
        val roundSamples = hostSamples.flatten()
        val delivery = hostRatios.flatten()
        val complete = delivery.filterNotNull()
        if (complete.isNotEmpty()) roundMedians += complete.sorted().sortedMedian()
        if (if (quick) roundSamples.any { it.transfer.usable } else complete.isNotEmpty()) successfulRounds++
        observations += roundSamples
        ratios += delivery
    }
    val good = observations.filter { it.transfer.usable }
    val complete = ratios.filterNotNull()
    val onTime = ratios.count { it.onTime() }
    val nodes = nodeRounds.map { (node, observed) ->
        nodeStatistics(node, observed, eligibleRounds.getOrDefault(node.hostname, 0), quick)
    }
    val best = nodes.filter { it.completed > 0 }.sortedWith(bestNodeOrder).distinctBy { it.hostname }
    return ResolverStatistics(profile, comparable.size, successfulRounds, observations.size, good.size, httpRates.meanOrNull(),
        fraction(good.size, observations.size), if (quick) null else onTimeRates.meanOrNull(),
        if (quick) null else fraction(onTime, ratios.size), onTime.takeUnless { quick }, ratios.size.takeUnless { quick },
        complete.size.takeUnless { quick }, distribution(good.mapNotNull { it.transfer.e2eMbps }),
        distribution(good.mapNotNull { it.transfer.payloadMbps }), distribution(complete), distribution(roundMedians),
        dns, nodes, best, quick || good.size < 5 || successfulRounds < 2)
}

private val standardOrder = compareByDescending<ResolverStatistics> { it.onTimeRate ?: 0.0 }
    .thenByDescending { it.successRate ?: 0.0 }
    .thenBy { it.roundMedianDeliveryRatio.median ?: Double.POSITIVE_INFINITY }

private val quickOrder = compareByDescending<ResolverStatistics> { it.successRate ?: 0.0 }
    .thenByDescending { it.endToEndMbps.p10 ?: it.endToEndMbps.median ?: 0.0 }
    .thenByDescending { it.endToEndMbps.median ?: 0.0 }
    .thenBy { it.endToEndMbps.cv ?: Double.POSITIVE_INFINITY }

internal fun rankResolvers(rounds: List<RoundResult>, profiles: List<String>, mode: BenchmarkMode): List<ResolverStatistics> {
    val quick = mode == BenchmarkMode.QUICK
    val order = if (quick) quickOrder else standardOrder
    var previous: ResolverStatistics? = null
    var rank = 0
    return profiles.map { resolverStatistics(rounds, it, quick) }.sortedWith(order).mapIndexed { index, row ->
        if ((if (quick) row.completed else row.completeSegments ?: 0) == 0) row
        else {
            if (previous?.let { order.compare(it, row) } != 0) rank = index + 1
            previous = row
            row.copy(rank = rank)
        }
    }
}
