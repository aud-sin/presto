package io.github.aud_sin.presto.tv.cdn

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CdnProviderAttributionTest {
    // Synthetic inputs. The header forms follow the documented and historical evidence.
    private val peerAddress = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
    private val otherAddress = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 35))
    private val directPeer = ObservedCdnPeer(peerAddress, CdnPeerRoute.DIRECT)
    private val appleVia = "https/1.1 jptyo1-edge-fx-001.ts.apple.com (acdn/1.2)"
    private val fastly = CdnHttpEvidence(servedBy = listOf("cache-nrt1234-NRT"), cache = listOf("MISS"))
    private val akamai = CdnHttpEvidence(server = listOf("AkamaiGHost"), cache = listOf("TCP_MISS"))

    @Test
    fun identifiesProvidersWithResponseAndAssociatedDeliveryEvidence() {
        val cases = listOf(
            Triple(CdnProvider.FASTLY, "media.map.fastly.net", fastly),
            Triple(CdnProvider.AKAMAI, "edge.akamaiedge.net", akamai),
            Triple(CdnProvider.APPLE, "media.g.aaplimg.com", CdnHttpEvidence(via = listOf(appleVia))),
        )
        for ((provider, alias, http) in cases) {
            val result = identify(http, alias)
            assertEquals(provider, result.provider)
            assertEquals(EvidenceConfidence.HIGH, result.confidence)
        }
    }

    @Test
    fun separatesAppleUpstreamFromFastlyDelivery() {
        val headers = fastly.copy(via = listOf("$appleVia, 1.1 varnish"))
        val result = identify(headers, "media.map.fastly.net")
        assertEquals(CdnProvider.FASTLY, result.provider)
        assertTrue(ProviderEvidence(CdnProvider.APPLE, AttributionSource.APPLE_VIA, AttributionRole.UPSTREAM)
            in result.evidence)
        assertEquals(peerAddress, result.edgeAddress)
    }

    @Test
    fun separatesAppleUpstreamFromAkamaiWhenTheOuterHopAndRouteAgree() {
        val result = identify(akamai.copy(via = listOf("$appleVia, 1.1 AkamaiGHost")), "media.edgesuite.net")
        assertEquals(CdnProvider.AKAMAI, result.provider)
        assertTrue(ProviderEvidence(CdnProvider.APPLE, AttributionSource.APPLE_VIA, AttributionRole.UPSTREAM)
            in result.evidence)
    }

    @Test
    fun independentProviderCandidatesConflictWhenDeliveryRolesCannotBeSeparated() {
        val result = identify(fastly.copy(via = listOf(appleVia)), "media.map.fastly.net")
        assertNull(result.provider)
        assertNull(result.edgeAddress)
        assertEquals(EvidenceConfidence.CONFLICTING, result.confidence)
        assertEquals(setOf(CdnProvider.APPLE, CdnProvider.FASTLY), result.evidence.map { it.provider }.toSet())

        val incompatibleHeaders = identify(fastly.copy(server = akamai.server))
        assertEquals(EvidenceConfidence.CONFLICTING, incompatibleHeaders.confidence)
        assertNull(incompatibleHeaders.provider)
    }

    @Test
    fun doesNotTreatNetworkOperatorOrDnsSteeringAsAkamaiDelivery() {
        val result = identify(
            CdnHttpEvidence(via = listOf("1.1 partner-a.ec.edge.apple (acdn/1.2)")),
            "name.akadns.net",
            peerEvidence = CdnPeerEvidence(peerAddress),
        )
        assertEquals(CdnProvider.APPLE, result.provider)
        assertEquals(EvidenceConfidence.MEDIUM, result.confidence)
        assertTrue(ProviderEvidence(CdnProvider.AKAMAI, AttributionSource.DNS_INFRASTRUCTURE,
            AttributionRole.INFRASTRUCTURE) in result.evidence)
        assertNull(result.edgeAddress)

        val affiliationOnly = identify(peerEvidence = CdnPeerEvidence(peerAddress, CdnProvider.AKAMAI))
        assertNull(affiliationOnly.provider)
        assertEquals(EvidenceConfidence.UNKNOWN, affiliationOnly.confidence)
    }

    @Test
    fun supportsLowAndMediumCandidatesFromIncompleteEvidence() {
        val hostOnly = CdnProviderAttribution.identify(CdnDeliveryExchange(finalHostname = "EdGe.EdGeSuItE.Net."))
        assertEquals(CdnProvider.AKAMAI, hostOnly.provider)
        assertEquals(EvidenceConfidence.LOW, hostOnly.confidence)
        assertNull(hostOnly.socketPeer)
        val dnsOnly = identify(alias = "media.map.fastly.net")
        assertEquals(CdnProvider.FASTLY, dnsOnly.provider)
        assertEquals(EvidenceConfidence.LOW, dnsOnly.confidence)
        assertNull(dnsOnly.edgeAddress)
        val headerOnly = CdnProviderAttribution.identify(CdnDeliveryExchange(http = fastly))
        assertEquals(CdnProvider.FASTLY, headerOnly.provider)
        assertEquals(EvidenceConfidence.MEDIUM, headerOnly.confidence)
        assertNull(headerOnly.edgeAddress)
    }

    @Test
    fun ignoresMalformedAndUnassociatedEvidence() {
        for (host in listOf("fastly.net.example", "notedgesuite.net", "vod-ap.tv.apple.com",
            "https://edge.akamaiedge.net/?secret=fixture", "edge.akamaiedge.net..")) {
            val result = CdnProviderAttribution.identify(CdnDeliveryExchange(finalHostname = host,
                http = CdnHttpEvidence(servedBy = listOf("cache-nrt1234-IAD"),
                    cache = listOf("HIT"), via = listOf("1.1 myacdn (cache acdn/1.2)"))))
            assertEquals(EvidenceConfidence.UNKNOWN, result.confidence)
            assertTrue(result.evidence.isEmpty())
        }
        val stale = CdnProviderAttribution.identify(CdnDeliveryExchange(http = akamai, socketPeer = directPeer,
            dns = AssociatedCdnDns(listOf("media.map.fastly.net"), setOf(otherAddress)),
            peerEvidence = CdnPeerEvidence(otherAddress, CdnProvider.AKAMAI),
        ))
        assertEquals(CdnProvider.AKAMAI, stale.provider)
        assertEquals(EvidenceConfidence.MEDIUM, stale.confidence)
        assertNull(stale.edgeAddress)
        assertFalse(stale.evidence.any { it.source == AttributionSource.PEER_NETWORK })
        assertEquals(EvidenceConfidence.UNKNOWN,
            CdnProviderAttribution.identify(CdnDeliveryExchange()).confidence)
    }

    @Test
    fun retainsTheObservedPeerWithoutManufacturingAnEdgeIdentity() {
        for (peer in listOf(directPeer.copy(route = CdnPeerRoute.PROXY_OR_SYNTHETIC),
            directPeer.copy(route = CdnPeerRoute.UNKNOWN),
            directPeer.copy(address = InetAddress.getByAddress(byteArrayOf(198.toByte(), 18, 0, 1))))) {
            val result = CdnProviderAttribution.identify(CdnDeliveryExchange(
                http = fastly, socketPeer = peer,
                dns = AssociatedCdnDns(listOf("media.map.fastly.net"), setOf(peer.address)),
            ))
            assertEquals(CdnProvider.FASTLY, result.provider)
            assertEquals(peer, result.socketPeer)
            assertNull(result.edgeAddress)
        }
        assertNull(CdnProviderAttribution.identify(CdnDeliveryExchange(
            dns = AssociatedCdnDns(listOf("media.map.fastly.net"), setOf(peerAddress)),
        )).provider)
    }

    @Test
    fun retainsOnlyStructuredProviderEvidence() {
        val marker = "fixture-private-value"
        val result = identify(CdnHttpEvidence(
            via = listOf("$appleVia, 1.1 local-proxy.example ($marker)"),
            servedBy = listOf(marker),
            cache = listOf(marker),
            server = listOf(marker),
        ))
        assertEquals(listOf(ProviderEvidence(CdnProvider.APPLE, AttributionSource.APPLE_VIA,
            AttributionRole.DELIVERY_CANDIDATE)), result.evidence)
        assertFalse(result.toString().contains(marker))
        assertFalse(result.toString().contains("local-proxy.example"))
    }

    private fun identify(
        http: CdnHttpEvidence = CdnHttpEvidence(),
        alias: String? = null,
        peerEvidence: CdnPeerEvidence? = null,
    ) = CdnProviderAttribution.identify(CdnDeliveryExchange(
        finalHostname = "vod-ap-aoc.tv.apple.com",
        http = http,
        dns = alias?.let { AssociatedCdnDns(listOf(it), setOf(peerAddress)) },
        socketPeer = directPeer,
        peerEvidence = peerEvidence,
    ))
}
