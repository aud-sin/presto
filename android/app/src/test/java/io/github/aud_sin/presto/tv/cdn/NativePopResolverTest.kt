package io.github.aud_sin.presto.tv.cdn

import java.io.File
import java.io.FileNotFoundException
import java.net.InetAddress
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePopResolverTest {
    private val mappings = PopMappings.load(::readMapping)
    private val resolver = NativePopResolver(mappings)

    // Synthetic exchanges. Apple label forms mirror the historical summaries.
    private val peerAddress = InetAddress.getByAddress(byteArrayOf(93, 184.toByte(), 216.toByte(), 34))
    private val peer = ObservedCdnPeer(peerAddress, CdnPeerRoute.DIRECT)
    private val tokyo = "jptyo1-edge-fx-001.ts.apple.com"
    private val taipei = "twtpe1-edge-fx-002.ts.apple.com"

    @Test
    fun standardFastlyHeadersIdentifyTheDeliveryPopAndMarkHistoricalShield() {
        val result = fastly(
            nodes = listOf("cache-iad100-IAD", "cache-nrt200-NRT"),
            cache = listOf("MISS", "HIT"),
            via = listOf("${appleHop(taipei)}, 1.1 varnish"),
            hits = listOf("0, 1"),
        )
        assertEquals(CdnProvider.FASTLY, result.provider)
        val location = resolver.resolve(result)
        assertEquals(PopNamespace.FASTLY.code("NRT"), location.code)
        assertEquals(EvidenceConfidence.HIGH, location.confidence)
        assertEquals(PopName("Tokyo", "东京"), location.geography?.city)
        assertEquals("JP", location.geography?.countryCode)
        assertEquals(PopLocationScope.REPORTED_DELIVERY_POP, location.scope)
        assertEquals(PopMappingVersion(1, 1), location.mappingVersion)
        assertEquals(listOf(PopDeliveryRole.FASTLY_CACHED_SHIELD, PopDeliveryRole.FASTLY_DELIVERY,
            PopDeliveryRole.UPSTREAM), location.evidence.map { it.role })

        val miss = resolver.resolve(fastly(listOf("cache-iad100-IAD, cache-nrt200-NRT"), listOf("HIT, MISS")))
        assertEquals(PopDeliveryRole.FASTLY_SHIELD, miss.evidence.first().role)
    }

    @Test
    fun recognisedFastlyNodesNeedBothDeliveryRoleAndStandardChain() {
        val default = listOf("cache-nrt200-NRT")
        val cases = listOf(
            fastly(default, route = null),
            fastly(default, cache = emptyList()),
            fastly(default, cache = listOf("HIT, MISS")),
            fastly(default, hits = listOf("0, 1")),
            fastly(default, hits = listOf("unknown")),
            fastly(listOf("foreign-node, cache-nrt200-NRT"), listOf("HIT, MISS")),
            fastly(listOf("cache-iad100-IAD, malformed"), listOf("HIT, MISS")),
            fastly(listOf("cache-iad100-IAD, cache-sin100-SIN, cache-nrt200-NRT"), listOf("MISS, HIT, MISS")),
            fastly(default, via = listOf("1.1 varnish, 1.1 proxy.example")),
            fastly(default, via = listOf("1.1 proxy.example (text, 1.1 varnish)")),
            fastly(default, via = listOf("1.1 varnish (unbalanced")),
            fastly(default, socket = peer.copy(route = CdnPeerRoute.PROXY_OR_SYNTHETIC)),
        )
        for (attribution in cases) {
            assertEquals(CdnProvider.FASTLY, attribution.provider)
            val location = resolver.resolve(attribution)
            assertEquals(EvidenceConfidence.UNKNOWN, location.confidence)
            assertEquals(NativePopUnknownReason.DELIVERY_ROLE_UNRESOLVED, location.unknownReason)
            assertNull(location.geography)
        }
    }

    @Test
    fun unmappedFastlyCodeIsRetainedAndRegionDoesNotBecomeCity() {
        val unknown = resolver.resolve(fastly(listOf("cache-zzz200-ZZZ")))
        assertEquals(PopNamespace.FASTLY.code("ZZZ"), unknown.code)
        assertEquals(NativePopUnknownReason.UNMAPPED_CODE, unknown.unknownReason)
        assertNull(unknown.geography)
        assertEquals(PopMappingVersion(1, 1), unknown.mappingVersion)

        val region = resolver.resolve(fastly(listOf("cache-vnc200-VNC"))).geography
        assertEquals(PopGranularity.REGION, region?.granularity)
        assertEquals(PopName("West Florida", "佛罗里达西部"), region?.region)
        assertNull(region?.city)
        assertEquals("US", region?.countryCode)
    }

    @Test
    fun mappedAppleViaLabelsAloneDoNotEstablishLocation() {
        val attribution = apple(listOf(tokyo, taipei))
        assertEquals(CdnProvider.APPLE, attribution.provider)
        val location = resolver.resolve(attribution)
        assertEquals(NativePopUnknownReason.DELIVERY_ROLE_UNRESOLVED, location.unknownReason)
        assertEquals(EvidenceConfidence.UNKNOWN, location.confidence)
        assertEquals(listOf("jptyo", "twtpe"), location.evidence.map { it.code.value })
        assertTrue(location.evidence.all { mappings.lookup(it.code) != null })
        assertNull(location.code)
        assertNull(location.geography)
        val oneLabel = resolver.resolve(apple(listOf(tokyo)))
        assertEquals("jptyo", oneLabel.code?.value)
        assertNull(oneLabel.geography)
    }

    @Test
    fun appleLocationRequiresEvidenceLinkedToTheExactDirectPeerAndCurrentViaNode() {
        val hops = listOf(tokyo, taipei)
        val result = apple(hops, peerHostnames = setOf(tokyo.uppercase() + "."))
        assertEquals(CdnProvider.APPLE, result.provider)
        assertEquals(EvidenceConfidence.HIGH, result.confidence)
        assertEquals(peerAddress, result.edgeAddress)
        val location = resolver.resolve(result)
        assertEquals(EvidenceConfidence.MEDIUM, location.confidence)
        assertEquals(PopName("Tokyo", "东京"), location.geography?.city)
        assertEquals(PopMappingVersion(1, 1), location.mappingVersion)
        assertEquals(PopDeliveryRole.APPLE_PEER_DELIVERY, location.evidence.first().role)
        assertEquals(PopDeliveryRole.UNRESOLVED, location.evidence.last().role)

        val unbound = listOf(
            apple(hops, setOf("jptyo1-edge-fx-999.ts.apple.com")),
            apple(hops, setOf("$tokyo.example")),
            apple(hops, setOf(tokyo), socket = peer.copy(route = CdnPeerRoute.UNKNOWN)),
            apple(hops, setOf(tokyo), socket = peer.copy(route = CdnPeerRoute.PROXY_OR_SYNTHETIC)),
            apple(hops, setOf(tokyo), auxiliaryAddress = InetAddress.getByAddress(byteArrayOf(93, 0, 0, 1))),
        )
        assertTrue(unbound.all {
            it.edgeAddress == null && resolver.resolve(it).unknownReason == NativePopUnknownReason.DELIVERY_ROLE_UNRESOLVED
        })
    }

    @Test
    fun appleRoleQualifiedConflictIsIndependentOfProviderConfidence() {
        val apple = apple(listOf(tokyo, taipei), setOf(tokyo, taipei))
        assertEquals(CdnProvider.APPLE, apple.provider)
        assertEquals(EvidenceConfidence.HIGH, apple.confidence)
        val location = resolver.resolve(apple)
        assertEquals(EvidenceConfidence.CONFLICTING, location.confidence)
        assertEquals(NativePopUnknownReason.CONFLICTING_DELIVERY_CODES, location.unknownReason)
        assertNull(location.geography)
        assertNull(location.scope)

        val mixed = CdnProviderAttribution.identify(CdnDeliveryExchange(
            finalHostname = "vod-ap.tv.apple.com",
            http = CdnHttpEvidence(via = listOf(appleHop(tokyo)), server = listOf("AkamaiGHost")),
            socketPeer = peer,
            peerEvidence = CdnPeerEvidence(peerAddress, deliveryCacheHostnames = setOf(tokyo)),
        ))
        assertEquals(EvidenceConfidence.CONFLICTING, mixed.confidence)
        assertNull(mixed.provider)
        assertEquals(PopName("Tokyo", "东京"), resolver.resolve(mixed).geography?.city)
    }

    @Test
    fun appleMappingRetainsExplicitNamespaceExceptionsAndSourceQualifications() {
        assertEquals(PopName("London", "伦敦"), mappings.lookup(PopNamespace.APPLE.code("UKLON")!!)?.city)
        assertNull(mappings.lookup(PopNamespace.APPLE.code("gblon")!!))
        assertNull(PopNamespace.APPLE.code("NRT"))
        assertNull(PopNamespace.FASTLY.code("uklon"))
        assertNull(PopNamespace.FASTLY.code("ŃRT"))
        for (code in listOf("krsel", "jposa")) {
            val host = "$code" + "1-edge-fx-001.ts.apple.com"
            val location = resolver.resolve(apple(listOf(host), setOf(host)))
            assertEquals(NativePopUnknownReason.MEDIA_NAMESPACE_UNVERIFIED, location.unknownReason)
            assertNull(location.geography)
        }
        val qualifications = listOf("krsel", "usqas", "usden", "ussjc")
        assertTrue(qualifications.all { mappings.lookup(PopNamespace.APPLE.code(it)!!)!!.sourceQualified })
        assertFalse(mappings.lookup(PopNamespace.APPLE.code("jposa")!!)!!.sourceQualified)
    }

    @Test
    fun akamaiProviderSurvivesAnUnknownNativeLocation() {
        val result = CdnProviderAttribution.identify(CdnDeliveryExchange(
            finalHostname = "a123.akamaiedge.net",
            http = CdnHttpEvidence(server = listOf("AkamaiGHost")),
        ))
        assertEquals(CdnProvider.AKAMAI, result.provider)
        assertEquals(EvidenceConfidence.HIGH, result.confidence)
        val location = resolver.resolve(result)
        assertEquals(EvidenceConfidence.UNKNOWN, location.confidence)
        assertEquals(NativePopUnknownReason.NO_PROVIDER_NATIVE_RULE, location.unknownReason)
        assertNull(location.code)
    }

    @Test
    fun independentlyDegradesMissingCorruptUnsupportedAndWrongNamespaceMappings() {
        val validFastly = readMapping(PopNamespace.FASTLY.assetPath)
        val validApple = readMapping(PopNamespace.APPLE.assetPath)
        val duplicate = JSONObject(validFastly).apply {
            val rows = getJSONArray("entries")
            rows.put(rows.getJSONObject(0))
        }.toString()
        for (invalid in listOf(null, "{", validFastly + "trailing", duplicate,
            validFastly.replace("\"schema_version\": 1", "\"schema_version\": 2"), validApple)) {
            val local = PopMappings.load { path ->
                if (path == PopNamespace.APPLE.assetPath) validApple else invalid ?: throw FileNotFoundException(path)
            }
            assertNull(local.version(PopNamespace.FASTLY))
            assertEquals(PopMappingVersion(1, 1), local.version(PopNamespace.APPLE))
            assertNotNull(local.lookup(PopNamespace.APPLE.code("jptyo")!!))
            val result = fastly(listOf("cache-nrt200-NRT"))
            assertEquals(CdnProvider.FASTLY, result.provider)
            assertEquals(NativePopUnknownReason.MAPPING_UNAVAILABLE, NativePopResolver(local).resolve(result).unknownReason)
        }

        val local = PopMappings.load { path -> if (path == PopNamespace.APPLE.assetPath) "[]" else validFastly }
        assertNull(local.version(PopNamespace.APPLE))
        assertNotNull(local.lookup(PopNamespace.FASTLY.code("NRT")!!))
    }

    private fun fastly(
        nodes: List<String>,
        cache: List<String> = listOf("MISS"),
        via: List<String> = emptyList(),
        route: String? = "media.map.fastly.net",
        socket: ObservedCdnPeer = peer,
        hits: List<String> = emptyList(),
    ) = CdnProviderAttribution.identify(CdnDeliveryExchange(
        finalHostname = route,
        http = CdnHttpEvidence(servedBy = nodes, cache = cache, via = via, cacheHits = hits),
        socketPeer = socket,
    ))

    private fun apple(
        nodes: List<String>,
        peerHostnames: Set<String> = emptySet(),
        socket: ObservedCdnPeer = peer,
        auxiliaryAddress: InetAddress = peerAddress,
    ) = CdnProviderAttribution.identify(CdnDeliveryExchange(
        finalHostname = "vod-ap.tv.apple.com",
        http = CdnHttpEvidence(via = listOf(nodes.joinToString(", ", transform = ::appleHop))),
        socketPeer = socket,
        peerEvidence = CdnPeerEvidence(auxiliaryAddress, deliveryCacheHostnames = peerHostnames),
    ))

    private fun appleHop(host: String) = "https/1.1 $host (acdn/1.2 [flags, ignored])"

    private fun readMapping(path: String) = File(
        System.getProperty("presto.popMappings"), path.substringAfter('/'),
    ).readText()
}
