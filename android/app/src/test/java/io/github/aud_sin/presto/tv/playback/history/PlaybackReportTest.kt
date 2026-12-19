package io.github.aud_sin.presto.tv.playback.history

import io.github.aud_sin.presto.tv.cdn.AttributionSource
import io.github.aud_sin.presto.tv.cdn.CdnProvider
import io.github.aud_sin.presto.tv.cdn.EvidenceConfidence
import io.github.aud_sin.presto.tv.cdn.MappedPop
import io.github.aud_sin.presto.tv.cdn.NativePopEvidence
import io.github.aud_sin.presto.tv.cdn.NativePopLocation
import io.github.aud_sin.presto.tv.cdn.NativePopUnknownReason
import io.github.aud_sin.presto.tv.cdn.PopDeliveryRole
import io.github.aud_sin.presto.tv.cdn.PopGranularity
import io.github.aud_sin.presto.tv.cdn.PopLocationScope
import io.github.aud_sin.presto.tv.cdn.PopMappingVersion
import io.github.aud_sin.presto.tv.cdn.PopName
import io.github.aud_sin.presto.tv.cdn.PopNamespace
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun reportFixture(
    id: UUID = UUID.randomUUID(),
    time: Long? = 1_797_038_421_987L,
    outcome: PlaybackReportOutcome = PlaybackReportOutcome.STOPPED,
    cdn: List<ReportCdnEvidence> = emptyList(),
): PlaybackReport = PlaybackReport.project(
    id, ReportContent("節目", "Trailer 2", "programme-1", "preview-2"), time, outcome,
    mapOf(
        ReportField.START_UP to ReportFact(ReportState.NOT_STARTED, source = ReportSource.FIRST_FRAME),
        ReportField.REBUFFERING_EVENTS to ReportFact(ReportState.NOT_APPLICABLE),
        ReportField.DROPPED_FRAMES to ReportFact(ReportState.EXACT, ReportValue.Whole(0), ReportSource.DECODER_COUNTER),
        ReportField.VIDEO_BITRATE_BPS to ReportFact(ReportState.INSUFFICIENT_DATA),
        ReportField.TERMINAL_MEDIA_POSITION to ReportFact(ReportState.EXACT, ReportValue.Whole(123_456), ReportSource.TERMINAL_DECISION),
        ReportField.REBUFFERING_DURATION to ReportFact(ReportState.LOWER_BOUND, ReportValue.Whole(1_345_678),
            ReportSource.PLAYING_INTENT, association = 3),
    ),
    ReportNetwork(4, "Example DNS", ReportDnsTransport.UDP, ReportAddressFamily.IPV4,
        ReportAddressFamily.IPV4, ReportNetworkType.WIFI, "8.8.8.8"),
    cdn, listOf(
        ReportEvent(ReportEventKind.VIDEO_QUALITY_CHANGED, ReportSource.RENDERER_INPUT, null, null,
            previous = "960 × 540", current = "1920 × 1080"),
        ReportEvent(ReportEventKind.REBUFFERING, ReportSource.PLAYING_INTENT, 42_000, 62_000, 7_240, interrupted = true),
    ),
)

class PlaybackReportTest {
    @Test fun schemaOneRetainsOutcomesTerminalTimeEvidenceAndUnavailableStates() {
        for (outcome in PlaybackReportOutcome.entries) {
            val original = reportFixture(outcome = outcome)
            val json = PlaybackReportJson.encode(original)
            val report = PlaybackReportJson.decode(json)
            assertEquals(1, JSONObject(json).getInt("schema"))
            assertEquals(original.id, report.id)
            assertEquals(original.terminalUtcMs, report.terminalUtcMs)
            assertEquals(original.outcome, report.outcome)
            assertEquals(original.content, report.content)
            assertEquals(original.facts, report.facts)
            assertEquals(original.events, report.events)
            assertEquals(original.network, report.network)
            assertEquals(ReportValue.Whole(0), report.facts[ReportField.DROPPED_FRAMES]?.value)
            assertEquals(ReportState.UNKNOWN, report.facts[ReportField.VIDEO_PROFILE]?.state)
            assertEquals(ReportState.NOT_APPLICABLE, report.facts[ReportField.REBUFFERING_EVENTS]?.state)
            assertEquals(ReportState.INSUFFICIENT_DATA, report.facts[ReportField.VIDEO_BITRATE_BPS]?.state)
            assertEquals(ReportState.LOWER_BOUND, report.facts[ReportField.REBUFFERING_DURATION]?.state)
        }
        assertNull(PlaybackReportJson.decode(PlaybackReportJson.encode(reportFixture(time = null))).terminalUtcMs)
    }

