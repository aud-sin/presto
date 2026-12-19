package io.github.aud_sin.presto.tv.playback

import androidx.media3.common.C
import io.github.aud_sin.presto.tv.cdn.CdnHttpEvidence
import io.github.aud_sin.presto.tv.cdn.CdnProvider
import io.github.aud_sin.presto.tv.cdn.EvidenceConfidence
import io.github.aud_sin.presto.tv.cdn.PopDeliveryRole
import io.github.aud_sin.presto.tv.geoip.testNative
import io.github.aud_sin.presto.tv.measurement.DnsAnswer
import io.github.aud_sin.presto.tv.measurement.DnsAttempt
import io.github.aud_sin.presto.tv.measurement.DnsLookup
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsRecordType
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.parseAddress
import java.net.InetAddress
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackTransportEvidenceTest {
    private var now = 100L
    private val evidence = PlaybackTransportEvidence({ now }, testNative())
    private val peer = checkNotNull(parseAddress("151.101.1.57"))

    @Test fun mediaLoadsRequirePositiveVideoFormatEvidenceFromTheSameLoad() {
        val video = "avc1.640028"
        val audio = "mp4a.40.2"
        assertEquals(PlaybackLoadRole.VIDEO, playbackLoadRole(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_VIDEO, video, null))
        assertEquals(PlaybackLoadRole.VIDEO_CONTAINING,
            playbackLoadRole(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_DEFAULT, "$video,$audio", null))
        assertEquals(PlaybackLoadRole.UNKNOWN, playbackLoadRole(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_VIDEO, null, null))
        assertEquals(PlaybackLoadRole.UNKNOWN, playbackLoadRole(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_VIDEO, audio, null))
        assertEquals(PlaybackLoadRole.UNKNOWN, playbackLoadRole(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_AUDIO, video, null))
        assertEquals(PlaybackLoadRole.AUDIO, playbackLoadRole(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_AUDIO, audio, null))
        assertEquals(PlaybackLoadRole.AUDIO, playbackLoadRole(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_DEFAULT, audio, "audio/mp4a-latm"))
        assertEquals(PlaybackLoadRole.OTHER, playbackLoadRole(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_TEXT, "wvtt", "text/vtt"))
        assertEquals(PlaybackLoadRole.UNKNOWN, playbackLoadRole(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_TEXT, video, "text/vtt"))
        assertEquals(PlaybackLoadRole.PLAYLIST, playbackLoadRole(C.DATA_TYPE_MANIFEST, C.TRACK_TYPE_VIDEO, video, null))
        assertEquals(PlaybackLoadRole.INITIALISATION,
            playbackLoadRole(C.DATA_TYPE_MEDIA_INITIALIZATION, C.TRACK_TYPE_VIDEO, video, null))
    }

    @Test fun sameSpecIdentityCanAssociateReadBeforeNativeLoadAndQualifyPassiveEvidence() {
        val spec = Any()
        val ticket = checkNotNull(evidence.begin(spec, 0, 10))
        val exchange = exchange(http = CdnHttpEvidence(servedBy = listOf("cache-lhr10001-LHR, cache-nrt10123-NRT"),
            cache = listOf("MISS, HIT"), via = listOf("1.1 varnish")))
        read(ticket, exchange, 10, 10)
        assertNull(evidence.snapshot().latest)
        evidence.load(spec, result(1, PlaybackLoadRole.VIDEO, PlaybackLoadPhase.COMPLETED))
        val delivery = checkNotNull(evidence.snapshot().latest)
        assertEquals(10L, delivery.completeObjectBytes)
        assertEquals(CdnProvider.FASTLY, delivery.attribution.provider)
        assertEquals(EvidenceConfidence.HIGH, delivery.attribution.confidence)
        assertEquals("NRT", delivery.nativePop?.code?.value)
        assertEquals(listOf(PopDeliveryRole.FASTLY_CACHED_SHIELD, PopDeliveryRole.FASTLY_DELIVERY),
            delivery.nativePop?.evidence?.map { it.role })
        assertTrue(delivery.nativePop?.mappingVersion != null)
    }

    @Test fun manifestAudioUnlinkedResumeAndAmbiguousIdentityCannotPublishNetworkEvidence() {
        val first = Any()
        val second = Any()
        val unmatched = Any()
        val ambiguous = Any()
        for (spec in listOf(first, second, unmatched, ambiguous)) {
            read(checkNotNull(evidence.begin(spec, 0, 5)), exchange(), 5, 5)
        }
        evidence.load(first, result(1, PlaybackLoadRole.AUDIO))
        evidence.load(second, result(2, PlaybackLoadRole.OTHER))
        evidence.load(Any(), result(3, PlaybackLoadRole.VIDEO))
        evidence.load(ambiguous, result(4, PlaybackLoadRole.VIDEO))
        evidence.load(ambiguous, result(5, PlaybackLoadRole.VIDEO))
        val snapshot = evidence.snapshot()
        assertNull(snapshot.latest)
        assertEquals(listOf(PlaybackLoadRole.AUDIO, PlaybackLoadRole.OTHER, PlaybackLoadRole.UNKNOWN, PlaybackLoadRole.UNKNOWN),
            snapshot.transfers.map { it.role })
        assertTrue(snapshot.transfers.all { it.effectiveBytes == 5L })
    }

    @Test fun aProviderCanBeEstablishedWithoutAMappedDeliveryLocation() {
        val spec = Any()
        val response = exchange(http = CdnHttpEvidence(servedBy = listOf("cache-zzq10123-ZZQ"), cache = listOf("HIT"),
            via = listOf("1.1 varnish")))
        read(checkNotNull(evidence.begin(spec, 0, 5)), response, 5, 5)
        evidence.load(spec, result(1, PlaybackLoadRole.VIDEO))
        val delivery = checkNotNull(evidence.snapshot().latest)
        assertEquals(CdnProvider.FASTLY, delivery.attribution.provider)
        assertNull(delivery.nativePop?.geography)
    }

    @Test fun partialFailedReadRetainsVideoDeliveryButNeverClaimsCompleteObject() {
        val spec = Any()
        val ticket = checkNotNull(evidence.begin(spec, 3, 10))
        val response = exchange(status = 206, range = 3L..12L)
        read(ticket, response, 7, 5)
        evidence.failed(ticket)
        evidence.load(spec, result(1, PlaybackLoadRole.VIDEO, PlaybackLoadPhase.FAILED))
        val observed = checkNotNull(evidence.snapshot().latest)
        assertEquals(PlaybackLoadPhase.FAILED, observed.outcome)
        assertEquals(7L, observed.httpBodyBytes)
        assertEquals(5L, observed.effectiveBytes)
        assertNull(observed.completeObjectBytes)
    }

    @Test fun ignoredRangeSeparatesSkippedHttpBytesFromCompleteEffectiveObject() {
        val spec = Any()
        val ticket = checkNotNull(evidence.begin(spec, 3, 4))
        read(ticket, exchange(), 8, 4)
        evidence.load(spec, result(1, PlaybackLoadRole.VIDEO, PlaybackLoadPhase.COMPLETED))
        val observed = checkNotNull(evidence.snapshot().latest)
        assertEquals(4L, observed.completeObjectBytes)
        assertEquals(8L, observed.httpBodyBytes)
        assertEquals(4L, observed.effectiveBytes)
        assertEquals(4L, evidence.snapshot().bodyIncrements.single().mediaBytes)
    }

    @Test fun incrementsKeepOriginalOccurrenceAndJoinEachRoleToItsOwnExchange() {
        val video = Any()
        val audio = Any()
        val videoRead = checkNotNull(evidence.begin(video, 0, 4))
        val audioRead = checkNotNull(evidence.begin(audio, 0, 5))
        val videoResponse = exchange()
        val audioResponse = exchange()
        read(videoRead, videoResponse, 2, 2)
        now = 103
        read(audioRead, audioResponse, 5, 5)
        now = 105
        evidence.body(videoResponse, 2)
        evidence.effective(videoRead, 2)

        assertTrue(evidence.snapshot().bodyIncrements.all { it.loadId == null && it.mediaBytes == null })
        evidence.load(audio, PlaybackLoadResult(2, PlaybackLoadRole.AUDIO, PlaybackLoadPhase.COMPLETED, 104, 0L..99L))
        evidence.load(video, PlaybackLoadResult(1, PlaybackLoadRole.VIDEO, PlaybackLoadPhase.COMPLETED, 105, 0L..99L))
        val snapshot = evidence.snapshot()
        val increments = snapshot.bodyIncrements
        assertEquals(listOf(100L, 103L, 105L), increments.map { it.occurredAtMs })
        assertEquals(listOf(1L, 2L, 1L), increments.map { it.loadId })
        assertEquals(listOf(0L, 0L, 2L), increments.map { it.bodyOffset })
        assertEquals(listOf(2L, 5L, 2L), increments.map { it.mediaBytes })
        assertEquals(audioResponse.connectionId, increments[1].connectionId)
        assertEquals(audioResponse.callId, increments[1].callId)
        assertEquals(audioResponse.exchangeId, increments[1].exchangeId)
        assertEquals(1L, snapshot.latest?.loadId)
        assertEquals(listOf(0L..3L, 0L..4L), snapshot.transfers.map { it.completeRange })
        assertEquals(listOf(105L, 104L), snapshot.transfers.map { it.completedAtMs })
    }

    @Test fun repeatedRangesContributeNetworkBytesWithoutCreatingCoverage() {
        val spec = Any()
        repeat(2) {
            val ticket = checkNotNull(evidence.begin(spec, 3, 10))
            read(ticket, exchange(status = 206, range = 3L..12L), 6, 6)
        }
        evidence.load(spec, result(1, PlaybackLoadRole.VIDEO, PlaybackLoadPhase.COMPLETED))
        val snapshot = evidence.snapshot()
        assertEquals(12L, snapshot.bodyIncrements.sumOf { it.mediaBytes ?: 0L })
        assertEquals(listOf(3L..8L, 3L..8L), snapshot.transfers.map { it.effectiveRange })
        assertTrue(snapshot.transfers.all { it.completeRange == null })
    }

    @Test fun retriesWithTheOriginalSpecKeepAllPhysicalBytesAndOneCompletion() {
        val spec = Any()
        val partial = checkNotNull(evidence.begin(spec, 3, 10))
        read(partial, exchange(status = 206, range = 3L..12L), 6, 6)
        evidence.failed(partial)
        repeat(2) {
            read(checkNotNull(evidence.begin(spec, 3, 10)), exchange(status = 206, range = 3L..12L), 10, 10)
        }
        evidence.load(spec, result(1, PlaybackLoadRole.VIDEO, PlaybackLoadPhase.COMPLETED))
        val snapshot = evidence.snapshot()
        assertEquals(26L, snapshot.bodyIncrements.sumOf { it.mediaBytes ?: 0L })
        assertEquals(listOf(3L..12L), snapshot.transfers.mapNotNull { it.completeRange })
    }

    @Test fun distinctSubrangeSpecCannotCompleteTheOriginalLogicalWindow() {
        val spec = Any()
        val first = checkNotNull(evidence.begin(spec, 0, 10))
        val resume = checkNotNull(evidence.begin(Any(), 5, 5))
        read(first, exchange(status = 206, range = 0L..9L), 5, 5)
        read(resume, exchange(status = 206, range = 5L..9L), 5, 5)
        evidence.load(spec, result(1, PlaybackLoadRole.VIDEO, PlaybackLoadPhase.COMPLETED))
        val snapshot = evidence.snapshot()
        assertEquals(listOf(1L, null), snapshot.bodyIncrements.map { it.loadId })
        assertTrue(snapshot.transfers.all { it.completeRange == null })
    }

    @Test fun incompatibleSpecIdentityCannotQualifyTheSameNativeLoad() {
        val first = Any()
        val other = Any()
        for (spec in listOf(first, other)) {
            read(checkNotNull(evidence.begin(spec, 0, 5)), exchange(), 5, 5)
            evidence.load(spec, result(1, PlaybackLoadRole.AUDIO, PlaybackLoadPhase.COMPLETED))
        }
        val snapshot = evidence.snapshot()
        assertTrue(snapshot.transfers.all { it.loadId == null && it.completeRange == null })
        assertEquals(10L, snapshot.bodyIncrements.sumOf { it.bytes })
    }

    @Test fun evictedBodyDetailIsReportedWithoutRewritingTheExchangeTotal() {
        val ticket = checkNotNull(evidence.begin(Any(), 0, -1))
        val response = exchange(contentLength = null)
        evidence.handoff(ticket, response)
        repeat(4_097) { i -> evidence.body(response, 1, 100L + i) }
        val snapshot = evidence.snapshot()
        assertEquals(100L, snapshot.bodyEvidenceLostThroughMs)
        assertEquals(101L, snapshot.bodyIncrements.first().occurredAtMs)
        assertEquals(1L, snapshot.bodyIncrements.first().bodyOffset)
        assertEquals(4_097L, snapshot.exchanges.single().bodyBytes)
    }

    @Test fun unknownLengthRequiresObservedEndAndMixedMediaHasNoExclusiveCompletion() {
        val snapshots = listOf(PlaybackLoadRole.AUDIO, PlaybackLoadRole.VIDEO, PlaybackLoadRole.VIDEO_CONTAINING)
        for ((i, role) in snapshots.withIndex()) {
            val spec = Any()
            val ticket = checkNotNull(evidence.begin(spec, 0, -1))
            val response = exchange(contentLength = null)
            read(ticket, response, 5, 5)
            if (role != PlaybackLoadRole.VIDEO) evidence.body(response, -1)
            evidence.load(spec, result(i.toLong() + 1, role, PlaybackLoadPhase.COMPLETED))
        }
        val snapshot = evidence.snapshot()
        assertEquals(listOf(0L..4L, null, null), snapshot.transfers.map { it.completeRange })
        assertEquals(3L, snapshot.latest?.loadId)
        assertNull(snapshot.latest?.completeObjectBytes)
    }

    @Test fun responseShorterThanDeclaredAndOccurrenceAfterCutOffStayUnqualified() {
        val transport = PlaybackHttpSession(
            bind = { error("Unexpected socket binding in an offline evidence test.") },
            resolve = { _, _ -> error("Unexpected DNS lookup in an offline evidence test.") },
            elapsedMs = { now },
            cancelOn = { it.run() },
            evidence = evidence,
        )
        val spec = Any()
        val ticket = checkNotNull(evidence.begin(spec, 0, 10))
        val response = exchange(contentLength = 9)
        read(ticket, response, 9, 9)
        now = 101
        evidence.body(response, 1)
        evidence.effective(ticket, 1)
        evidence.load(spec, PlaybackLoadResult(1, PlaybackLoadRole.AUDIO, PlaybackLoadPhase.COMPLETED, 101))
        assertNull(evidence.snapshot().transfers.single().completeRange)
        assertEquals(100L, transport.seal(100))
        assertNull(transport.seal(101))
        assertEquals(100L, evidence.snapshot().cutOffMs)
        assertEquals(listOf(9L), evidence.snapshot().bodyIncrements.map { it.bytes })
        assertNull(evidence.snapshot().transfers.single().completeRange)
    }

    @Test fun foreignTicketAndExchangeCannotQualifyInAnotherSession() {
        val other = PlaybackTransportEvidence({ now })
        val spec = Any()
        val ticket = checkNotNull(evidence.begin(spec, 0, 5))
        val response = exchange()
        other.begin(spec, 0, 5)
        other.exchange(response)
        other.handoff(ticket, response)
        other.body(response, 5)
        other.effective(ticket, 5)
        assertNull(other.readIdentity(ticket))
        assertTrue(other.snapshot().bodyIncrements.isEmpty())
        assertEquals(0L, other.snapshot().transfers.single().effectiveBytes)
        assertTrue(evidence.snapshot().bodyIncrements.isEmpty())
    }

    @Test fun anEmptyOrNonMediaHttpResponseCannotQualifyEvenWithEffectiveCounts() {
        for ((id, response, body) in listOf(Triple(1L, exchange(), 0L), Triple(2L, exchange(status = 302), 10L))) {
            val spec = Any()
            read(checkNotNull(evidence.begin(spec, 0, 10)), response, body, 2)
            evidence.load(spec, result(id, PlaybackLoadRole.VIDEO))
        }
        assertNull(evidence.snapshot().latest)
    }

    @Test fun olderDelayedAssociationDoesNotReplaceNewerReadAndSealRejectsAllLateWork() {
        val old = Any()
        val newer = Any()
        read(checkNotNull(evidence.begin(old, 0, 10)), exchange(), 7, 7)
        now = 101
        val ticket = checkNotNull(evidence.begin(newer, 0, 10))
        val response = exchange()
        read(ticket, response, 7, 7)
        evidence.load(newer, result(2, PlaybackLoadRole.VIDEO))
        evidence.load(old, result(1, PlaybackLoadRole.VIDEO))
        evidence.seal(102)
        evidence.seal(103)
        evidence.body(response, 3)
        evidence.effective(ticket, 3)
        evidence.load(newer, result(2, PlaybackLoadRole.VIDEO, PlaybackLoadPhase.COMPLETED))
        val snapshot = evidence.snapshot()
        assertEquals(102L, snapshot.cutOffMs)
        assertEquals(2L, snapshot.latest?.loadId)
        assertEquals(7L, snapshot.latest?.effectiveBytes)
        assertNull(snapshot.latest?.completeObjectBytes)
        assertNull(evidence.begin(Any(), 0, 10))
        assertNull(PlaybackTransportEvidence({ now }).snapshot().latest)
    }

    @Test fun onlyTheFirstValidEffectiveReadCanEstablishAnExchangeOccurrence() {
        val spec = Any()
        val response = exchange()
        val ticket = checkNotNull(evidence.begin(spec, 3, 5))
        evidence.load(spec, result(1, PlaybackLoadRole.VIDEO))
        evidence.handoff(ticket, response)
        evidence.body(response, 3)
        assertNull(evidence.snapshot().latest)
        evidence.effective(ticket, 0)
        evidence.effective(ticket, 1)
        evidence.body(response, 5)
        evidence.effective(ticket, 1)
        assertNull(evidence.snapshot().latest)

        val retry = checkNotNull(evidence.begin(spec, 3, 5))
        val replacement = exchange(status = 206, range = 3L..7L)
        now++
        read(retry, replacement, 2, 2)
        now++
        evidence.handoff(retry, replacement)
        evidence.body(replacement, 3)
        evidence.effective(retry, 3)
        evidence.load(spec, result(1, PlaybackLoadRole.VIDEO, PlaybackLoadPhase.CANCELLED))
        val delivery = evidence.snapshot().qualified.single()
        assertEquals(replacement.exchangeId, delivery.exchangeId)
        assertEquals(101L, delivery.firstReadAtMs)
        assertEquals(5L, delivery.effectiveBytes)
        assertEquals(PlaybackLoadPhase.CANCELLED, delivery.outcome)
    }

    @Test fun equalTimestampsUseUnderlyingWorkerOrderOrKeepLatestUnknown() {
        val first = Any()
        val second = Any()
        val third = Any()
        read(checkNotNull(evidence.begin(first, 0, 10)), exchange(), 3, 3)
        read(checkNotNull(evidence.begin(second, 0, 10)), exchange(), 3, 3)
        evidence.load(second, result(2, PlaybackLoadRole.VIDEO))
        evidence.load(first, result(1, PlaybackLoadRole.VIDEO))
        assertEquals(2L, evidence.snapshot().latest?.loadId)

        val worker = FutureTask { read(checkNotNull(evidence.begin(third, 0, 10)), exchange(), 3, 3) }
        Thread(worker).start()
        worker.get(5, TimeUnit.SECONDS)
        evidence.load(third, result(3, PlaybackLoadRole.VIDEO))
        assertEquals(3, evidence.snapshot().qualified.size)
        assertNull(evidence.snapshot().latest)

        val fourth = Any()
        now++
        read(checkNotNull(evidence.begin(fourth, 0, 10)), exchange(), 3, 3)
        evidence.load(fourth, result(4, PlaybackLoadRole.VIDEO))
        assertEquals(4L, evidence.snapshot().latest?.loadId)
    }

    @Test fun completedLoadAndLaterBytesCannotEraseConfirmedPreCutOffPartialDelivery() {
        val spec = Any()
        val ticket = checkNotNull(evidence.begin(spec, 0, 5))
        val response = exchange()
        read(ticket, response, 2, 2)
        now++
        evidence.body(response, 3)
        evidence.effective(ticket, 3)
        evidence.load(spec, PlaybackLoadResult(1, PlaybackLoadRole.VIDEO, PlaybackLoadPhase.COMPLETED, now))
        evidence.load(spec, PlaybackLoadResult(1, PlaybackLoadRole.VIDEO, PlaybackLoadPhase.STARTED, 99))
        evidence.seal(100)
        val retained = evidence.snapshot().qualified.single()
        assertEquals(100L, retained.firstReadAtMs)
        assertEquals(2L, retained.httpBodyBytes)
        assertEquals(2L, retained.effectiveBytes)
        assertEquals(PlaybackLoadPhase.STARTED, retained.outcome)
        assertNull(retained.completeObjectBytes)
    }

    @Test fun anUnrelatedHandoffCannotMixTwoExchanges() {
        val spec = Any()
        val ticket = checkNotNull(evidence.begin(spec, 0, 5))
        read(ticket, exchange(), 3, 3)
        evidence.load(spec, result(1, PlaybackLoadRole.VIDEO))
        evidence.handoff(ticket, exchange())
        assertNull(evidence.snapshot().latest)
    }

    @Test fun unrelatedTrafficDoesNotEvictTheLatestStillApplicableDelivery() {
        val spec = Any()
        val response = exchange()
        read(checkNotNull(evidence.begin(spec, 0, 5)), response, 3, 3)
        evidence.load(spec, result(1, PlaybackLoadRole.VIDEO))
        repeat(140) { index ->
            val manifest = Any()
            now++
            read(checkNotNull(evidence.begin(manifest, 0, 5)), exchange(), 2, 2)
            evidence.load(manifest, result(index + 2L, PlaybackLoadRole.OTHER))
        }
        assertEquals(response.exchangeId, evidence.snapshot().latest?.exchangeId)
        evidence.sealNow()
        assertEquals(response.exchangeId, evidence.snapshot().latest?.exchangeId)
    }

    @Test fun passiveRefinementKeepsEachExchangesOwnPeerDnsAndProvider() {
        val oldSpec = Any()
        val newSpec = Any()
        val oldHost = "media.example"
        val oldDns = DnsLookup(oldHost, "fixture", DnsStatus.RESOLVED, listOf(checkNotNull(peer.hostAddress)), listOf(
            DnsAttempt(oldHost, DnsProtocol.UDP, DnsStatus.TRUNCATED,
                records = listOf(DnsAnswer(oldHost, "CNAME", "wrong.akamaized.net", 30))),
            DnsAttempt(oldHost, DnsProtocol.TCP, DnsStatus.ANSWERED, peer = "192.0.2.53:53", verifiedBinding = true,
                records = listOf(DnsAnswer(oldHost, "CNAME", "edge.fastly.net", 30)), addresses = listOf(peer)),
        ))
        val old = exchange(hostname = oldHost, resolution = PlaybackResolution(listOf(peer), listOf(oldDns)),
            http = CdnHttpEvidence(servedBy = listOf("cache-nrt10123-NRT"), cache = listOf("HIT"), via = listOf("1.1 varnish")))
        read(checkNotNull(evidence.begin(oldSpec, 0, 5)), old, 3, 3)
        now++
        val newPeer = checkNotNull(parseAddress("17.253.0.1"))
        val new = exchange(hostname = "edge.akamaized.net", actualPeer = newPeer,
            http = CdnHttpEvidence(server = listOf("AkamaiGHost")),
            resolution = PlaybackResolution(listOf(newPeer), listOf(oldDns.copy(addresses = listOf(checkNotNull(newPeer.hostAddress))))))
        read(checkNotNull(evidence.begin(newSpec, 0, 5)), new, 3, 3)
        evidence.load(newSpec, result(2, PlaybackLoadRole.VIDEO))
        evidence.load(oldSpec, result(1, PlaybackLoadRole.VIDEO))
        val snapshot = evidence.snapshot()
        val historical = snapshot.qualified.first()
        assertEquals(CdnProvider.FASTLY, historical.attribution.provider)
        assertEquals("NRT", historical.nativePop?.code?.value)
        assertEquals(PlaybackDeliveryDns("fixture", DnsStatus.RESOLVED, DnsRecordType.A, DnsProtocol.TCP, 4, true),
            historical.dns)
        val latest = checkNotNull(snapshot.latest)
        assertEquals(new.exchangeId, latest.exchangeId)
        assertEquals(newPeer, latest.attribution.socketPeer?.address)
        assertEquals(CdnProvider.AKAMAI, latest.attribution.provider)
        assertNull(latest.dns)
        assertNull(latest.nativePop?.geography)
    }

    private fun exchange(status: Int = 200, range: LongRange? = null, http: CdnHttpEvidence = CdnHttpEvidence(),
        contentLength: Long? = 10, hostname: String = "edge.fastly.net", actualPeer: InetAddress = peer,
        resolution: PlaybackResolution? = null) =
        PlaybackExchange(evidence.identity(), evidence.identity(), evidence.identity(), hostname, actualPeer,
            status, contentLength, range, false, true).also { evidence.exchange(it, http, resolution) }

    private fun result(id: Long, role: PlaybackLoadRole, phase: PlaybackLoadPhase = PlaybackLoadPhase.STARTED) =
        PlaybackLoadResult(id, role, phase)

    private fun read(ticket: PlaybackReadTicket, exchange: PlaybackExchange, http: Long, used: Int) {
        evidence.handoff(ticket, exchange)
        evidence.body(exchange, http)
        evidence.effective(ticket, used)
    }

    private fun PlaybackTransportEvidence.body(exchange: PlaybackExchange, count: Long, atMs: Long = now) {
        finishBodyRead(beginBodyRead(exchange), count, atMs * 1_000_000)
    }
}
