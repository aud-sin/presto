package io.github.aud_sin.presto.tv.network

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.RouteInfo
import android.os.Build
import android.os.Handler
import android.system.OsConstants
import io.github.aud_sin.presto.tv.measurement.family
import java.io.Closeable
import java.net.InetAddress

internal const val VPN_PRESENT = "Disconnect the VPN manually before running diagnostics."

internal data class PhysicalNetwork(val network: Network, val transport: String, val isDefault: Boolean) {
    val label get() = "$transport · network ${network.networkHandle}"
}

internal data class NetworkSnapshot(
    val defaultLabel: String,
    val blockedReason: String?,
    val physical: List<PhysicalNetwork>,
    val vpn: VpnObservation,
)

internal class AndroidNetworks(private val connectivity: ConnectivityManager) {
    fun selectedLink(network: Network): LocalLinkDetails? = connectivity.getLinkProperties(network)?.localDetails()

    fun configuredDns(network: Network): List<String>? = try {
        connectivity.getLinkProperties(network)?.dnsServers?.mapNotNull { it.hostAddress?.substringBefore('%') }
    } catch (_: RuntimeException) {
        null
    }

    fun sourceAddresses(network: Network): Set<InetAddress> =
        connectivity.getLinkProperties(network)?.linkAddresses.orEmpty().map { it.address }
            .filter { usableSource(it) }.toSet()

    fun unavailableFamily(network: Network, family: Int): String? {
        val link = connectivity.getLinkProperties(network)
        if (link?.linkAddresses.orEmpty().none { it.address.family == family && usableSource(it.address) }) {
            return "The selected network has no usable IPv$family source address."
        }
        if (family == 6 && link?.routes.orEmpty().none { it.isDefaultRoute && it.destination.address.family == 6 }) {
            return "The selected network has no IPv6 default route."
        }
        return null
    }

    private fun usableSource(address: InetAddress): Boolean =
        !address.isAnyLocalAddress && !address.isLinkLocalAddress && !address.isLoopbackAddress && !address.isMulticastAddress

    fun snapshot(): NetworkSnapshot {
        val active = connectivity.activeNetwork
        val activeCaps = active?.let(connectivity::getNetworkCapabilities)
        val visible = visibleCapabilities()
        val vpnPresent = activeCaps?.isVpn() == true || visible.any { (_, caps) -> caps?.isVpn() == true }
        val physical = visible.mapNotNull { (network, caps) ->
            caps ?: return@mapNotNull null
            val transport = caps.physicalTransport()?.label
            if (transport != null && !caps.isVpn() && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                PhysicalNetwork(network, transport, network == active)
            } else {
                null
            }
        }.sortedWith(compareByDescending<PhysicalNetwork> { it.isDefault }.thenBy { it.network.networkHandle })
        return NetworkSnapshot(
            defaultLabel = when {
                activeCaps == null -> "Unavailable"
                activeCaps.isVpn() -> "VPN"
                else -> activeCaps.physicalTransport()?.label ?: "Other transport"
            },
            blockedReason = when {
                vpnPresent -> VPN_PRESENT
                activeCaps == null -> "Android's default network is unavailable."
                physical.isEmpty() -> "Connect Wi-Fi or Ethernet to run diagnostics."
                else -> null
            },
            physical = physical,
            vpn = when {
                vpnPresent -> VpnObservation.DETECTED
                active != null && activeCaps == null || visible.any { it.second == null } -> VpnObservation.UNKNOWN
                else -> VpnObservation.NOT_DETECTED
            },
        )
    }

    @Suppress("DEPRECATION") // Enumerate app-visible networks without requesting a connection.
    private fun visibleCapabilities() =
        connectivity.allNetworks.map { it to connectivity.getNetworkCapabilities(it) }