    @Test fun optionAReordersAndDeduplicatesPairsFromIndependentNativeEvidence() {
        val singapore = pop("SIN", "Singapore")
        val tokyo = pop("NRT", "Tokyo")
        val conflict = NativePopLocation(null, null, EvidenceConfidence.CONFLICTING,
            singapore.evidence + tokyo.evidence, null, null, NativePopUnknownReason.CONFLICTING_DELIVERY_CODES)
        val estimatedOnly = singapore.copy(scope = null)
        val original = reportFixture(cdn = listOf(
            evidence(6, CdnProvider.FASTLY, singapore), evidence(4, CdnProvider.FASTLY, tokyo),
            evidence(1, CdnProvider.AKAMAI, estimatedOnly), evidence(2, null, tokyo),
            evidence(3, CdnProvider.FASTLY, singapore), evidence(5, CdnProvider.FASTLY, conflict),
            evidence(0, null, estimatedOnly),
        ))
        val json = PlaybackReportJson.encode(original)
        val report = PlaybackReportJson.decode(json)
        val pairs = report.cdnPairs()
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), pairs.map { it.order })
        assertEquals(listOf(null, "NRT", "SIN", "NRT", null), pairs.map { it.pop?.code })
        assertEquals(listOf(CdnProvider.AKAMAI, null, CdnProvider.FASTLY, CdnProvider.FASTLY, CdnProvider.FASTLY),
            pairs.map { it.provider })
        assertEquals(NativePopUnknownReason.CONFLICTING_DELIVERY_CODES, pairs.last().nativeUnknown)
        assertEquals(original.cdn, report.cdn)
        assertFalse(json.contains("source-ref"))
        assertFalse(json.contains("fixture-secret"))
        val keys = JSONObject(json).keys().asSequence().toSet()
        assertEquals(setOf("schema", "session_id", "programme", "trailer", "programme_id", "trailer_id",
            "terminal_utc_ms", "outcome", "facts", "network", "cdn", "events"), keys)
    }

    @Test fun rejectsExtraFieldsWrongTypesAndSensitiveInputs() {
        val json = PlaybackReportJson.encode(reportFixture())
        val injected = JSONObject(json).apply { getJSONObject("network").put("source_ip", "192.168.1.2") }
        assertThrows(IllegalArgumentException::class.java) { PlaybackReportJson.decode(injected.toString()) }
        assertThrows(IllegalArgumentException::class.java) { PlaybackReportJson.decode(json + " true") }
        assertThrows(IllegalArgumentException::class.java) { ReportValue.Text("https://example.test/?sig=fixture-secret") }
        assertThrows(IllegalArgumentException::class.java) {
            ReportNetwork(0, null, null, null, ReportAddressFamily.IPV4, null, "192.168.1.2")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ReportFact(ReportState.UNKNOWN, ReportValue.Whole(0), ReportSource.FIRST_FRAME)
        }
    }

    private fun evidence(order: Long, provider: CdnProvider?, native: NativePopLocation?) =
        ReportCdnEvidence(order, provider, provider?.let { EvidenceConfidence.HIGH },
            if (provider == null) emptyList() else listOf(AttributionSource.FASTLY_CACHE_NODE), native)

    private fun pop(code: String, city: String): NativePopLocation {
        val key = checkNotNull(PopNamespace.FASTLY.code(code))
        return NativePopLocation(key, MappedPop(PopName(city, city), null, "JP", PopName("Japan", "日本"),
            PopGranularity.CITY, listOf("source-ref https://example.test/?sig=fixture-secret"), false, true),
            EvidenceConfidence.HIGH, listOf(NativePopEvidence(key, PopDeliveryRole.FASTLY_DELIVERY)),
            PopMappingVersion(1, 2), PopLocationScope.REPORTED_DELIVERY_POP, null)
    }
}
