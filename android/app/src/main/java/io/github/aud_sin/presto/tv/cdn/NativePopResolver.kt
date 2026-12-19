package io.github.aud_sin.presto.tv.cdn

internal enum class PopDeliveryRole {
    FASTLY_DELIVERY, FASTLY_SHIELD, FASTLY_CACHED_SHIELD, APPLE_PEER_DELIVERY, UPSTREAM, UNRESOLVED,
}

internal data class NativePopEvidence(val code: PopCode, val role: PopDeliveryRole)

internal enum class PopLocationScope { REPORTED_DELIVERY_POP }

internal enum class NativePopUnknownReason {
    NO_NATIVE_EVIDENCE, NO_PROVIDER_NATIVE_RULE, DELIVERY_ROLE_UNRESOLVED,
    CONFLICTING_DELIVERY_CODES, MAPPING_UNAVAILABLE, UNMAPPED_CODE, MEDIA_NAMESPACE_UNVERIFIED,
}

internal data class NativePopLocation(
    val code: PopCode?,
    val geography: MappedPop?,
    val confidence: EvidenceConfidence,
    val evidence: List<NativePopEvidence>,
    val mappingVersion: PopMappingVersion?,
    val scope: PopLocationScope?,
    val unknownReason: NativePopUnknownReason?,
)

internal class NativePopResolver(private val mappings: PopMappings) {
    fun resolve(attribution: CdnAttribution): NativePopLocation {
        val evidence = attribution.nativeEvidence
        val deliveryCodes = evidence.filter {
            it.role == PopDeliveryRole.FASTLY_DELIVERY || it.role == PopDeliveryRole.APPLE_PEER_DELIVERY
        }.map(NativePopEvidence::code).distinct()
        val code = deliveryCodes.singleOrNull()
        if (deliveryCodes.size > 1) {
            return NativePopLocation(null, null, EvidenceConfidence.CONFLICTING, evidence, null, null,
                NativePopUnknownReason.CONFLICTING_DELIVERY_CODES)
        }
        if (code == null) {
            val reason = when {
                attribution.provider == CdnProvider.AKAMAI -> NativePopUnknownReason.NO_PROVIDER_NATIVE_RULE
                evidence.isEmpty() -> NativePopUnknownReason.NO_NATIVE_EVIDENCE
                else -> NativePopUnknownReason.DELIVERY_ROLE_UNRESOLVED
            }
            val reportedCode = evidence.map(NativePopEvidence::code).distinct().singleOrNull()
            return unknown(reportedCode, evidence, reason)
        }

        val version = mappings.version(code.namespace)
            ?: return unknown(code, evidence, NativePopUnknownReason.MAPPING_UNAVAILABLE)
        val geography = mappings.lookup(code)
            ?: return unknown(code, evidence, NativePopUnknownReason.UNMAPPED_CODE, version)
        if (geography.mediaNamespaceUnverified) {
            return unknown(code, evidence, NativePopUnknownReason.MEDIA_NAMESPACE_UNVERIFIED, version)
        }
        val confidence = when (code.namespace) {
            PopNamespace.FASTLY -> EvidenceConfidence.HIGH
            PopNamespace.APPLE -> EvidenceConfidence.MEDIUM
        }
        return NativePopLocation(code, geography, confidence, evidence, version,
            PopLocationScope.REPORTED_DELIVERY_POP, null)
    }

    private fun unknown(
        code: PopCode?,
        evidence: List<NativePopEvidence>,
        reason: NativePopUnknownReason,
        version: PopMappingVersion? = null,
    ) = NativePopLocation(code, null, EvidenceConfidence.UNKNOWN, evidence, version, null, reason)
}