    fun localDiagnostics(): LocalNetworkDiagnostics = try {
        val active = connectivity.activeNetwork
        val available = visibleCapabilities().toMap().toMutableMap()
        if (active != null && available[active] == null) available[active] = connectivity.getNetworkCapabilities(active)
        val observed = selectDiagnosticNetwork(active, available.map { (network, caps) ->
            ObservedNetwork(network, caps?.physicalTransport(), caps?.isVpn())
        })
        val physical = observed.physical
        val link = physical?.let {
            try {
                connectivity.getLinkProperties(it.network)?.localDetails()
            } catch (_: RuntimeException) {
                null
            }
        }
        LocalNetworkDiagnostics(observed.connection, physical?.transport, observed.vpn, link)
    } catch (_: RuntimeException) {
        LocalNetworkDiagnostics.Unavailable
    }

    fun observe(
        changed: () -> Unit,
        physicalLost: (Network) -> Unit = {},
        defaultLost: () -> Unit = {},
        vpnDetected: () -> Unit = {},
        includeLocalNetworks: Boolean = false,
        handler: Handler? = null,
        physicalAvailable: (Network) -> Unit = {},
        registrationSettled: () -> Unit = {},
    ): Closeable {
        val defaults = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = changed()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (includeLocalNetworks) changed()
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.isVpn()) vpnDetected()
                changed()
            }
            override fun onLost(network: Network) {
                defaultLost()
                changed()
            }
        }
        val visible = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                physicalAvailable(network)
                changed()
            }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = changed()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.isVpn()) vpnDetected()
                changed()
            }
            override fun onLost(network: Network) {
                physicalLost(network)
                changed()
            }
        }
        val request = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .apply { if (!includeLocalNetworks) addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
            .build()
        try {
            if (handler == null) connectivity.registerDefaultNetworkCallback(defaults)
            else connectivity.registerDefaultNetworkCallback(defaults, handler)
        } catch (error: RuntimeException) {
            registrationSettled()
            throw error
        }
        try {
            if (handler == null) connectivity.registerNetworkCallback(request, visible)
            else connectivity.registerNetworkCallback(request, visible, handler)
        } catch (error: RuntimeException) {
            connectivity.unregisterNetworkCallback(defaults)
            registrationSettled()
            throw error
        }
        return Closeable {
            try {
                connectivity.unregisterNetworkCallback(visible)
            } finally {
                connectivity.unregisterNetworkCallback(defaults)
            }
        }
    }

    private fun NetworkCapabilities.isVpn(): Boolean = hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
        !hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)

    private fun NetworkCapabilities.physicalTransport(): PhysicalTransport? = when {
        hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> PhysicalTransport.ETHERNET
        hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> PhysicalTransport.WIFI
        else -> null
    }
}

private fun LinkProperties.localDetails() = LocalLinkDetails(
    interfaceName,
    linkAddresses.map {
        val scope = when (it.scope) {
            OsConstants.RT_SCOPE_UNIVERSE -> AddressScope.GLOBAL
            OsConstants.RT_SCOPE_SITE -> AddressScope.SITE_LOCAL
            OsConstants.RT_SCOPE_LINK -> AddressScope.LINK_LOCAL
            OsConstants.RT_SCOPE_HOST -> AddressScope.HOST
            else -> AddressScope.UNKNOWN
        }
        LocalAddress(it.address, it.prefixLength, scope)
    },
    dnsServers.mapNotNull { it.hostAddress },
    if (Build.VERSION.SDK_INT >= 28) LocalPrivateDns(isPrivateDnsActive, privateDnsServerName)
    else LocalPrivateDns(null),
    routes.map { it.localRoute() }.sortedByDescending { it.isDefault },
)

private fun RouteInfo.localRoute(): LocalRoute {
    val kind = if (Build.VERSION.SDK_INT >= 33) when (type) {
        RouteInfo.RTN_UNICAST -> RouteKind.UNICAST
        RouteInfo.RTN_UNREACHABLE -> RouteKind.UNREACHABLE
        RouteInfo.RTN_THROW -> RouteKind.CONTINUE_LOOKUP
        else -> RouteKind.UNKNOWN
    } else null
    return LocalRoute(destination.toString(), gateway?.takeUnless { it.isAnyLocalAddress }?.hostAddress,
        getInterface(), isDefaultRoute, kind)
}
