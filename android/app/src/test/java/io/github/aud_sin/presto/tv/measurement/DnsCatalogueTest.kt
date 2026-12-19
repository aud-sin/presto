package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.ui.BenchmarkConfiguration
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsCatalogueTest {
    private data class ApprovedService(
        val name: String,
        val primary: List<String>,
        val secondary: List<String>,
        val doh: String? = null,
        val dot: String? = null,
        val chineseName: String? = null,
    ) {
        val primaryByFamily = listOf(4, 6).zip(primary.map { checkNotNull(parseAddress(it)) }).toMap()
        val secondaryByFamily = secondary.map { checkNotNull(parseAddress(it)) }.associateBy { it.family }
        val transports = listOf("udp", "tcp") + listOfNotNull(doh?.let { "doh" }, dot?.let { "dot" })
    }

    private val approved = linkedMapOf(
        "alidns" to ApprovedService("AliDNS", listOf("223.5.5.5", "2400:3200::1"),
            listOf("223.6.6.6", "2400:3200:baba::1"), "https://dns.alidns.com/dns-query", "dns.alidns.com",
            "阿里公共 DNS"),
        "dnspod" to ApprovedService("DNSPod", listOf("119.29.29.29", "2402:4e00::"),
            listOf("2402:4e00:1::"), "https://doh.pub/dns-query", "dot.pub", "腾讯 DNSPod"),
        "114dns" to ApprovedService("114DNS", listOf("114.114.114.114"), listOf("114.114.115.115")),
        "baidu" to ApprovedService("Baidu Public DNS", listOf("180.76.76.76", "2400:da00::6666"), emptyList(),
            chineseName = "百度公共 DNS"),
        "hinet" to ApprovedService("HiNet", listOf("168.95.1.1", "2001:b000:168::1"),
            listOf("168.95.192.1", "2001:b000:168::2"), "https://dns.hinet.net/dns-query",
            chineseName = "中华电信"),
        "quad101" to ApprovedService("Quad101", listOf("101.101.101.101", "2001:de4::101"),
            listOf("101.102.103.104", "2001:de4::102"), "https://dns.twnic.tw/dns-query", "dns.twnic.tw"),
        "kt" to ApprovedService("KT", listOf("168.126.63.1"), listOf("168.126.63.2")),
        "ntt" to ApprovedService("NTT", listOf("129.250.35.250", "2001:418:3ff::53"),
            listOf("129.250.35.251", "2001:418:3ff::1:53")),
        "cloudflare" to ApprovedService("Cloudflare", listOf("1.1.1.1", "2606:4700:4700::1111"),
            listOf("1.0.0.1", "2606:4700:4700::1001"), "https://cloudflare-dns.com/dns-query", "one.one.one.one"),
        "google" to ApprovedService("Google Public DNS", listOf("8.8.8.8", "2001:4860:4860::8888"),
            listOf("8.8.4.4", "2001:4860:4860::8844"), "https://dns.google/dns-query", "dns.google"),
        "quad9" to ApprovedService("Quad9", listOf("9.9.9.9", "2620:fe::fe"),
            listOf("149.112.112.112", "2620:fe::9"), "https://dns.quad9.net/dns-query", "dns.quad9.net"),
        "opendns" to ApprovedService("OpenDNS", listOf("208.67.222.222", "2620:119:35::35"),
            listOf("208.67.220.220", "2620:119:53::53"), "https://dns.opendns.com/dns-query", "dns.opendns.com"),
    )
    private val legacy = linkedMapOf(
        "chongqing" to "61.128.128.68", "pccw" to "205.252.144.228", "hkbn" to "203.80.96.10",
        "ctm" to "202.175.3.8", "iij" to "210.130.1.1", "sk" to "219.250.36.130", "singtel" to "165.21.83.88",
    )

    private val asset = File(checkNotNull(System.getProperty("presto.dnsCatalogue"))).readText()
    private val shared = File(checkNotNull(System.getProperty("presto.catalogues")))
    private val catalogue = DnsCatalogue.load { path ->
        assertEquals("dns/catalogue.json", path)
        asset
    }
    private val active = catalogue.profiles.filter { it.status == DnsCatalogueStatus.ACTIVE }

    @Test fun dc01ReadsAnIndependentRevisionAndTheApprovedServiceOrder() {
        assertEquals(1, catalogue.revision)
        val activeServices = catalogue.services.filter { it.status == DnsCatalogueStatus.ACTIVE }
        assertEquals(approved.keys.toList(), activeServices.map { it.id })
        assertEquals(19, catalogue.services.size)
        assertEquals("current-network-dns", CurrentNetworkDns.id)
        assertFalse(catalogue.services.any { it.id == CurrentNetworkDns.id })
        assertFalse(catalogue.profiles.any { it.id == CurrentNetworkDns.id })
        for (service in activeServices) {
            val expected = approved.getValue(service.id)
            assertEquals(expected.name, service.name)
            assertEquals(expected.chineseName, service.simplifiedChineseName)
            assertTrue(service.sources.isNotEmpty())
        }
    }

    @Test fun dc02MatchesTheApprovedProfileMatrixAndUniqueIds() {
        val expectedIds = approved.flatMap { (resolver, expected) ->
            expected.transports.flatMap { transport -> expected.primaryByFamily.keys.map { "$resolver/$transport/$it" } }
        }
        assertEquals(expectedIds.toSet(), active.map { it.id }.toSet())
        assertEquals(74, active.size)
        assertEquals(88, catalogue.profiles.map { it.id }.distinct().size)
        assertEquals(mapOf(4 to 39, 6 to 35), active.groupingBy { it.family }.eachCount())
        assertEquals(mapOf(4 to 12, 6 to 10), familyCounts(DnsProtocol.UDP))
        assertEquals(mapOf(4 to 12, 6 to 10), familyCounts(DnsProtocol.TCP))
        assertEquals(mapOf(4 to 8, 6 to 8), familyCounts(DnsProtocol.DOH))
        assertEquals(mapOf(4 to 7, 6 to 7), familyCounts(DnsProtocol.DOT))
    }

    @Test fun dc03ReadsEveryApprovedAddressEndpointAndPort() {
        for (service in catalogue.services.filter { it.status == DnsCatalogueStatus.ACTIVE }) {
            val expected = approved.getValue(service.id)
            assertEquals(service.id, expected.primaryByFamily, service.primaryAddresses)
            assertEquals(service.id, expected.secondaryByFamily, service.secondaryAddresses)
            for (profile in service.profiles) {
                val (port, endpoint) = when (profile.protocol) {
                    DnsProtocol.UDP, DnsProtocol.TCP ->
                        53 to CatalogueDnsEndpoint.Traditional(expected.primaryByFamily.getValue(profile.family))
                    DnsProtocol.DOH -> 443 to expected.doh
                    DnsProtocol.DOT -> 853 to expected.dot
                }
                assertEquals(profile.id, port, profile.protocol.port)
                assertEquals(profile.id, endpoint, when (val actual = profile.endpoint) {
                    is CatalogueDnsEndpoint.Traditional -> actual
                    is CatalogueDnsEndpoint.Encrypted -> actual.endpoint
                })
            }
        }
    }

    @Test fun dc04ReadsTraditionalStaticAndDynamicDefinitions() {
        assertEquals(44, active.count { it.endpoint is CatalogueDnsEndpoint.Traditional })
        val encrypted = active.mapNotNull { profile ->
            (profile.endpoint as? CatalogueDnsEndpoint.Encrypted)?.let { profile to it.bootstrap }
        }
        val dynamic = encrypted.filter { (_, bootstrap) -> bootstrap == DnsBootstrap.Dynamic }.map { (profile, _) -> profile.id }
        assertEquals(listOf("dnspod/doh/4", "dnspod/doh/6", "dnspod/dot/4", "dnspod/dot/6"), dynamic)
        val static = encrypted.filter { (_, bootstrap) -> bootstrap is DnsBootstrap.Static }
        assertEquals(26, static.size)
        for ((profile, bootstrap) in static) {
            val expected = approved.getValue(profile.resolver)
            assertEquals(profile.id, DnsBootstrap.Static(expected.primaryByFamily.getValue(profile.family)), bootstrap)
        }
    }

    @Test fun dc05PreservesTheOldIdsAndTheirExecutableEndpointDefinitions() {
        val old = JSONArray(shared.resolve("resolvers.json").readText()).objects()
        assertEquals(listOf("chongqing", "pccw", "hkbn", "hinet", "quad101", "ctm", "iij", "ntt",
            "kt", "sk", "singtel", "alidns", "dnspod", "google", "cloudflare", "quad9", "opendns"),
            old.map { it.getString("id") })
        assertEquals(listOf("129.250.35.250"), old.single { it.getString("id") == "ntt" }.getJSONArray("addresses").strings())
        val profiles = oldProfiles()
        assertEquals(62, profiles.size)
        assertEquals(legacy.keys.toList(), catalogue.services.filter { it.status == DnsCatalogueStatus.LEGACY }.map { it.id })
        val definitions = catalogue.profiles.associateBy { it.id }
        val oldIds = profiles.map { it.id }.toSet()
        val legacyIds = legacy.keys.flatMap { listOf("$it/udp/4", "$it/tcp/4") }.toSet()
        assertEquals(legacyIds, catalogue.profiles.filter { it.status == DnsCatalogueStatus.LEGACY }.map { it.id }.toSet())
        assertEquals(48, oldIds.intersect(active.map { it.id }.toSet()).size)
        assertEquals(26, definitions.keys.minus(oldIds).size)
        for (profile in profiles) {
            val current = definitions.getValue(profile.id)
            val address = requireNotNull(profile.address)
            val expected = if (profile.endpoint == null) CatalogueDnsEndpoint.Traditional(address) else
                CatalogueDnsEndpoint.Encrypted(profile.endpoint, DnsBootstrap.Static(address))
            assertEquals(profile.id, expected, current.endpoint)
            legacy[profile.resolver]?.let { assertEquals(parseAddress(it), profile.address) }
        }
    }

    @Test fun dc05ReadsLegacyStatusAtProfileLevelOnAnActiveService() {
        val document = JSONObject(asset)
        document.getJSONArray("services").getJSONObject(0).put("legacy_profiles", listOf("alidns/doh/6"))
        val mixed = DnsCatalogue.load { document.toString() }.services.first()
        assertEquals(DnsCatalogueStatus.ACTIVE, mixed.status)
        assertEquals(listOf("alidns/doh/6"), mixed.profiles.filter { it.status == DnsCatalogueStatus.LEGACY }.map { it.id })
    }

    @Test fun dc06AndDc16UseOneBundledCatalogueForSelectionsAndPlans() {
        val paths = mutableListOf<String>()
        val current = Catalogues.loadBenchmark { path ->
            paths += path
            if (path == "dns/catalogue.json") asset else bundledCatalogueAsset(path)
        }
        assertEquals(listOf("dns/catalogue.json", "programmes.json"), paths)
        assertEquals(88, current.profiles.size)
        assertEquals(74, current.activeProfiles.values.sumOf { it.size })
        val previous = BenchmarkConfiguration(dns = oldProfiles().map { it.id }.toSet())
        assertEquals(previous, BenchmarkConfiguration.restoreExact(JSONObject(previous.encode())))
        assertEquals(listOf(CurrentNetworkDns), BenchmarkConfiguration.restore(null).resolveDns(current))
        val document = JSONObject(File(checkNotNull(System.getProperty("presto.contract.fixture"))).readText())
            .getJSONObject("measurement_plan")
        val previousPlan = document.toString().byteInputStream().use(MeasurementPlan::read)
        val withFixture = current.withLegacyFixtureProgramme()
        assertTrue(previousPlan.resolve(withFixture).groups.values.flatten().any { it.id == "chongqing/udp/4" })
        val newIds = active.map { it.id }.toSet() - previous.dns
        for (id in newIds) {
            document.getJSONArray("groups").getJSONObject(0).getJSONArray("profiles").put(0, id)
            val plan = document.toString().byteInputStream().use(MeasurementPlan::read)
            assertEquals(id, plan.groups.first().profiles.first())
            assertEquals(id, plan.resolve(withFixture).groups.values.first().first().id)
        }
        assertNull(current.profiles.single { it.id == "dnspod/udp/4" }.endpoint)
    }

    private fun oldProfiles() = JSONArray(shared.resolve("resolvers.json").readText()).objects().flatMap { service ->
        val families = service.getJSONArray("addresses").strings().map { checkNotNull(parseAddress(it)) }.distinctBy { it.family }
        DnsProtocol.entries.flatMap { protocol ->
            val endpoint = service.optionalString(protocol.name.lowercase())
            if (protocol in setOf(DnsProtocol.DOH, DnsProtocol.DOT) && endpoint == null) emptyList()
            else families.map { ResolverProfile(service.getString("id"), service.getString("name"), it, protocol, endpoint) }
        }
    }

    private fun familyCounts(protocol: DnsProtocol) = active.filter { it.protocol == protocol }.groupingBy { it.family }.eachCount()
}
