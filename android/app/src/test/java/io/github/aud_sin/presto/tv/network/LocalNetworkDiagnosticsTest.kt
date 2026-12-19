package io.github.aud_sin.presto.tv.network

import io.github.aud_sin.presto.tv.measurement.parseAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalNetworkDiagnosticsTest {
    private val wifi = ObservedNetwork("wifi", PhysicalTransport.WIFI, false)
    private val ethernet = ObservedNetwork("ethernet", PhysicalTransport.ETHERNET, false)
    private val vpn = ObservedNetwork("vpn", null, true)

    @Test fun selectsTheDefaultPhysicalNetworkAndKeepsVpnVisibilitySeparate() {
        assertEquals(ObservedConnections(wifi, ConnectionObservation.DEFAULT_PHYSICAL, VpnObservation.NOT_DETECTED),
            selectDiagnosticNetwork(wifi.network, listOf(ethernet, wifi)))
        assertEquals(ObservedConnections(wifi, ConnectionObservation.VISIBLE_PHYSICAL, VpnObservation.DETECTED),
            selectDiagnosticNetwork(vpn.network, listOf(vpn, wifi)))
        assertEquals(ObservedConnections<String>(null, ConnectionObservation.MULTIPLE, VpnObservation.DETECTED),
            selectDiagnosticNetwork(vpn.network, listOf(vpn, wifi, ethernet)))
    }

    @Test fun distinguishesNoPhysicalConnectionMissingObservationsAndUnavailableData() {
        val disconnected = selectDiagnosticNetwork<String>(null, emptyList())
        assertNull(disconnected.physical)
        assertEquals(ConnectionObservation.DISCONNECTED, disconnected.connection)
        assertEquals(VpnObservation.NOT_DETECTED, disconnected.vpn)
        val partial = selectDiagnosticNetwork("pending", listOf(ObservedNetwork("pending", null, null)))
        assertEquals(ConnectionObservation.UNKNOWN, partial.connection)
        assertEquals(VpnObservation.UNKNOWN, partial.vpn)
        assertEquals(ConnectionObservation.UNAVAILABLE, LocalNetworkDiagnostics.Unavailable.connection)
        assertEquals(VpnObservation.UNAVAILABLE, LocalNetworkDiagnostics.Unavailable.vpn)
        assertNull(LocalNetworkDiagnostics.Unavailable.link)
    }

    @Test fun selectsRepresentativeAddressesAndKeepsEveryAddressAndPrefixForDetails() {
        fun address(value: String, prefix: Int, scope: AddressScope = AddressScope.GLOBAL) =
            LocalAddress(requireNotNull(parseAddress(value)), prefix, scope)
        val linkLocal = address("fe80::1", 64)
        val uniqueLocal = address("fd00::1", 64)
        val global = address("2001:db8::1", 56)
        val firstV4 = address("192.0.2.1", 24)
        val secondV4 = address("198.51.100.1", 25)
        val link = LocalLinkDetails(null, listOf(linkLocal, firstV4, uniqueLocal, secondV4, global),
            emptyList(), LocalPrivateDns(null), emptyList())
        assertEquals(listOf(firstV4, secondV4), link.addresses(4))
        assertEquals(listOf(linkLocal, uniqueLocal, global), link.addresses(6))
        assertEquals(firstV4, link.addresses(4).representativeAddress())
        assertEquals(global, link.addresses(6).representativeAddress())
        assertEquals(linkLocal, listOf(linkLocal).representativeAddress())
        assertEquals(listOf(AddressScope.LINK_LOCAL, AddressScope.UNIQUE_LOCAL, AddressScope.GLOBAL),
            link.addresses(6).map { it.scope })
        assertEquals(listOf(64, 64, 56), link.addresses(6).map { it.prefixLength })
    }

    @Test fun keepsConfiguredDnsSeparateFromPrivateDnsStatusAndServerName() {
        val configured = listOf("192.0.2.53", "2001:db8::53")
        val named = LocalPrivateDns(true, "resolver.example")
        val link = LocalLinkDetails(null, emptyList(), configured, named, emptyList())
        assertEquals(configured, link.configuredDns)
        assertEquals(PrivateDnsState.ACTIVE_NAMED, link.privateDns.state)
        assertEquals("resolver.example", link.privateDns.serverName)
        assertEquals(PrivateDnsState.ACTIVE_AUTOMATIC, LocalPrivateDns(true).state)
        assertEquals(PrivateDnsState.INACTIVE, LocalPrivateDns(false, "resolver.example").state)
        assertEquals(PrivateDnsState.UNAVAILABLE, LocalPrivateDns(null).state)
        assertNull(emptyList<LocalAddress>().representativeAddress())
    }
}
