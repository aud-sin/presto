package io.github.aud_sin.presto.tv.playback

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackMediaWindowTest {
    private var now = 0L
    private val evidence = PlaybackTransportEvidence({ now / 1_000_000 }, clockNanos = { now })

    init {
        evidence.startBodyObservation()
    }

    @Test fun aCompleteEmptyWindowDistinguishesIdleFromAnAssociatedRequestAwaitingBody() {
        val request = source(PlaybackLoadRole.AUDIO)
        now = 999_999_999
        assertEquals(PlaybackDownloadSpeed.WaitingForData, speed(listOf(request.ticket)))
        now++
        val waiting = measured(listOf(request.ticket))
        assertEquals(0.0, waiting.mbps, 0.0)
        assertEquals(PlaybackDownloadActivity.WAITING_FOR_DATA, waiting.activity)
        assertEquals(PlaybackDownloadActivity.NO_DOWNLOAD_ACTIVITY, measured().activity)
        assertEquals(PlaybackDownloadSpeed.Unknown, speed(listOf(null)))
    }

    @Test fun initialisationOnTheSameDataSourceNeedsTheActualSpecBeforeExcludingItsBytes() {
        val map = source(null)
        val audio = source(PlaybackLoadRole.AUDIO)
        now = 500_000_000
        receipt(map, 900)
        receipt(audio, 100)
        now = 1_000_000_000
        assertEquals(PlaybackDownloadSpeed.Unknown, speed())
        evidence.observeInitialisation(map.spec)
        assertEquals(0.0008, measured().mbps, 1e-12)
        assertEquals(PlaybackLoadRole.INITIALISATION, evidence.snapshot().bodyIncrements.first().role)
        assertEquals(0L, evidence.snapshot().bodyIncrements.first().mediaBytes)
    }

    @Test fun nativeOrdinarySegmentJoinRequiresOneOriginalReadAndTheLoadId() {
        val video = source(PlaybackLoadRole.VIDEO_CONTAINING, position = 10, length = 4, range = 10L..13L)
        receipt(video, 4)
        evidence.effective(video.ticket, 4)
        assertNull(evidence.ordinarySegment(video.spec, video.ticket.id, PlaybackLoadRole.VIDEO))
        evidence.load(video.spec, PlaybackLoadResult(video.ticket.id, PlaybackLoadRole.VIDEO_CONTAINING,
            PlaybackLoadPhase.COMPLETED, 1))
        assertNull(evidence.ordinarySegment(video.spec, video.ticket.id + 1, PlaybackLoadRole.VIDEO))
        assertNull(evidence.ordinarySegment(video.spec, video.ticket.id, PlaybackLoadRole.AUDIO))
        assertEquals(10L..13L, evidence.ordinarySegment(video.spec, video.ticket.id, PlaybackLoadRole.VIDEO)?.second?.completeRange)
        assertEquals(PlaybackLoadRole.VIDEO_CONTAINING, evidence.snapshot().transfers.single().role)
        source(null, position = 10, length = 4, range = 10L..13L, spec = video.spec)
        assertNull(evidence.ordinarySegment(video.spec, video.ticket.id, PlaybackLoadRole.VIDEO))
    }

    @Test fun concurrentAndRepeatedPhysicalReceiptsCountOnceThroughTheBodyBoundary() {
        val audio = source(PlaybackLoadRole.AUDIO)
        val video = source(PlaybackLoadRole.VIDEO)
        val audioRead = evidence.beginBodyRead(audio.exchange)
        val videoRead = evidence.beginBodyRead(video.exchange)
        now = 225_123_456
        evidence.finishBodyRead(audioRead, 1_000)
        evidence.finishBodyRead(videoRead, 3_000)
        evidence.finishBodyRead(videoRead, 3_000)
        evidence.effective(video.ticket, 3_000)
        val mixed = source(PlaybackLoadRole.VIDEO_CONTAINING)
        receipt(mixed, 2_000)
        val repeated = source(null, spec = mixed.spec)
        receipt(repeated, 2_000)
        now = 1_010_234_567
        val window = measured()
        assertEquals(0.064, window.mbps, 1e-12)
        assertEquals(10_234_567, window.startNanos)
        assertEquals(now, window.endNanos)
        assertEquals(4, evidence.snapshot().bodyIncrements.size)
    }

    @Test fun pendingAndLateAssociationUseTheOriginalOccurrenceAndExpireFromTheRollingWindow() {
        val audio = source(null)
        val pending = evidence.beginBodyRead(audio.exchange)
        now = 1_100_000_000
        assertEquals(PlaybackDownloadSpeed.Unavailable, speed())
        evidence.finishBodyRead(pending, 750, atNanos = 300_000_123)
        assertEquals(PlaybackDownloadSpeed.Unknown, speed())
        now = 1_180_000_000
        evidence.load(audio.spec, PlaybackLoadResult(70, PlaybackLoadRole.AUDIO, PlaybackLoadPhase.STARTED))
        assertEquals(0.006, measured().mbps, 1e-12)
        now = 1_300_000_123
        assertEquals(0.0, measured().mbps, 0.0)
    }

    @Test fun explicitNonMediaAndEmptyFailuresDoNotPoisonAnOtherwiseCoveredWindow() {
        now = 500_000_000
        val excluded = source(null, mayContainMedia = false)
        receipt(excluded, 1_000)
        receipt(source(PlaybackLoadRole.OTHER), 1_000)
        val awaitingMetadata = evidence.beginBodyRead(excluded.exchange)
        val failed = evidence.beginBodyRead(source(PlaybackLoadRole.VIDEO).exchange)
        evidence.finishBodyRead(failed, null)
        now = 1_250_000_000
        assertEquals(0.0, measured().mbps, 0.0)
        evidence.finishBodyRead(awaitingMetadata, 1_000)
    }

    @Test fun ignoredRangePrefixIsUnknownAndLaterInRangePartialBytesStillQualify() {
        val video = source(PlaybackLoadRole.VIDEO, position = 4, length = 6)
        now = 100_000_000
        receipt(video, 4)
        now = 600_000_000
        receipt(video, 3)
        evidence.failed(video.ticket)
        now = 1_050_000_000
        assertEquals(PlaybackDownloadSpeed.Unknown, speed())
        now = 1_120_000_000
        assertEquals(0.000024, measured().mbps, 1e-12)
        val mismatched = source(PlaybackLoadRole.AUDIO, position = 6, range = 3L..8L)
        receipt(mismatched, 2)
        assertEquals(PlaybackDownloadSpeed.Unknown, speed())
    }

    @Test fun anAssociatedRangeRetryKeepsPartialBytesAndAnUnrelatedSubrangeStaysUnknown() {
        now = 300_000_000
        val first = source(PlaybackLoadRole.AUDIO, position = 20, length = 10, range = 20L..29L)
        receipt(first, 4)
        evidence.load(first.spec, PlaybackLoadResult(first.ticket.id, PlaybackLoadRole.AUDIO, PlaybackLoadPhase.FAILED))
        now = 500_000_000
        val retry = source(null, position = 20, length = 10, range = 20L..29L, spec = first.spec)
        receipt(retry, 7)
        evidence.load(first.spec, PlaybackLoadResult(first.ticket.id, PlaybackLoadRole.AUDIO, PlaybackLoadPhase.CANCELLED))
        now = 1_050_000_000
        assertEquals(0.000088, measured().mbps, 1e-12)
        val unassociated = source(null, position = 27, length = 3, range = 27L..29L)
        receipt(unassociated, 2)
        assertEquals(PlaybackDownloadSpeed.Unknown, speed())
    }

    @Test fun lostPotentialMediaDetailRequiresFreshCoverageButLostMetadataDoesNot() {
        val media = source(PlaybackLoadRole.AUDIO)
        val metadata = source(null, mayContainMedia = false)
        now = 100_000_000
        receipt(metadata, 1)
        now = 110_000_000
        receipt(media, 1)
        repeat(4_095) {
            now++
            receipt(metadata, 1)
        }
        now = 1_050_000_000
        assertEquals(0.000008, measured().mbps, 1e-12)
        receipt(metadata, 1)
        assertEquals(PlaybackDownloadSpeed.Unavailable, speed())
        now = 1_120_000_000
        assertEquals(0.0, measured().mbps, 0.0)
    }

    @Test fun sealingStopsLiveEvidenceAndRetainsReceivedPreCutOffBytes() {
        val video = source(PlaybackLoadRole.VIDEO)
        now = 300_000_000
        receipt(video, 5)
        val pending = evidence.beginBodyRead(video.exchange)
        now = 1_200_000_000
        evidence.sealNow()
        evidence.finishBodyRead(pending, 8)
        assertEquals(PlaybackDownloadSpeed.Unavailable, speed())
        assertEquals(5L, evidence.snapshot().bodyIncrements.single().bytes)
        val other = PlaybackTransportEvidence({ now / 1_000_000 }, clockNanos = { now })
        other.startBodyObservation()
        assertNull(other.beginBodyRead(video.exchange))
        now += 1_000_000_000
        assertEquals(0.0, (other.downloadSpeed(emptyList()) as PlaybackDownloadSpeed.Measured).mbps, 0.0)
    }

    private data class Source(val spec: Any, val ticket: PlaybackReadTicket, val exchange: PlaybackExchange)

    private fun source(role: PlaybackLoadRole?, position: Long = 0, length: Long = -1, range: LongRange? = null,
        mayContainMedia: Boolean = true, spec: Any = Any()): Source {
        val ticket = checkNotNull(evidence.begin(spec, position, length))
        if (role != null) evidence.load(spec, PlaybackLoadResult(ticket.id, role, PlaybackLoadPhase.STARTED))
        val response = PlaybackExchange(evidence.identity(), evidence.identity(), 1, "media.example",
            InetAddress.getLoopbackAddress(), if (range == null) 200 else 206, null, range, false, true,
            mayContainMedia = mayContainMedia)
        evidence.exchange(response)
        evidence.handoff(ticket, response)
        return Source(spec, ticket, response)
    }

    private fun receipt(source: Source, bytes: Long) = evidence.finishBodyRead(evidence.beginBodyRead(source.exchange), bytes)
    private fun speed(active: List<PlaybackReadTicket?> = emptyList()) = evidence.downloadSpeed(active)
    private fun measured(active: List<PlaybackReadTicket?> = emptyList()) = speed(active) as PlaybackDownloadSpeed.Measured
}
