package io.github.aud_sin.presto.tv.measurement

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.xbill.DNS.Address

internal enum class DnsProtocol(val port: Int) { UDP(53), TCP(53), DOH(443), DOT(853) }

internal enum class DnsRecordType(val family: Int) { A(4), AAAA(6) }

internal sealed interface DnsSelection {
    val id: String
}

internal data object CurrentNetworkDns : DnsSelection {
    override val id = "current-network-dns"
}

internal data class ResolverProfile(
    val resolver: String,
    val name: String,
    val address: InetAddress?,
    val protocol: DnsProtocol,
    val endpoint: String? = null,
    val family: Int = requireNotNull(address).family,
    val bootstrap: DnsBootstrap? = endpoint?.let { DnsBootstrap.Static(requireNotNull(address)) },
    val simplifiedChineseName: String? = null,
) : DnsSelection {
    override val id get() = dnsProfileId(resolver, protocol, family)
    val tlsHostname get() = if (protocol == DnsProtocol.DOH) endpoint?.toHttpUrl()?.host else endpoint
    val bootstrapStrategy get() = when (bootstrap) {
        null -> null
        is DnsBootstrap.Static -> "static"
        DnsBootstrap.Dynamic -> "dynamic"
    }
}

internal fun dnsProfileId(resolver: String, protocol: DnsProtocol, family: Int) =
    "$resolver/${protocol.name.lowercase()}/$family"

internal data class Catalogues(val dns: DnsCatalogue, val programmeCatalogue: ProgrammeCatalogue) {
    val resolvers get() = dns.services
    val profiles = resolvers.flatMap { service -> service.profiles.map(service::executableProfile) }
    val activeServices = resolvers.filter { it.status == DnsCatalogueStatus.ACTIVE }
    val activeProfiles = activeServices.associateWith { service ->
        service.profiles.filter { it.status == DnsCatalogueStatus.ACTIVE }.map(service::executableProfile)
    }

    companion object {
        fun loadBenchmark(readAsset: (String) -> String): Catalogues = Catalogues(
            DnsCatalogue.load(readAsset),
            ProgrammeCatalogue.load(readAsset),
        )
    }
}

internal fun DnsServiceDefinition.executableProfile(profile: DnsProfileDefinition): ResolverProfile {
    val target = profile.endpoint
    val encrypted = target as? CatalogueDnsEndpoint.Encrypted
    val address = (target as? CatalogueDnsEndpoint.Traditional)?.address
        ?: (encrypted?.bootstrap as? DnsBootstrap.Static)?.address
    return ResolverProfile(id, name, address, profile.protocol, encrypted?.endpoint, profile.family,
        encrypted?.bootstrap, simplifiedChineseName)
}

internal fun JSONObject.optionalString(key: String): String? = (opt(key) as? String)?.takeIf { it.isNotEmpty() }

internal fun JSONArray.objects(): List<JSONObject> = List(length(), ::getJSONObject)
internal fun JSONArray.strings(): List<String> = List(length(), ::getString)

internal fun parseIpv4(value: String): Inet4Address? {
    val parts = value.split('.')
    if (parts.size != 4) return null
    val octets = parts.map { part -> part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null }
    return InetAddress.getByAddress(ByteArray(4) { octets[it].toByte() }) as Inet4Address
}

internal fun parseAddress(value: String): InetAddress? {
    if (':' !in value) return parseIpv4(value)
    return Address.toByteArray(value, Address.IPv6)?.let { Inet6Address.getByAddress(null, it, -1) }
}

internal val InetAddress.family get() = if (this is Inet6Address) 6 else 4

internal val addressOrder = Comparator<InetAddress> { left, right ->
    val familyOrder = left.family.compareTo(right.family)
    if (familyOrder != 0) familyOrder else {
        val a = left.address
        val b = right.address
        val index = a.indices.firstOrNull { a[it] != b[it] }
        if (index == null) 0 else (a[index].toInt() and 255).compareTo(b[index].toInt() and 255)
    }
}
