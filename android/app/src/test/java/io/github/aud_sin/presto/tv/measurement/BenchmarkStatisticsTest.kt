package io.github.aud_sin.presto.tv.measurement

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BenchmarkStatisticsTest {
    private val input = JSONObject(File(checkNotNull(System.getProperty("presto.contract.fixture"))).readText())
        .getJSONObject("resolver_statistics")
    private val profiles = input.getJSONArray("profiles").strings()
    private val hosts = input.getJSONArray("hostnames").strings()
    private val duration = input.getDouble("duration_s")
    private val rounds = input.getJSONArray("rounds").objects().mapIndexed(::round)

    @Test fun matchesWindowsHostAndRoundWeightingAndRankEligibility() {
        val rows = rankResolvers(rounds, profiles, BenchmarkMode.STANDARD)
        val expected = input.getJSONObject("expected")
        assertEquals(expected.getJSONArray("profiles").strings(), rows.map { it.profile })
        assertEquals(expected.integers("ranks"), rows.map { it.rank })
        assertEquals(expected.doubles("on_time_rates"), rows.map { it.onTimeRate })
        assertEquals(expected.doubles("http_rates"), rows.map { it.successRate })
        assertEquals(expected.doubles("round_median_ratios"), rows.map { it.roundMedianDeliveryRatio.median })
        assertEquals(expected.getJSONArray("provisional").let { values -> List(values.length(), values::getBoolean) },
            rows.map { it.provisional })
        assertEquals(expected.integers("on_time_segments"), rows.map { it.onTimeSegments })
        assertEquals(expected.integers("complete_segments"), rows.map { it.completeSegments })
        assertEquals(expected.integers("attempted_segment_slots"), rows.map { it.attemptedSegmentSlots })
        assertTrue(rows.all { it.comparisonRounds == expected.getInt("comparison_rounds") })

        val chongqing = rows[2]
        assertEquals(6.0 / 7, chongqing.transferSuccessRate!!, 1e-12)
        assertEquals(6.0 / 7, chongqing.attemptedOnTimeRate!!, 1e-12)
        assertEquals(2, chongqing.dns.lookupOutcomes["no_data"])
        assertEquals(6, chongqing.nodes.size)
        val best = chongqing.bestNodes.single()
        assertEquals("17.253.117.2", best.address)
        assertEquals(1, best.observedRounds)
        assertEquals(4, best.eligibleRounds)
        assertEquals(1.0, best.onTimeRate)
        assertNull(best.endToEndMbps.cv)
        assertNull(best.endToEndMbps.p10)
        assertEquals(Distribution(0), chongqing.payloadMbps)
    }

    @Test fun breaksStandardTiesUsingRoundMedianRatherThanPooledRatioOrGoodput() {
        val edgeOnly = rounds.take(2).map { round ->
            round.copy(segments = round.segments.take(1), samples = round.samples.filter { it.job.hostname == hosts.first() })
        }
        val rows = rankResolvers(edgeOnly, profiles, BenchmarkMode.STANDARD)
        assertEquals(listOf(1, 1, 3, null), rows.map { it.rank })
        val (hinet, _, chongqing) = rows
        assertEquals(1.0, hinet.successRate)
        assertEquals(1.0, chongqing.successRate)
        assertEquals(0.4375, hinet.roundMedianDeliveryRatio.median)
        assertEquals(0.5625, chongqing.roundMedianDeliveryRatio.median)
        assertEquals(0.25, chongqing.deliveryRatio.median)
        assertEquals(8.0, chongqing.endToEndMbps.median)
    }

    @Test fun usesInclusiveP10AndPopulationVariation() {
        val result = distribution(listOf(10.0, 20.0, 30.0))
        assertEquals(20.0, result.median)
        assertEquals(12.0, result.p10)
        assertEquals(0.408248290463863, result.cv!!, 1e-12)
        assertEquals(Distribution(1, 5.0, 5.0), distribution(listOf(5.0)))
    }

    @Test fun quickRanksByRangeCompletionAndGoodputWithNoOnTimeMetric() {
        val rows = rankResolvers(rounds, profiles, BenchmarkMode.QUICK)
        assertEquals(listOf(1, 1, 3, null), rows.map { it.rank })
        for (row in rows) {
            assertTrue(row.provisional)
            assertNull(row.onTimeRate)
            assertNull(row.attemptedOnTimeRate)
            assertNull(row.onTimeSegments)
            assertNull(row.attemptedSegmentSlots)
            assertNull(row.completeSegments)
            assertTrue(row.nodes.all { it.onTimeRate == null })
        }
    }

    private fun round(index: Int, source: JSONObject): RoundResult {
        val segments = source.getJSONArray("hosts").indices().map { hostIndex ->
            SegmentIdentity(hostIndex.toLong(), duration, hostIndex * duration, 0L, false, false, "ap",
                ObjectIdentity(hosts[hostIndex], null), null)
        }
        val samples = source.getJSONArray("jobs").objects().map { job ->
            val hostIndex = job.getInt("host")
            val hostname = hosts[hostIndex]
            val address = "17.253.117.${job.getInt("peer")}"
            val outcome = Outcome.valueOf(job.getString("status").uppercase())
            val transfer = Transfer(hostname, outcome, route = SocketEvidence("fixture", verifiedBinding = true),
                bytes = job.getLong("bytes"), tlsVerified = true, totalSeconds = job.getDouble("seconds"))
            val delivery = segmentDelivery(transfer.totalSeconds, duration, transfer.usable)
            Sample(JobEvidence(hostname, address, null, job.getJSONArray("profiles").indices().map(profiles::get),
                listOf(hostIndex.toLong())), transfer,
                listOf(SegmentResult(hostIndex.toLong(), duration, transfer.usable, delivery.ratio, delivery.onTime)))
        }
        val dns = source.optJSONArray("no_dns_answer")?.indices().orEmpty().map {
            DnsLookup(segments.first().resource.hostname, profiles[it], DnsStatus.NO_DATA, emptyList(),
                listOf(DnsAttempt(segments.first().resource.hostname, DnsProtocol.UDP, DnsStatus.NO_DATA)))
        }
        return RoundResult(index + 1, RoundStatus.valueOf(source.getString("status").uppercase()), null, segments,
            dns, null, null, samples.map { it.job }, samples, null)
    }
}

private fun JSONArray.indices() = List(length(), ::getInt)

private fun JSONObject.integers(key: String): List<Int?> = getJSONArray(key).let { values ->
    List(values.length()) { if (values.isNull(it)) null else values.getInt(it) }
}

private fun JSONObject.doubles(key: String): List<Double?> = getJSONArray(key).let { values ->
    List(values.length()) { if (values.isNull(it)) null else values.getDouble(it) }
}
