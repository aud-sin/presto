package io.github.aud_sin.presto.tv.measurement

import java.net.InetAddress
import org.json.JSONObject

internal enum class DnsCatalogueStatus { ACTIVE, LEGACY }

internal sealed interface DnsBootstrap {
    data class Static(val address: InetAddress) : DnsBootstrap
    data object Dynamic : DnsBootstrap
}

internal sealed interface CatalogueDnsEndpoint {
    data class Traditional(val address: InetAddress) : CatalogueDnsEndpoint
    data class Encrypted(val endpoint: String, val bootstrap: DnsBootstrap) : CatalogueDnsEndpoint
}

internal data class DnsProfileDefinition(
    val resolver: String,
    val protocol: DnsProtocol,
    val family: Int,
    val status: DnsCatalogueStatus,
    val endpoint: CatalogueDnsEndpoint,
) {
    val id get() = dnsProfileId(resolver, protocol, family)
}

internal data class DnsServiceDefinition(
    val id: String,
    val name: String,
    val simplifiedChineseName: String?,
    val region: String,
    val status: DnsCatalogueStatus,
    val primaryAddresses: Map<Int, InetAddress>,
    val secondaryAddresses: Map<Int, InetAddress>,
    val sources: List<String>,
    val configurationNote: String?,
    val accessPolicyNote: String?,
    val profiles: List<DnsProfileDefinition>,
)

internal data class DnsCatalogue(val revision: Int, val services: List<DnsServiceDefinition>) {
    val profiles get() = services.flatMap { it.profiles }

    companion object {
        const val ASSET_PATH = "dns/catalogue.json"

        // Definitions are independent of the executable Benchmark selections.
        fun load(readAsset: (String) -> String): DnsCatalogue {
            val document = JSONObject(readAsset(ASSET_PATH))
            val revision = document.getInt("revision")
            require(revision > 0) { "The DNS catalogue requires a positive revision." }
            val services = document.getJSONArray("services").objects().map(JSONObject::readService)
            require(services.distinctBy { it.id }.size == services.size) { "Duplicate DNS catalogue service ID." }
            return DnsCatalogue(revision, services)
        }
    }
}

private fun JSONObject.readService(): DnsServiceDefinition {
    val id = getString("id")
    val status = when (getString("status")) {
        "active" -> DnsCatalogueStatus.ACTIVE
        "legacy" -> DnsCatalogueStatus.LEGACY
        else -> throw IllegalArgumentException("Unknown DNS catalogue status for $id.")
    }
    val primary = addressesByFamily(getJSONArray("addresses").strings())
    val secondary = addressesByFamily(optJSONArray("secondary_addresses")?.strings().orEmpty())
    require(primary.isNotEmpty() && secondary.keys.all { it in primary && primary[it] != secondary[it] }) {
        "Invalid primary or secondary DNS addresses for $id."
    }
    val encrypted = mapOf(DnsProtocol.DOH to optionalString("doh"), DnsProtocol.DOT to optionalString("dot"))
    val bootstrap = optionalString("bootstrap")
    require(if (encrypted.values.any { it != null }) bootstrap in setOf("static", "dynamic") else bootstrap == null) {
        "Invalid encrypted DNS bootstrap policy for $id."
    }
    val legacyIds = optJSONArray("legacy_profiles")?.strings().orEmpty().toSet()
    val profiles = DnsProtocol.entries.flatMap { protocol ->
        val endpoint = encrypted[protocol]
        if (protocol in encrypted && endpoint == null) return@flatMap emptyList()
        primary.map { (family, address) ->
            val profileStatus = if (dnsProfileId(id, protocol, family) in legacyIds) DnsCatalogueStatus.LEGACY else status
            val target = if (endpoint == null) CatalogueDnsEndpoint.Traditional(address) else
                CatalogueDnsEndpoint.Encrypted(endpoint,
                    if (bootstrap == "dynamic") DnsBootstrap.Dynamic else DnsBootstrap.Static(address))
            DnsProfileDefinition(id, protocol, family, profileStatus, target)
        }
    }
    require(legacyIds.all { legacy -> profiles.any { it.id == legacy } }) { "Unknown Legacy profile for $id." }
    return DnsServiceDefinition(id, getString("name"), optionalString("name_zh_cn"), getString("region"),
        status, primary, secondary, getJSONArray("sources").strings(), optionalString("configuration_note"),
        optionalString("access_policy_note"), profiles)
}

private fun addressesByFamily(values: List<String>): Map<Int, InetAddress> {
    val addresses = values.map { requireNotNull(parseAddress(it)) { "Expected a numeric DNS address." } }
    return addresses.associateBy { it.family }.also {
        require(it.size == addresses.size) { "Duplicate DNS address family." }
    }
}
