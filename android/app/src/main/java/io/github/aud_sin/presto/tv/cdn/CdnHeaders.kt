package io.github.aud_sin.presto.tv.cdn

import java.util.Locale

private val hostnameLabel = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

internal fun normaliseCdnHostname(value: String): String? {
    val name = value.removeSuffix(".")
    return name.takeIf { it.length <= 253 && it.split('.').all(hostnameLabel::matches) }
        ?.lowercase(Locale.ROOT)
}

private fun String.inDomain(domain: String) = this == domain || endsWith(".$domain")

internal fun deliveryDomain(hostname: String): CdnProvider? = when {
    hostname.inDomain("fastly.net") -> CdnProvider.FASTLY
    hostname.inDomain("edgesuite.net") || hostname.inDomain("akamaiedge.net") ||
        hostname.inDomain("akamai.net") -> CdnProvider.AKAMAI
    hostname.endsWith(".ec.edge.apple") -> CdnProvider.APPLE
    else -> null
}

internal fun infrastructureDomain(hostname: String): CdnProvider? = when {
    hostname.inDomain("akadns.net") -> CdnProvider.AKAMAI
    hostname.inDomain("aaplimg.com") -> CdnProvider.APPLE
    else -> null
}

private val fastlyNode = Regex("""cache-([a-z]{3})[0-9]+-([A-Z]{3})""")
private val cacheHitCount = Regex("[0-9]+")
private val appleNode = Regex("""([a-z]{5})[0-9]+-(?:3p|xdc|edge|vip)-[a-z0-9]+-[0-9]+""")
private val viaEntry = Regex(
    """(?:[A-Za-z][A-Za-z0-9-]*/)?[0-9]+(?:\.[0-9]+)?[ \t]+([^ \t()]+)(?:[ \t]+\(([^()]*)\))?""",
)
private val acdnProduct = Regex("""acdn(?:/[0-9]+(?:\.[0-9]+)*)?""", RegexOption.IGNORE_CASE)
private val akamaiCacheStatus = Regex(
    """TCP_(?:HIT|MISS)(?:[ \t]+from[ \t]+([^ \t]+)(?:[ \t]+.*)?)?""",
    RegexOption.IGNORE_CASE,
)

internal enum class ViaService { APPLE, AKAMAI, FASTLY, VARNISH, OTHER }

internal data class ViaHop(val hostname: String, val service: ViaService, val appleCode: String?)

internal data class CacheEvidence(
    val fastlyCodes: List<String?>,
    val fastlyStandardChain: Boolean,
    val fastlyEdgeHit: Boolean,
    val via: List<ViaHop?>,
    val appleServer: Boolean,
    val akamaiServer: Boolean,
    val akamaiCache: Boolean,
) {
    val appleVia get() = via.any { it?.service == ViaService.APPLE }
    val akamaiVia get() = via.any { it?.service == ViaService.AKAMAI }
    val fastlyVia get() = via.any { it?.service == ViaService.FASTLY }

    val fastlyOuterVia get() = via.lastOrNull()?.service in setOf(ViaService.FASTLY, ViaService.VARNISH) &&
        via.dropLast(1).all { it?.service == ViaService.APPLE }

    val akamaiOuterVia get() = via.lastOrNull()?.service == ViaService.AKAMAI &&
        via.dropLast(1).all { it?.service == ViaService.APPLE }
}

internal fun parseCacheEvidence(http: CdnHttpEvidence): CacheEvidence {
    val fastlyCodes = http.servedBy.flatMap { it.split(',') }.map { field ->
        fastlyNode.matchEntire(field.trim())?.let { node ->
            node.groupValues[2].takeIf { it.lowercase(Locale.ROOT) == node.groupValues[1] }
        }
    }
    val cache = http.cache.flatMap { it.split(',') }.map { it.trim() }
    val hits = http.cacheHits.flatMap { it.split(',') }.map { it.trim() }
    val standardChain = fastlyCodes.size in 1..2 && fastlyCodes.all { it != null } &&
        cache.size == fastlyCodes.size && cache.all { it == "HIT" || it == "MISS" } &&
        (hits.isEmpty() || hits.size == fastlyCodes.size && hits.all(cacheHitCount::matches))
    return CacheEvidence(
        fastlyCodes = fastlyCodes,
        fastlyStandardChain = standardChain,
        fastlyEdgeHit = standardChain && cache.last() == "HIT",
        via = http.via.flatMap(::splitViaField).map { it?.let(::parseViaHop) },
        appleServer = http.server.any { acdnProduct.matches(it.trim()) },
        akamaiServer = http.server.any { it.trim().equals("AkamaiGHost", ignoreCase = true) },
        akamaiCache = cache.any { entry ->
            entry.equals("AkamaiGHost", ignoreCase = true) ||
                akamaiCacheStatus.matchEntire(entry)?.groupValues?.get(1)
                    ?.let(::normaliseCdnHostname)?.let(::deliveryDomain) == CdnProvider.AKAMAI
        },
    )
}

/** Split HTTP list entries without interpreting comma-separated text inside comments as hops. */
private fun splitViaField(field: String): List<String?> {
    val entries = mutableListOf<String>()
    var start = 0
    var depth = 0
    var escaped = false
    for ((index, char) in field.withIndex()) {
        if (char < ' ' && char != '\t' || char == '\u007f') return listOf(null)
        when {
            escaped -> escaped = false
            char == '\\' && depth > 0 -> escaped = true
            char == '(' -> depth++
            char == ')' -> if (--depth < 0) return listOf(null)
            char == ',' && depth == 0 -> {
                entries += field.substring(start, index)
                start = index + 1
            }
        }
    }
    if (depth != 0) return listOf(null)
    entries += field.substring(start)
    return entries
}

private fun parseViaHop(value: String): ViaHop? {
    val match = viaEntry.matchEntire(value.trim()) ?: return null
    val host = normaliseCdnHostname(match.groupValues[1]) ?: return null
    val product = match.groupValues[2].trim().substringBefore(' ').substringBefore('\t')
    val appleCode = if (host.substringAfter('.', "") in setOf("ts.apple.com", "aaplimg.com")) {
        appleNode.matchEntire(host.substringBefore('.'))?.groupValues?.get(1)
    } else {
        null
    }
    val service = when {
        appleCode != null || deliveryDomain(host) == CdnProvider.APPLE ||
            host == "acdn" || acdnProduct.matches(product) -> ViaService.APPLE
        host == "akamaighost" || product.equals("AkamaiGHost", ignoreCase = true) ||
            deliveryDomain(host) == CdnProvider.AKAMAI -> ViaService.AKAMAI
        deliveryDomain(host) == CdnProvider.FASTLY -> ViaService.FASTLY
        host == "varnish" -> ViaService.VARNISH
        else -> ViaService.OTHER
    }
    return ViaHop(host, service, appleCode)
}
