package io.github.aud_sin.presto.tv.geoip

import io.github.aud_sin.presto.tv.cdn.AssociatedCdnDns
import io.github.aud_sin.presto.tv.cdn.CdnDeliveryExchange
import io.github.aud_sin.presto.tv.cdn.CdnHttpEvidence
import io.github.aud_sin.presto.tv.cdn.CdnPeerEvidence
import io.github.aud_sin.presto.tv.cdn.CdnPeerRoute
import io.github.aud_sin.presto.tv.cdn.CdnProvider
import io.github.aud_sin.presto.tv.cdn.EvidenceConfidence
import io.github.aud_sin.presto.tv.cdn.NativePopUnknownReason
import io.github.aud_sin.presto.tv.measurement.parseAddress
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeoIpEvidenceTest {
    @get:Rule val directory = TemporaryFolder()
    private val clock = ManualGeoIpClock()
    private val disk by lazy { AtomicGeoIpStorage(directory.root) }

    @Test
    fun E01_E02_nativeDeliveryWinsWhetherTheIndependentEstimateAgreesOrDiffers() = GeoIpTestWorker().use { worker ->
        val calls = AtomicInteger()
        val foundation = worker.open(disk, clock, testLookup {
            calls.incrementAndGet()
            GeoIpOutcome.Success(testGeography.copy(city = "Tokyo"))
        })
        foundation.activate()
        foundation.requestLocation()
        worker.drain()
        val estimate = requireNotNull(foundation.estimate())
        assertNull(foundation.currentLocation().delivery?.attribution?.provider)
        for ((code, place) in listOf("NRT" to "Tokyo", "IAD" to "Ashburn")) {
            foundation.setDelivery(fastly(code))
            foundation.requestLocation()
            val current = foundation.currentLocation()
            assertEquals(CdnProvider.FASTLY, current.delivery?.attribution?.provider)
            val native = current.location as GeoIpLocation.Native
            assertEquals(place, native.location.geography?.city?.en)
            assertEquals(EvidenceConfidence.HIGH, native.location.confidence)
            worker.drain()
        }
        foundation.setDelivery(fastly("ZZZ"))
        assertEquals(estimate, foundation.estimate())
        assertEquals(1, calls.get())
    }

    @Test
    fun E03_strongNativeConflictStaysUnknownDespiteAValidCachedEstimate() = GeoIpTestWorker().use { worker ->
        seedConsent(disk, clock, GeoIpConsentState.GRANTED)
        seedCache(disk, testRecord(TEST_IP, clock))
        val calls = AtomicInteger()
        val foundation = worker.open(disk, clock, testLookup {
            calls.incrementAndGet()
            GeoIpOutcome.Success(countryOnly)
        })
        foundation.activate(grant = false)
        val tokyo = "jptyo1-edge-fx-001.ts.apple.com"
        val taipei = "twtpe1-edge-fx-002.ts.apple.com"
        val apple = CdnDeliveryExchange(
            http = CdnHttpEvidence(via = listOf("http/1.1 $tokyo (acdn), http/1.1 $taipei (acdn)")),
            peerEvidence = CdnPeerEvidence(parseAddress(TEST_IP)!!, deliveryCacheHostnames = setOf(tokyo, taipei)),
        )
        foundation.setDelivery(testDelivery(exchange = apple))
        foundation.requestLocation()
        worker.drain()
        val current = foundation.currentLocation()
        assertEquals(CdnProvider.APPLE, current.delivery?.attribution?.provider)
        assertEquals(NativePopUnknownReason.CONFLICTING_DELIVERY_CODES,
            (current.location as GeoIpLocation.Unknown).nativeEvidence?.unknownReason)
        assertEquals(0, calls.get())

        foundation.setDelivery(testDelivery(exchange = apple.copy(peerEvidence = null)))
        assertNotNull(foundation.estimate())
    }

    @Test
    fun E04_E05_E06_E07_anycastProxyAndCountryOnlySemantics() = GeoIpTestWorker().use { worker ->
        val requests = AtomicInteger()
        val foundation = worker.open(disk, clock, testLookup {
            requests.incrementAndGet()
            GeoIpOutcome.Success(if (it.text == TEST_IP_2) countryOnly.copy(isProxy = true) else countryOnly)
        })
        foundation.activate()
        foundation.setDelivery(testDelivery(anycast = true))
        foundation.requestLocation()
        worker.drain()
        assertEquals(0, requests.get())
        foundation.setDelivery(testDelivery())
        foundation.requestLocation()
        worker.drain()
        val estimate = requireNotNull(foundation.estimate())
        assertEquals("JP", estimate.geography.countryCode)
        assertNull(estimate.geography.city)
        assertNull(estimate.anycast)
        assertNull(estimate.geography.isProxy)
        foundation.setDelivery(testDelivery(anycast = false))
        assertEquals(false, foundation.estimate()?.anycast)
        foundation.setDelivery(testDelivery(anycast = true))
        assertNull(foundation.estimate())
        foundation.setDelivery(testDelivery(proxy = true))
        assertNull(foundation.estimate())
        foundation.setDelivery(testDelivery(TEST_IP_2, route = CdnPeerRoute.PROXY_OR_SYNTHETIC))
        foundation.requestLocation()
        worker.drain()
        assertEquals(1, requests.get())
        clock.advance(2_000)
        foundation.setDelivery(testDelivery(TEST_IP_2))
        foundation.requestLocation()
        worker.drain()
        assertNull(foundation.estimate())
        assertTrue(disk.read(GeoIpFile.CACHE)!!.contains("\"is_proxy\":true"))
        foundation.requestLocation()
        worker.drain()
        assertEquals(2, requests.get())
    }

    @Test
    fun E08_E09_specialAddressesUnknownRoutesAndUnconnectedDnsCandidatesAreIneligible() = GeoIpTestWorker().use { worker ->
        val calls = AtomicInteger()
        val foundation = worker.open(disk, clock, testLookup {
            calls.incrementAndGet()
            GeoIpOutcome.Success(countryOnly)
        })
        foundation.activate()
        val exchange = CdnDeliveryExchange(finalHostname = "video.akamaiedge.net",
            dns = AssociatedCdnDns(listOf("video.akamaiedge.net"), setOf(parseAddress(TEST_IP)!!)))
        for (ip in listOf(null, "198.18.0.1", "100.64.0.1", "127.0.0.1", "10.0.0.1", "0.0.0.0", "169.254.1.2",
            "192.0.2.2", "192.88.99.1", "224.0.0.1", "255.255.255.255", "::", "::1", "::ffff:192.168.0.1",
            "fc00::1", "fe80::1", "2001:2::1", "2001:3::1", "2001:db8::1", "2620:4f:8000::1", "3fff::1", "2002::1",
            "ff02::1", "64:ff9b::1")) {
            foundation.setDelivery(testDelivery(ip, exchange = exchange))
            assertEquals(CdnProvider.AKAMAI, foundation.currentLocation().delivery?.attribution?.provider)
            foundation.requestLocation()
            assertNull(ip, foundation.estimate())
        }
        foundation.setDelivery(testDelivery(route = CdnPeerRoute.UNKNOWN, exchange = exchange))
        foundation.requestLocation()
        worker.drain()
        assertEquals(0, calls.get())
    }

    @Test
    fun E10_E11_originalNamesAreLocaleIndependentAndExpiredEstimatesAreInvalid() = GeoIpTestWorker().use { worker ->
        val calls = AtomicInteger()
        val foundation = worker.open(disk, clock, testLookup {
            calls.incrementAndGet()
            GeoIpOutcome.Success(testGeography)
        })
        foundation.activate()
        foundation.requestLocation()
        worker.drain()
        val estimate = requireNotNull(foundation.estimate())
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
            assertEquals(testGeography, foundation.estimate()?.geography)
            foundation.requestLocation()
            worker.drain()
            assertEquals(1, calls.get())
        } finally {
            Locale.setDefault(original)
        }
        clock.advance(POSITIVE_TTL_MS)
        assertFalse(foundation.estimateIsValid(estimate))
        assertNull(foundation.estimate())
        worker.drain()
        assertEquals(1, calls.get())
    }

    @Test
    fun E12_typedNativeAndEstimatedSourcesAndMappingFailureKeepIndependentProvenance() = GeoIpTestWorker().use { worker ->
        seedConsent(disk, clock, GeoIpConsentState.GRANTED)
        val foundation = worker.open(disk, clock, resolver = testNative { throw IOException("Map unavailable.") })
        foundation.activate(grant = false)
        foundation.setDelivery(fastly("NRT"))
        val nativeEvidence = (foundation.currentLocation().location as GeoIpLocation.Unknown).nativeEvidence
        assertEquals(NativePopUnknownReason.MAPPING_UNAVAILABLE, nativeEvidence?.unknownReason)
        foundation.requestLocation()
        worker.drain()
        val result = foundation.currentLocation()
        assertEquals(CdnProvider.FASTLY, result.delivery?.attribution?.provider)
        assertNull(result.delivery?.attribution?.edgeAddress)
        assertEquals(nativeEvidence, result.nativeEvidence)
        val estimate = (result.location as GeoIpLocation.Estimated).estimate
        assertEquals(GEO_IP_PROVIDER, estimate.source)
        assertEquals(clock.wall, estimate.acquiredAtUtcMs)
    }

    private fun fastly(code: String) = testDelivery(exchange = CdnDeliveryExchange(
        finalHostname = "apple.map.fastly.net",
        http = CdnHttpEvidence(servedBy = listOf("cache-${code.lowercase(Locale.ROOT)}200-$code"),
            cache = listOf("HIT"), via = listOf("1.1 varnish")),
    ))
}
