package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.parseIpv4
import io.github.aud_sin.presto.tv.network.LocalLinkDetails
import io.github.aud_sin.presto.tv.network.RouteKind
import io.github.aud_sin.presto.tv.playback.setup.PlaybackSetup
import java.net.InetSocketAddress

internal enum class ControlledPlaybackDns(val id: String, val wireEndpoint: InetSocketAddress? = null) {
    CURRENT(CurrentNetworkDns.id),
    HINET("hinet/udp/4", InetSocketAddress(checkNotNull(parseIpv4("168.95.1.1")), DnsProtocol.UDP.port));

    fun accepts(selection: DnsSelection): Boolean = when (this) {
        CURRENT -> selection == CurrentNetworkDns
        HINET -> selection is ResolverProfile && selection.id == id && selection.address == wireEndpoint?.address &&
            selection.endpoint == null && selection.bootstrap == null
    }

    fun confirm(setup: PlaybackSetup): Boolean {
        if (this == CURRENT) {
            setup.confirmCurrentNetworkDns()
            return true
        }
        val candidate = setup.proposeDns(id) ?: return false
        if (!accepts(candidate.profile)) {
            setup.cancelDns(candidate)
            return false
        }
        return setup.confirmDns(candidate)
    }

    fun eligibleLink(link: LocalLinkDetails): Boolean {
        if (link.interfaceName == null) return false
        return when (this) {
            CURRENT -> link.addresses.isNotEmpty() && link.configuredDns.isNotEmpty() &&
                link.routes.any { it.isDefault }
            HINET -> link.addresses(4).any {
                val address = it.address
                !address.isAnyLocalAddress && !address.isLinkLocalAddress &&
                    !address.isLoopbackAddress && !address.isMulticastAddress
            } && link.routes.any {
                it.isDefault && it.destination == "0.0.0.0/0" && (it.kind == null || it.kind == RouteKind.UNICAST)
            }
        }
    }
}
