package io.github.aud_sin.presto.tv.clash

import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.parseAddress
import org.junit.Assert.*
import org.junit.Test

class ClashConfigTest {
    @Test fun `ordinary profiles retain their exact transport and endpoint family`() {
        for (protocol in listOf(DnsProtocol.UDP, DnsProtocol.TCP)) {
            for (literal in listOf("1.1.1.1", "2606:4700:4700::1111")) {
                val address = requireNotNull(parseAddress(literal))
                val profile = ResolverProfile("example", "Example", address, protocol)
                val config = requireNotNull(ClashConfig.from(profile, "Example"))
                val host = if (profile.family == 6) "[${address.hostAddress}]" else literal
                val expected = "${protocol.name.lowercase()}://$host:53"
                assertEquals(expected, config.nameserver)
                assertTrue(config.yaml().contains("nameserver:\n    - '$expected'"))
                assertTrue(config.yaml().contains("rules:\n  - MATCH,DIRECT\n"))
                assertTrue(config.yaml().contains("proxies:\n  - name: Presto Direct\n    type: direct"))
                assertTrue(config.yaml().contains("fallback: []"))
                assertTrue(config.yaml().contains("append-system-dns: false"))
                assertTrue(config.yaml().contains("default-nameserver:\n    - '$expected'"))
            }
        }
    }

    @Test fun `import name uses the displayed service and endpoint family`() {
        val address = requireNotNull(parseAddress("223.5.5.5"))
        val profile = ResolverProfile("alidns", "AliDNS", address, DnsProtocol.UDP,
            simplifiedChineseName = "阿里公共 DNS")
        val english = requireNotNull(ClashConfig.from(profile, profile.name))
        val chinese = requireNotNull(ClashConfig.from(profile, requireNotNull(profile.simplifiedChineseName)))
        assertEquals("AliDNS IPv4", english.name)
        assertEquals("阿里公共 DNS IPv4", chinese.name)
        assertEquals(english.yaml(), chinese.yaml())
        val tcp = requireNotNull(ClashConfig.from(profile.copy(protocol = DnsProtocol.TCP), profile.name))
        assertEquals(english.name, tcp.name)
        assertEquals("tcp://223.5.5.5:53", tcp.nameserver)
        assertEquals("udp://223.5.5.5:53", english.nameserver)
    }

    @Test fun `current network encrypted and invalid profiles cannot generate a configuration`() {
        val address = requireNotNull(parseAddress("1.1.1.1"))
        assertNull(ClashConfig.from(CurrentNetworkDns, "Current network DNS"))
        assertNull(ClashConfig.from(null, "Unknown"))
        for (protocol in listOf(DnsProtocol.DOH, DnsProtocol.DOT)) {
            assertNull(ClashConfig.from(ResolverProfile("example", "Example", address, protocol), "Example"))
        }
        assertNull(ClashConfig.from(ResolverProfile("example", "Example", address, DnsProtocol.UDP, family = 6), "Example"))
        for (literal in listOf("0.0.0.0", "127.0.0.1", "224.0.0.1", "fe80::1")) {
            assertNull(ClashConfig.from(ResolverProfile("example", "Example", parseAddress(literal), DnsProtocol.TCP), "Example"))
        }
    }
}
