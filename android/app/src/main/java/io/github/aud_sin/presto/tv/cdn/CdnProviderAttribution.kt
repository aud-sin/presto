package io.github.aud_sin.presto.tv.cdn

import io.github.aud_sin.presto.tv.network.addressIssue
import java.net.InetAddress

internal enum class CdnProvider { APPLE, FASTLY, AKAMAI }

internal enum class EvidenceConfidence { UNKNOWN, LOW, MEDIUM, HIGH, CONFLICTING }

/** Selected response fields, in wire order when repeated. Consume them without retaining raw values. */
internal data class CdnHttpEvidence(
    val servedBy: List<String> = emptyList(),
    val cache: List<String> = emptyList(),
    val via: List<String> = emptyList(),
    val server: List<String> = emptyList(),
    val cacheHits: List<String> = emptyList(),
)

/** Ordered CNAME targets and terminal answers from DNS associated with the final exchange. */
internal data class AssociatedCdnDns(
    val cnameTargets: List<String> = emptyList(),
    val terminalAddresses: Set<InetAddress> = emptySet(),
)

internal enum class CdnPeerRoute { UNKNOWN, DIRECT, PROXY_OR_SYNTHETIC }

internal data class ObservedCdnPeer(val address: InetAddress, val route: CdnPeerRoute = CdnPeerRoute.UNKNOWN)

/** Existing evidence about this socket peer. Network affiliation only corroborates delivery clues. */
internal data class CdnPeerEvidence(
    val address: InetAddress,
    val networkAffiliation: CdnProvider? = null,
    val deliveryCacheHostnames: Set<String> = emptySet(),
)

internal data class CdnDeliveryExchange(
    val finalHostname: String? = null,
    val http: CdnHttpEvidence = CdnHttpEvidence(),
    val dns: AssociatedCdnDns? = null,
    val socketPeer: ObservedCdnPeer? = null,
    val peerEvidence: CdnPeerEvidence? = null,
)

internal enum class AttributionSource {
    FINAL_HOSTNAME, ASSOCIATED_CNAME, DNS_INFRASTRUCTURE, FASTLY_CACHE_NODE,
    FASTLY_VIA, APPLE_VIA, APPLE_SERVER, AKAMAI_SERVER, AKAMAI_VIA, AKAMAI_CACHE, PEER_NETWORK, PEER_CACHE_NODE,
}

internal enum class AttributionRole { DELIVERY, DELIVERY_CANDIDATE, UPSTREAM, INFRASTRUCTURE, NETWORK }

internal data class ProviderEvidence(
    val provider: CdnProvider,
    val source: AttributionSource,
    val role: AttributionRole,
)

internal data class CdnAttribution(
    val provider: CdnProvider?,
    val confidence: EvidenceConfidence,
    val evidence: List<ProviderEvidence>,
    val socketPeer: ObservedCdnPeer?,
    val edgeAddress: InetAddress?,
    val nativeEvidence: List<NativePopEvidence>,
)

