package io.github.aud_sin.presto.tv.ui

import io.github.aud_sin.presto.tv.cdn.CdnProvider
import io.github.aud_sin.presto.tv.cdn.EvidenceConfidence
import io.github.aud_sin.presto.tv.cdn.NativePopUnknownReason
import io.github.aud_sin.presto.tv.cdn.PopGranularity
import io.github.aud_sin.presto.tv.cdn.PopName
import io.github.aud_sin.presto.tv.cdn.PopNamespace
import io.github.aud_sin.presto.tv.playback.localisedVideoLabel
import io.github.aud_sin.presto.tv.playback.history.PlaybackReport
import io.github.aud_sin.presto.tv.playback.history.ReportCdnObservation
import io.github.aud_sin.presto.tv.playback.history.ReportEvent
import io.github.aud_sin.presto.tv.playback.history.ReportEventKind
import io.github.aud_sin.presto.tv.playback.history.ReportField
import io.github.aud_sin.presto.tv.playback.history.ReportPop
import io.github.aud_sin.presto.tv.playback.history.ReportSource
import io.github.aud_sin.presto.tv.playback.history.ReportValue
import io.github.aud_sin.presto.tv.playback.history.cdnPairGroups
import io.github.aud_sin.presto.tv.playback.history.cdnPairs
import io.github.aud_sin.presto.tv.playback.history.reportFixture
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class PlaybackReportPresentationTest {
    @Test fun sectionFieldsCoverBothVideoBitrateFactsInTheSameSlotAndKeepSummaryOrder() {
        assertEquals(listOf(ReportField.START_UP, ReportField.REBUFFERING_EVENTS,
            ReportField.REBUFFERING_DURATION, ReportField.DROPPED_FRAMES), playbackReportSummaryFields)
        val fields = playbackReportSummaryFields + playbackReportPositionFields + playbackReportVideoFields + playbackReportAudioFields
        val combinedFields = fields.map {
            if (it == ReportField.VIDEO_BITRATE_BPS) ReportField.VIDEO_AUDIO_BITRATE_BPS else it
        }
        assertEquals(ReportField.entries.size - 1, fields.size)
        assertEquals(ReportField.entries.toSet() - ReportField.VIDEO_AUDIO_BITRATE_BPS, fields.toSet())
        assertEquals(ReportField.entries.toSet() - ReportField.VIDEO_BITRATE_BPS, combinedFields.toSet())
    }

    @Test fun formatsTheOriginalTerminalInstantInTheSelectedLocalZoneToTheMinute() {
        val terminal = Instant.parse("2026-12-06T23:59:58.987Z").toEpochMilli()
        val zone = ZoneId.of("Asia/Shanghai")
        assertEquals("7 December 2026 · 07:59", playbackReportDate(terminal, zone, Locale.UK))
        val simplified = playbackReportDate(terminal, zone, Locale.SIMPLIFIED_CHINESE)
        assertTrue(simplified.startsWith("2026年12月7日"))
        assertTrue(simplified.endsWith("07:59"))
    }

    @Test fun scalesOnlyForDisplayAndPreservesIndependentTimeAndRatePrecision() {
        fun number(field: ReportField, value: ReportValue) = playbackReportNumber(field, value, Locale.UK)
        assertEquals("0", number(ReportField.DROPPED_FRAMES, ReportValue.Whole(0)))
        assertEquals("23.98", number(ReportField.VIDEO_FRAME_RATE, ReportValue.Decimal(23.976)))
        assertEquals("23.98", number(ReportField.VIDEO_FRAME_RATE, ReportValue.Decimal(23.97599983215332)))
        assertEquals("29.97", number(ReportField.VIDEO_FRAME_RATE, ReportValue.Decimal(29.970001220703125)))
        assertEquals("24", number(ReportField.VIDEO_FRAME_RATE, ReportValue.Decimal(24.0)))
        assertEquals("22.6", number(ReportField.VIDEO_BITRATE_BPS, ReportValue.Decimal(22_612_345.7)))
        assertEquals("24.7", number(ReportField.VARIANT_AVERAGE_BPS, ReportValue.Whole(24_700_000)))
        assertEquals("448", number(ReportField.AUDIO_BITRATE_BPS, ReportValue.Decimal(448_000.0)))
        assertEquals("44.1", number(ReportField.AUDIO_SAMPLE_RATE_HZ, ReportValue.Whole(44_100)))
        assertEquals("1.3", number(ReportField.REBUFFERING_DURATION, ReportValue.Whole(1_345_678)))
        assertEquals("1.4", number(ReportField.REBUFFERING_DURATION, ReportValue.Whole(1_399_999)))
        assertEquals("1.3", playbackReportNumber(ReportField.REBUFFERING_DURATION, ReportValue.Whole(1_399_999),
            Locale.UK, lowerBound = true))
        assertEquals("12:34", number(ReportField.TERMINAL_MEDIA_POSITION, ReportValue.Whole(754_950_000)))
        assertEquals("1:00:00", number(ReportField.MEDIA_DURATION, ReportValue.Whole(3_600_000_000)))
        assertEquals("00:00.123456", playbackReportClock(123_456, Locale.UK, precise = true))
    }

    @Test fun videoLabelsLocaliseDolbyVisionWithoutChangingTechnicalFields() {
        val chinese = "杜比视界"
        assertEquals(chinese, "Dolby Vision".localisedVideoLabel(chinese))
        assertEquals("3840×1606 · $chinese", "3840×1606 · Dolby Vision".localisedVideoLabel(chinese))
        assertEquals("Dolby Vision", "Dolby Vision".localisedVideoLabel("Dolby Vision"))
        assertEquals("3840×1606 · HDR10", "3840×1606 · HDR10".localisedVideoLabel(chinese))
        assertEquals("Profile 5", "Profile 5".localisedVideoLabel(chinese))
    }

    @Test fun eventDisplayUsesKnownOccurrencesAndKeepsUnknownsTiesAndInterruptedEvidence() {
        val events = ReportEventKind.entries.mapIndexed { index, kind ->
            val occurrence = when (index) { 1, 2 -> null; 4, 5 -> 90_000L; else -> index * 10_000L }
            ReportEvent(kind, ReportSource.RENDERER_INPUT, if (index == 3) null else 70_000L - index * 1000,
                occurrence, durationUs = 7_240L.takeIf { kind == ReportEventKind.REBUFFERING },
                interrupted = kind == ReportEventKind.REBUFFERING)
        }
        val ordered = playbackReportEvents(events)
        assertEquals(events.toSet(), ordered.toSet())
        assertEquals(events.size, ordered.size)
        assertEquals(listOf(90_000L, 90_000L, 70_000L, 60_000L, 30_000L, 0L), ordered.mapNotNull { it.elapsedUs })
        assertEquals(events[4], ordered.first())
        assertEquals(events[1], ordered[1])
        assertEquals(events[2], ordered[2])
        assertEquals(7_240L, ordered[1].durationUs)
        assertTrue(ordered[1].interrupted)
        assertNull(ordered.single { it.kind == ReportEventKind.AUDIO_TRACK_CHANGED }.positionUs)
    }

    @Test fun cdnPresentationRetainsPairOrderAndEverySupportingObservation() {
        val country = PopName("Japan", "日本")
        val tokyo = ReportPop(PopNamespace.FASTLY, "NRT", PopName("Tokyo", "东京"), null, country,
            "JP", PopGranularity.CITY, 1, 3, EvidenceConfidence.HIGH)
        val source = reportFixture()
        fun pair(order: Long, pop: ReportPop?, reason: NativePopUnknownReason? = null) =
            ReportCdnObservation(order, CdnProvider.FASTLY, EvidenceConfidence.HIGH, emptyList(), pop, reason, emptyList())
        val observations = listOf(pair(2, tokyo), pair(4, null, NativePopUnknownReason.CONFLICTING_DELIVERY_CODES),
            pair(6, null, NativePopUnknownReason.NO_NATIVE_EVIDENCE),
            pair(8, tokyo.copy(mappingRevision = 4)), pair(10, tokyo.copy(city = PopName("Osaka", "大阪"))))
        val report = PlaybackReport.receive(source.id, source.content, source.terminalUtcMs, source.outcome,
            source.facts, source.network, observations, source.events)
        val groups = report.cdnPairGroups()
        assertEquals(listOf(2L, 4L, 10L), report.cdnPairs().map { it.order })
        assertEquals(listOf(listOf(2L, 8L), listOf(4L, 6L), listOf(10L)), groups.map { group -> group.map { it.order } })
        assertEquals(NativePopUnknownReason.CONFLICTING_DELIVERY_CODES, groups[1].first().nativeUnknown)
        assertEquals("Tokyo, Japan", tokyo.location(Locale.UK))
        assertEquals("日本，东京", tokyo.location(Locale.SIMPLIFIED_CHINESE))
    }
}
