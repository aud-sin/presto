package io.github.aud_sin.presto.tv.network

import io.github.aud_sin.presto.tv.measurement.family
import java.net.InetAddress

internal enum class PhysicalTransport(val label: String) { WIFI("Wi-Fi"), ETHERNET("Ethernet") }
internal enum class ConnectionObservation { DEFAULT_PHYSICAL, VISIBLE_PHYSICAL, MULTIPLE, DISCONNECTED, UNKNOWN, UNAVAILABLE }
internal enum class VpnObservation { DETECTED, NOT_DETECTED, UNKNOWN, UNAVAILABLE }
internal enum class AddressScope { GLOBAL, UNIQUE_LOCAL, SITE_LOCAL, LINK_LOCAL, HOST, UNKNOWN }
internal enum class RouteKind { UNICAST, UNREACHABLE, CONTINUE_LOOKUP, UNKNOWN }
internal enum class PrivateDnsState { ACTIVE_NAMED, ACTIVE_AUTOMATIC, INACTIVE, UNAVAILABLE }

internal data class ObservedNetwork<T>(val network: T, val transport: PhysicalTransport?, val vpn: Boolean?)

internal data class ObservedConnections<T>(
    val physical: ObservedNetwork<T>?,
    val connection: ConnectionObservation,
    val vpn: VpnObservation,
)

internal fun <T> selectDiagnosticNetwork(default: T?, visible: List<ObservedNetwork<T>>): ObservedConnections<T> {
    val physical = visible.filter { it.transport != null && it.vpn == false }
    val appDefault = physical.firstOrNull { it.network == default }
    val selected = appDefault ?: physical.singleOrNull()
    val incomplete = visible.any { it.vpn == null } || default != null && visible.none { it.network == default }
    val connection = when {
        appDefault != null -> ConnectionObservation.DEFAULT_PHYSICAL
        selected != null -> ConnectionObservation.VISIBLE_PHYSICAL
        physical.size > 1 -> ConnectionObservation.MULTIPLE
        incomplete -> ConnectionObservation.UNKNOWN
        else -> ConnectionObservation.DISCONNECTED
    }
    val vpn = when {
        visible.any { it.vpn == true } -> VpnObservation.DETECTED
        incomplete -> VpnObservation.UNKNOWN
        else -> VpnObservation.NOT_DETECTED
    }
    return ObservedConnections(selected, connection, vpn)
}

internal data class LocalAddress(val address: InetAddress, val prefixLength: Int, val platformScope: AddressScope) {
    val family get() = address.family
    val scope get() = when {
        address.isLinkLocalAddress -> AddressScope.LINK_LOCAL
        family == 6 && (address.address[0].toInt() and 0xfe) == 0xfc -> AddressScope.UNIQUE_LOCAL
        else -> platformScope
    }
    val literal get() = address.hostAddress.orEmpty()
}

internal data class LocalRoute(
    val destination: String,
    val gateway: String?,
    val interfaceName: String?,
    val isDefault: Boolean,
    val kind: RouteKind?,
)

internal data class LocalPrivateDns(val active: Boolean?, val serverName: String? = null) {
    val state get() = when (active) {
        true -> if (serverName == null) PrivateDnsState.ACTIVE_AUTOMATIC else PrivateDnsState.ACTIVE_NAMED
        false -> PrivateDnsState.INACTIVE
        null -> PrivateDnsState.UNAVAILABLE
    }
}

internal data class LocalLinkDetails(
    val interfaceName: String?,
    val addresses: List<LocalAddress>,
    val configuredDns: List<String>,
    val privateDns: LocalPrivateDns,
    val routes: List<LocalRoute>,
) {
    fun addresses(family: Int) = addresses.filter { it.family == family }
}

internal fun List<LocalAddress>.representativeAddress(): LocalAddress? = minByOrNull { it.scope.ordinal }

internal data class LocalNetworkDiagnostics(
    val connection: ConnectionObservation,
    val transport: PhysicalTransport?,
    val vpn: VpnObservation,
    val link: LocalLinkDetails?,
) {
    companion object {
        val Unavailable = LocalNetworkDiagnostics(ConnectionObservation.UNAVAILABLE, null, VpnObservation.UNAVAILABLE, null)
    }
}
