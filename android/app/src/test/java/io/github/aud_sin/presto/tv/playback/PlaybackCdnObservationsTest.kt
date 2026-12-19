package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.cdn.CdnHttpEvidence
import io.github.aud_sin.presto.tv.cdn.CdnPeerRoute
import io.github.aud_sin.presto.tv.cdn.CdnProvider
import io.github.aud_sin.presto.tv.geoip.AtomicGeoIpStorage
import io.github.aud_sin.presto.tv.geoip.GeoIpOutcome
import io.github.aud_sin.presto.tv.geoip.GeoIpTestWorker
import io.github.aud_sin.presto.tv.geoip.ManualGeoIpClock
import io.github.aud_sin.presto.tv.geoip.POSITIVE_TTL_MS
import io.github.aud_sin.presto.tv.geoip.TEST_IP
import io.github.aud_sin.presto.tv.geoip.TEST_IP_2
import io.github.aud_sin.presto.tv.geoip.countryOnly
import io.github.aud_sin.presto.tv.geoip.estimate
import io.github.aud_sin.presto.tv.geoip.testGeography
import io.github.aud_sin.presto.tv.geoip.testLookup
import io.github.aud_sin.presto.tv.geoip.testNative
import io.github.aud_sin.presto.tv.measurement.parseAddress
import io.github.aud_sin.presto.tv.ui.currentReportCdnGroups
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlaybackCdnObservationsTest {
    @get:Rule val directory = TemporaryFolder()
    private val clock = ManualGeoIpClock()
    private var tick = 10_000L
    private val sink = PlaybackTransportEvidence({ tick }, testNative(), networkHandle = 1)

    @Test(timeout = 10_000)
    fun lateAuthorityReceivesOnlyTheCurrentDeliveryAndLeavesMediaAccountingIntact() = GeoIpTestWorker().use { worker ->
        val addresses = LinkedBlockingQueue<String>()
        val authority = worker.open(AtomicGeoIpStorage(directory.root), clock, testLookup { address ->
            addresses.add(address.text)
            GeoIpOutcome.Success(testGeography)
        })
        authority.grantConsent()
        sink.geoIpForeground(true)
        deliver(connection = 1)
        deliver(connection = 2, ip = TEST_IP_2)
        deliver(connection = 2, ip = TEST_IP_2)
        val media = sink.snapshot()
        sink.receiveGeoIpContext(authority)
        assertEquals(TEST_IP_2, addresses.poll(2, TimeUnit.SECONDS))
        worker.drain()
        assertEquals(testGeography, sink.networkReadout()?.location()?.online)
        assertEquals(media, sink.snapshot())
        deliver(connection = 2, ip = TEST_IP_2)
        worker.drain()
        assertEquals(testGeography, sink.networkReadout()?.location()?.online)
        assertNull(addresses.poll())
    }

    @Test(timeout = 10_000)
    fun lateAuthorityCannotUseDeliveryFromBeforeTheCurrentGrantOrAfterSeal() = GeoIpTestWorker().use { worker ->
        val addresses = LinkedBlockingQueue<String>()
        val authority = worker.open(AtomicGeoIpStorage(directory.root), clock, testLookup { address ->
            addresses.add(address.text)
            GeoIpOutcome.Success(testGeography)
        })
        sink.geoIpForeground(true)
        deliver(connection = 1)
        clock.advance(3_000)
        tick = clock.elapsed
        authority.grantConsent()
        sink.receiveGeoIpContext(authority)
        deliver(connection = 1)
        worker.drain()
        assertNull(addresses.poll())
        sink.sealNow()
        sink.geoIpForeground(true)
        assertNull(sink.begin(Any(), 0, 10))
        val endedBeforeOpening = PlaybackTransportEvidence({ tick }, testNative(), networkHandle = 2)
        endedBeforeOpening.geoIpForeground(true)
        endedBeforeOpening.sealNow()
        endedBeforeOpening.receiveGeoIpContext(authority)
        worker.drain()
        assertNull(addresses.poll())
    }

    @Test(timeout = 10_000)
    fun foregroundLossAndNetworkReplacementFenceLateResults() = GeoIpTestWorker().use { worker ->
        val calls = LinkedBlockingQueue<Continuation<GeoIpOutcome>>()
        val authority = worker.open(AtomicGeoIpStorage(directory.root), clock, testLookup {
            suspendCoroutine { calls.add(it) }
        })
        authority.grantConsent()
        deliver(connection = 1)
        sink.receiveGeoIpContext(authority)
        worker.drain()
        assertNull(calls.poll())
        sink.geoIpForeground(true)
        val late = requireNotNull(calls.poll(2, TimeUnit.SECONDS))
        sink.geoIpForeground(false)
        authority.attachContext(10_000, 2)
        late.resume(GeoIpOutcome.Success(testGeography))
        worker.drain()
        sink.geoIpForeground(true)
        worker.drain()
        assertNull(calls.poll())
        assertNull(sink.networkReadout()?.location()?.online)
        assertTrue(currentReportCdnGroups(sink.cdnEvidence()).none { it.estimated })
    }

    @Test(timeout = 10_000)
    fun networkReadoutUsesTheSameConnectionAndCurrentReportReaggregatesAfterWithdrawal() = GeoIpTestWorker().use { worker ->
        val calls = LinkedBlockingQueue<Continuation<GeoIpOutcome>>()
        val authority = worker.open(AtomicGeoIpStorage(directory.root), clock, testLookup {
            suspendCoroutine { calls.add(it) }
        })
        authority.grantConsent()
        sink.receiveGeoIpContext(authority)
        sink.geoIpForeground(true)
        deliver(connection = 1, effective = 0)
        deliver(connection = 1, role = PlaybackLoadRole.AUDIO)
        deliver(connection = 1, ip = "198.18.0.1")
        val fastly = CdnHttpEvidence(servedBy = listOf("cache-nrt10123-NRT"), cache = listOf("HIT"), via = listOf("1.1 varnish"))
        deliver(connection = 2, hostname = "video.fastly.net", http = fastly)
        worker.drain()
        assertNull(calls.poll())
        assertNotNull(sink.networkReadout()?.location()?.native)
        deliver(connection = 3)
        val reply = requireNotNull(calls.poll(2, TimeUnit.SECONDS))
        deliver(connection = 3)
        reply.resume(GeoIpOutcome.Success(testGeography))
        worker.drain()
        assertEquals(testGeography, sink.networkReadout()?.location()?.online)
        sink.sealNow()
        val detached = sink.cdnEvidence()
        val stored = detached.persistent()
        val groups = currentReportCdnGroups(detached)
        assertEquals(1, groups.count { it.estimated })
        assertEquals(listOf(CdnProvider.AKAMAI, CdnProvider.FASTLY, CdnProvider.AKAMAI), groups.map { it.provider })
        authority.withdrawConsent()
        authority.grantConsent()
        assertEquals(listOf(CdnProvider.AKAMAI, CdnProvider.FASTLY),
            currentReportCdnGroups(detached).map { it.provider })
        assertEquals(stored, detached.persistent())
        assertNull(calls.poll())
    }

    @Test(timeout = 12_000)
    fun foregroundEvidenceRefinesItsOriginalObservationWithoutNetworkPresentation() = GeoIpTestWorker().use { worker ->
        val calls = LinkedBlockingQueue<Continuation<GeoIpOutcome>>()
        val authority = worker.open(AtomicGeoIpStorage(directory.root), clock, testLookup {
            suspendCoroutine { calls.add(it) }
        })
        authority.grantConsent()
        sink.receiveGeoIpContext(authority)
        val original = deliver(connection = 1, phase = PlaybackLoadPhase.FAILED)
        assertNull(calls.poll())
        assertEquals(PlaybackLoadPhase.FAILED, sink.snapshot().latest?.outcome)
        sink.geoIpForeground(true)
        val firstReply = requireNotNull(calls.poll(2, TimeUnit.SECONDS))
        deliver(connection = 1)
        assertEquals(original.peer, sink.snapshot().latest?.peer)
        deliver(ip = TEST_IP_2, connection = 2)
        assertEquals(TEST_IP_2, sink.networkReadout()?.peer)
        assertNull(sink.networkReadout()?.location()?.online)
        clock.advance(2_000)
        firstReply.resume(GeoIpOutcome.Success(testGeography))
        val secondReply = requireNotNull(calls.poll(2, TimeUnit.SECONDS))
        assertNull(sink.networkReadout()?.location()?.online)
        assertEquals(listOf(testGeography, null), sink.cdnEvidence().pairs().map { it.location.online })
        secondReply.resume(GeoIpOutcome.Success(countryOnly))
        worker.drain()
        assertEquals(countryOnly, sink.networkReadout()?.location()?.online)
        assertEquals(listOf(testGeography, null, countryOnly), sink.cdnEvidence().pairs().map { it.location.online })

        sink.sealNow()
        val detached = sink.cdnEvidence()
        assertEquals(3, detached.pairs().size)
        assertTrue(detached.persistent().all { it.provider == CdnProvider.AKAMAI && it.native?.geography == null })
        clock.advance(POSITIVE_TTL_MS)
        assertEquals(listOf(PlaybackCdnPair(CdnProvider.AKAMAI, PlaybackCdnLocation(null, null))), detached.pairs())
        assertTrue(currentReportCdnGroups(detached).none { it.estimated })
        authority.withdrawConsent()
        authority.grantConsent()
        assertNull(calls.poll())
        assertEquals(1, detached.pairs().size)
    }

    @Test(timeout = 10_000)
    fun outstandingReplyCannotEnterDetachedEvidenceAfterTermination() = GeoIpTestWorker().use { worker ->
        val calls = LinkedBlockingQueue<Continuation<GeoIpOutcome>>()
        val authority = worker.open(AtomicGeoIpStorage(directory.root), clock, testLookup {
            suspendCoroutine { calls.add(it) }
        })
        authority.grantConsent()
        sink.receiveGeoIpContext(authority)
        sink.geoIpForeground(true)
        deliver(connection = 1)
        val late = requireNotNull(calls.poll(2, TimeUnit.SECONDS))
        sink.sealNow()
        val detached = sink.cdnEvidence()
        late.resume(GeoIpOutcome.Success(testGeography))
        worker.drain()
        assertNull(detached.pairs().single().location.online)
        assertNull(authority.estimate())
    }

    @Test
    fun passivePairsSurviveTransportWindowEvictionAndKeepTheirOwnEvidence() {
        deliver(connection = 1, role = PlaybackLoadRole.AUDIO)
        deliver(connection = 1, effective = 0)
        val first = deliver(connection = 1)
        val fastly = CdnHttpEvidence(servedBy = listOf("cache-nrt10123-NRT"), cache = listOf("HIT"), via = listOf("1.1 varnish"))
        repeat(70) {
            deliver(connection = 2, hostname = "video.fastly.net", http = fastly)
        }
        assertTrue(sink.snapshot().qualified.none { it.exchangeId == first.exchangeId })
        val snapshot = sink.cdnEvidence()
        assertEquals(listOf(CdnProvider.AKAMAI, CdnProvider.FASTLY), snapshot.pairs().map { it.provider })
        assertNull(snapshot.pairs()[0].location.native)
        assertNotNull(snapshot.pairs()[1].location.native)
        assertEquals(71, snapshot.persistent().size)
    }

    private fun deliver(ip: String = TEST_IP, connection: Long, role: PlaybackLoadRole = PlaybackLoadRole.VIDEO,
        phase: PlaybackLoadPhase = PlaybackLoadPhase.COMPLETED, effective: Int = 5,
        hostname: String = "video.akamaiedge.net", http: CdnHttpEvidence = CdnHttpEvidence()): PlaybackExchange {
        tick++
        val spec = Any()
        val ticket = requireNotNull(sink.begin(spec, 0, 10))
        val id = sink.identity()
        val exchange = PlaybackExchange(id, id, connection, hostname, requireNotNull(parseAddress(ip)),
            200, 10, null, false, true, peerRoute = CdnPeerRoute.DIRECT)
        sink.exchange(exchange, http)
        sink.handoff(ticket, exchange)
        sink.load(spec, PlaybackLoadResult(id, role, PlaybackLoadPhase.STARTED))
        if (effective > 0) {
            sink.finishBodyRead(sink.beginBodyRead(exchange), effective.toLong())
            sink.effective(ticket, effective)
        }
        sink.load(spec, PlaybackLoadResult(id, role, phase))
        return exchange
    }

}