internal object CdnProviderAttribution {
    fun identify(exchange: CdnDeliveryExchange): CdnAttribution {
        val cache = parseCacheEvidence(exchange.http)
        val peer = exchange.socketPeer
        val usablePeer = peer?.takeIf {
            it.route != CdnPeerRoute.PROXY_OR_SYNTHETIC && addressIssue(it.address) == null
        }
        val directPeer = usablePeer?.takeIf { it.route == CdnPeerRoute.DIRECT }
        val auxiliary = exchange.peerEvidence?.takeIf { it.address == usablePeer?.address }
        val finalProvider = exchange.finalHostname?.let(::normaliseCdnHostname)?.let(::deliveryDomain)
        val aliases = exchange.dns?.cnameTargets.orEmpty().map(::normaliseCdnHostname)
        val terminal = aliases.lastOrNull()?.takeIf { aliases.all { alias -> alias != null } }
        val dnsMatchesPeer = usablePeer?.address in exchange.dns?.terminalAddresses.orEmpty()
        val dnsProvider = terminal?.let(::deliveryDomain)
        val deliveryDns = dnsProvider.takeIf { dnsMatchesPeer }

        val peerCacheHosts = if (directPeer == null) emptySet() else {
            auxiliary?.deliveryCacheHostnames.orEmpty().mapNotNull(::normaliseCdnHostname).toSet()
        }
        val appleHops = cache.via.filterNotNull().filter { it.service == ViaService.APPLE }
        val boundAppleHops = appleHops.filter {
            it.hostname in peerCacheHosts && (it.appleCode != null || deliveryDomain(it.hostname) == CdnProvider.APPLE)
        }
        val applePeerNode = boundAppleHops.isNotEmpty()
        val fastlyHttp = cache.fastlyCodes.any { it != null } || cache.fastlyVia
        val akamaiHttp = cache.akamaiServer || cache.akamaiVia || cache.akamaiCache
        val appleHttp = cache.appleVia || cache.appleServer
        val fastlyRoute = finalProvider == CdnProvider.FASTLY || deliveryDns == CdnProvider.FASTLY
        val akamaiRoute = finalProvider == CdnProvider.AKAMAI || deliveryDns == CdnProvider.AKAMAI
        val fastlyOuter = fastlyRoute && cache.fastlyStandardChain &&
            (cache.via.isEmpty() || cache.fastlyOuterVia)
        val akamaiOuter = akamaiRoute && akamaiHttp && cache.akamaiOuterVia
        val appleUpstream = !applePeerNode && (fastlyOuter && cache.fastlyOuterVia || akamaiOuter)

        val evidence = buildList {
            fun add(provider: CdnProvider, source: AttributionSource, role: AttributionRole) {
                add(ProviderEvidence(provider, source, role))
            }
            fun http(provider: CdnProvider, source: AttributionSource, outer: Boolean, upstream: Boolean = false) {
                val role = when {
                    upstream -> AttributionRole.UPSTREAM
                    outer -> AttributionRole.DELIVERY
                    else -> AttributionRole.DELIVERY_CANDIDATE
                }
                add(provider, source, role)
            }
            finalProvider?.let { add(it, AttributionSource.FINAL_HOSTNAME, AttributionRole.DELIVERY_CANDIDATE) }
            dnsProvider?.let {
                val role = if (dnsMatchesPeer) AttributionRole.DELIVERY_CANDIDATE else AttributionRole.INFRASTRUCTURE
                add(it, AttributionSource.ASSOCIATED_CNAME, role)
            }
            aliases.filterNotNull().mapNotNull(::infrastructureDomain).distinct().forEach {
                add(it, AttributionSource.DNS_INFRASTRUCTURE, AttributionRole.INFRASTRUCTURE)
            }
            if (cache.fastlyCodes.any { it != null }) {
                http(CdnProvider.FASTLY, AttributionSource.FASTLY_CACHE_NODE, fastlyOuter)
            }
            if (cache.fastlyVia) http(CdnProvider.FASTLY, AttributionSource.FASTLY_VIA, fastlyOuter)
            if (cache.appleVia) http(CdnProvider.APPLE, AttributionSource.APPLE_VIA, applePeerNode, appleUpstream)
            if (cache.appleServer) http(CdnProvider.APPLE, AttributionSource.APPLE_SERVER, applePeerNode, appleUpstream)
            if (cache.akamaiServer) http(CdnProvider.AKAMAI, AttributionSource.AKAMAI_SERVER, akamaiOuter)
            if (cache.akamaiVia) http(CdnProvider.AKAMAI, AttributionSource.AKAMAI_VIA, akamaiOuter)
            if (cache.akamaiCache) http(CdnProvider.AKAMAI, AttributionSource.AKAMAI_CACHE, akamaiOuter)
            auxiliary?.networkAffiliation?.let { add(it, AttributionSource.PEER_NETWORK, AttributionRole.NETWORK) }
            if (applePeerNode) add(CdnProvider.APPLE, AttributionSource.PEER_CACHE_NODE, AttributionRole.DELIVERY)
        }

        val candidates = evidence.filter {
            it.role == AttributionRole.DELIVERY || it.role == AttributionRole.DELIVERY_CANDIDATE
        }.map(ProviderEvidence::provider).distinct()
        val provider = candidates.singleOrNull()
        val confidence = when (provider) {
            null -> if (candidates.isEmpty()) EvidenceConfidence.UNKNOWN else EvidenceConfidence.CONFLICTING
            CdnProvider.FASTLY -> confidence(fastlyHttp, fastlyRoute || auxiliary?.networkAffiliation == provider)
            CdnProvider.AKAMAI -> confidence(
                cache.akamaiServer || cache.akamaiVia,
                akamaiRoute || auxiliary?.networkAffiliation == provider,
            )
            CdnProvider.APPLE -> confidence(
                appleHttp,
                applePeerNode || finalProvider == provider || deliveryDns == provider ||
                    dnsMatchesPeer && terminal?.let(::infrastructureDomain) == provider ||
                    auxiliary?.networkAffiliation == provider,
            )
        }
        val corroboratedEdge = when (provider) {
            CdnProvider.FASTLY -> fastlyHttp && deliveryDns == provider
            CdnProvider.AKAMAI -> (cache.akamaiServer || cache.akamaiVia) && deliveryDns == provider
            CdnProvider.APPLE -> applePeerNode || appleHttp && deliveryDns == provider
            null -> false
        }
        val nativeEvidence = buildList {
            val fastlyDelivery = provider == CdnProvider.FASTLY && fastlyOuter &&
                (peer == null || usablePeer != null)
            cache.fastlyCodes.forEachIndexed { index, code ->
                if (code != null) {
                    val role = when {
                        !fastlyDelivery -> PopDeliveryRole.UNRESOLVED
                        index == cache.fastlyCodes.lastIndex -> PopDeliveryRole.FASTLY_DELIVERY
                        cache.fastlyEdgeHit -> PopDeliveryRole.FASTLY_CACHED_SHIELD
                        else -> PopDeliveryRole.FASTLY_SHIELD
                    }
                    add(NativePopEvidence(PopCode(PopNamespace.FASTLY, code), role))
                }
            }
            for (hop in appleHops) {
                val code = hop.appleCode ?: continue
                val role = when {
                    hop in boundAppleHops -> PopDeliveryRole.APPLE_PEER_DELIVERY
                    appleUpstream -> PopDeliveryRole.UPSTREAM
                    else -> PopDeliveryRole.UNRESOLVED
                }
                add(NativePopEvidence(PopCode(PopNamespace.APPLE, code), role))
            }
        }.distinct()
        val observedPeer = peer?.copy(address = InetAddress.getByAddress(peer.address.address))
        val edgeAddress = observedPeer?.address?.takeIf { directPeer != null && corroboratedEdge }
        return CdnAttribution(provider, confidence, evidence, observedPeer, edgeAddress, nativeEvidence)
    }

    private fun confidence(specificHttp: Boolean, corroborated: Boolean): EvidenceConfidence = when {
        specificHttp && corroborated -> EvidenceConfidence.HIGH
        specificHttp -> EvidenceConfidence.MEDIUM
        else -> EvidenceConfidence.LOW
    }
}
