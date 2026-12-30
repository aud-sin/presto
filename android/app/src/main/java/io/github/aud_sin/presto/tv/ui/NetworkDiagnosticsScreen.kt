package io.github.aud_sin.presto.tv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.TvResultPanel
import io.github.aud_sin.presto.tv.network.AddressScope
import io.github.aud_sin.presto.tv.network.AndroidNetworks
import io.github.aud_sin.presto.tv.network.ConnectionObservation
import io.github.aud_sin.presto.tv.network.LocalNetworkDiagnostics
import io.github.aud_sin.presto.tv.network.LocalRoute
import io.github.aud_sin.presto.tv.network.PhysicalTransport
import io.github.aud_sin.presto.tv.network.PrivateDnsState
import io.github.aud_sin.presto.tv.network.RouteKind
import io.github.aud_sin.presto.tv.network.VpnObservation
import io.github.aud_sin.presto.tv.network.representativeAddress
import io.github.aud_sin.presto.tv.tvScrollKeys
import kotlinx.coroutines.channels.Channel

internal enum class DiagnosticsPage(val initialFocus: Int) {
    SUMMARY(R.string.diagnostics_details), DETAILS(R.string.bench_back);

    fun backDestination() = if (this == DETAILS) SUMMARY else null
}

@Composable
internal fun NetworkDiagnosticsScreen(
    networks: AndroidNetworks,
    lifecycle: Lifecycle,
    page: DiagnosticsPage,
    navigate: (DiagnosticsPage) -> Unit,
) {
    val changes = remember(networks, lifecycle) { Channel<Unit>(Channel.CONFLATED) }
    var snapshot by remember(networks) { mutableStateOf(networks.localDiagnostics()) }
    var monitoringUnavailable by remember(networks, lifecycle) { mutableStateOf(false) }
    LaunchedEffect(changes) {
        for (ignored in changes) snapshot = networks.localDiagnostics()
    }
    DisposableEffect(changes) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) changes.trySend(Unit)
        }
        lifecycle.addObserver(observer)
        val subscription = try {
            networks.observe(changed = { changes.trySend(Unit) }, includeLocalNetworks = true)
        } catch (_: RuntimeException) {
            monitoringUnavailable = true
            null
        }
        onDispose {
            lifecycle.removeObserver(observer)
            subscription?.close()
            changes.close()
        }
    }

    val back = page.backDestination()
    BackHandler(enabled = back != null) { back?.let(navigate) }
    val states = rememberSaveableStateHolder()
    val detailsFocus = remember { TvPageFocus() }
    val controls = if (page == DiagnosticsPage.SUMMARY) LocalTvPageFocus.current else detailsFocus
    key(page) {
        states.SaveableStateProvider(page.name) {
            BenchmarkPage(null, null, remember { FocusRequester() }, controls, preferredFocus = page.initialFocus) {
                when (page) {
                    DiagnosticsPage.SUMMARY -> DiagnosticsSummary(snapshot, monitoringUnavailable) {
                        detailsFocus.reset()
                        states.removeState(DiagnosticsPage.DETAILS.name)
                        navigate(DiagnosticsPage.DETAILS)
                    }
                    DiagnosticsPage.DETAILS -> {
                        PageTitle(R.string.diagnostics_details)
                        TvResultPanel(Modifier.weight(1f).trackTvFocus(R.string.diagnostics_local_routes), result = Unit) {
                            DiagnosticsEvidence(snapshot, monitoringUnavailable)
                        }
                        if (!LocalMobilePageBack.current) {
                            BenchmarkAction(stringResource(R.string.bench_back), { back?.let(navigate) }, Modifier.fillMaxWidth(),
                                focusId = R.string.bench_back, minHeight = 54.dp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagnosticsSummary(snapshot: LocalNetworkDiagnostics, monitoringUnavailable: Boolean, openDetails: () -> Unit) {
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val wide = maxWidth >= 580.dp * scale && maxHeight >= 430.dp * scale
        val details: @Composable () -> Unit = {
            PrestoSettingsRow(stringResource(R.string.diagnostics_details), null, R.string.diagnostics_details,
                modifier = Modifier.tvScrollKeys(scroll), minHeight = 51.dp, onClick = openDetails)
        }
        if (wide) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                DiagnosticsIdentity(snapshot, monitoringUnavailable, wide = true,
                    modifier = Modifier.weight(0.52f).fillMaxHeight().padding(start = 12.dp, top = 54.dp, bottom = 20.dp))
                Column(Modifier.weight(1f).fillMaxHeight().padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically)) {
                    Column(Modifier.weight(1f, fill = false).verticalScroll(scroll),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        DiagnosticsSummaryFacts(snapshot)
                    }
                    details()
                }
            }
        } else {
            Column(Modifier.fillMaxSize().padding(horizontal = if (LocalMobileCompatibility.current) 0.dp else 8.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    DiagnosticsIdentity(snapshot, monitoringUnavailable, wide = false)
                    DiagnosticsSummaryFacts(snapshot)
                }
                details()
            }
        }
    }
}

@Composable
private fun DiagnosticsIdentity(
    snapshot: LocalNetworkDiagnostics,
    monitoringUnavailable: Boolean,
    wide: Boolean,
    modifier: Modifier = Modifier,
) {
    val colours = LocalPrestoColours.current
    Column(modifier, verticalArrangement = Arrangement.spacedBy(if (wide) 14.dp else 8.dp)) {
        val icon = if (snapshot.transport == PhysicalTransport.WIFI) R.drawable.ic_wifi else R.drawable.ic_diagnostics
        if (LocalMobileCompatibility.current) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                PageTitle(R.string.nav_diagnostics, Modifier.weight(1f))
                TvIcon(icon, Modifier.size(30.dp), tint = colours.accent)
            }
        } else {
            TvIcon(icon, Modifier.size(if (wide) 112.dp else 44.dp), tint = colours.text)
            PageTitle(R.string.nav_diagnostics)
        }
        val connected = snapshot.transport != null
        val status = when {
            snapshot.vpn == VpnObservation.DETECTED -> stringResource(R.string.diagnostics_vpn_detected)
            snapshot.connection == ConnectionObservation.DEFAULT_PHYSICAL ->
                stringResource(R.string.diagnostics_connected, connectionLabel(snapshot))
            else -> connectionLabel(snapshot)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(9.dp).background(
                if (connected && snapshot.vpn != VpnObservation.DETECTED) colours.success else colours.warning, CircleShape,
            ))
            Text(status, style = MaterialTheme.typography.bodyLarge)
        }
        if (wide) Spacer(Modifier.weight(1f))
        SmallResultNote(stringResource(R.string.diagnostics_local_note))
        if (monitoringUnavailable) SmallResultNote(stringResource(R.string.diagnostics_updates_unavailable))
    }
}

@Composable
private fun DiagnosticsSummaryFacts(snapshot: LocalNetworkDiagnostics) {
    val link = snapshot.link
    val unavailable = stringResource(R.string.bench_unavailable)
    DiagnosticFact(R.string.bench_network, connectionLabel(snapshot, includeDefault = true), summary = true)
    for ((family, label) in listOf(4 to R.string.diagnostics_ipv4, 6 to R.string.diagnostics_ipv6)) {
        val addresses = link?.addresses(family)
        val address = addresses?.representativeAddress()
        val caption = if (address != null && address.scope in listOf(AddressScope.LINK_LOCAL, AddressScope.UNIQUE_LOCAL)) {
            stringResource(R.string.diagnostics_address_with_scope, address.literal, stringResource(address.scope.label))
        } else address?.literal
        DiagnosticAddress(label, caption, addresses?.size)
    }
    DiagnosticAddress(R.string.diagnostics_configured_dns, link?.configuredDns?.firstOrNull(), link?.configuredDns?.size)
    DiagnosticFact(R.string.diagnostics_private_dns, link?.privateDns?.let { stringResource(it.state.label) } ?: unavailable,
        summary = true)
    DiagnosticFact(R.string.diagnostics_vpn, stringResource(snapshot.vpn.label), summary = true)
}

@Composable
private fun DiagnosticsEvidence(snapshot: LocalNetworkDiagnostics, monitoringUnavailable: Boolean) {
    val link = snapshot.link
    val unavailable = stringResource(R.string.bench_unavailable)
    val noneReported = stringResource(R.string.diagnostics_none_reported)
    DiagnosticFact(R.string.diagnostics_interface,
        link?.interfaceName ?: stringResource(if (link == null) R.string.bench_unavailable else R.string.bench_unknown))
    DiagnosticFact(R.string.bench_network, connectionLabel(snapshot, includeDefault = true))
    for ((family, label) in listOf(4 to R.string.diagnostics_ipv4, 6 to R.string.diagnostics_ipv6)) {
        val addresses = link?.addresses(family)
        if (addresses.isNullOrEmpty()) {
            DiagnosticFact(label, if (addresses == null) unavailable else noneReported)
        } else for (address in addresses) {
            DiagnosticFact(label, stringResource(R.string.diagnostics_address_with_scope,
                "${address.literal}/${address.prefixLength}", stringResource(address.scope.label)))
        }
    }
    DiagnosticFact(R.string.diagnostics_configured_dns,
        link?.configuredDns?.joinToString("\n")?.ifEmpty { noneReported } ?: unavailable)
    DiagnosticFact(R.string.diagnostics_private_dns, link?.privateDns?.let { stringResource(it.state.label) } ?: unavailable)
    link?.privateDns?.serverName?.let { DiagnosticFact(R.string.diagnostics_private_dns_server, it) }
    DiagnosticFact(R.string.diagnostics_vpn, stringResource(snapshot.vpn.label))
    val routes = link?.routes
    if (routes.isNullOrEmpty()) {
        DiagnosticFact(R.string.diagnostics_local_routes, if (routes == null) unavailable else noneReported)
    } else for (route in routes) {
        DiagnosticFact(if (route.isDefault) R.string.diagnostics_default_route else R.string.diagnostics_local_route, routeValue(route))
    }
    SmallResultNote(stringResource(R.string.diagnostics_reachability_note))
    SmallResultNote(stringResource(R.string.diagnostics_dns_note))
    SmallResultNote(stringResource(R.string.diagnostics_vpn_note))
    if (monitoringUnavailable) SmallResultNote(stringResource(R.string.diagnostics_updates_unavailable))
}

@Composable
private fun DiagnosticFact(label: Int, value: String, summary: Boolean = false, supportingValue: String? = null) {
    val colours = LocalPrestoColours.current
    if (LocalMobileCompatibility.current) {
        val card = if (summary) Modifier.background(colours.surface, TvTokens.rowShape).padding(horizontal = 14.dp)
            else Modifier
        Column(Modifier.fillMaxWidth().then(card).padding(vertical = 12.dp)) {
            MobilePair(
                { Text(stringResource(label), color = if (summary) colours.text else colours.secondaryText,
                    style = MaterialTheme.typography.bodyMedium) },
                {
                    Column {
                        Text(value, style = MaterialTheme.typography.bodyMedium)
                        supportingValue?.let { SmallResultNote(it) }
                    }
                },
            )
        }
        if (!summary) Box(Modifier.fillMaxWidth().height(1.dp).background(colours.secondaryText.copy(alpha = .23f)))
        return
    }
    val surface = if (summary) Modifier.background(colours.control, TvTokens.rowShape).heightIn(min = 50.dp)
    else Modifier
    Row(Modifier.fillMaxWidth().then(surface).padding(horizontal = if (summary) 16.dp else 0.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f), color = if (summary) colours.text else colours.secondaryText,
            style = MaterialTheme.typography.bodyMedium)
        val valueText: @Composable (Modifier) -> Unit = { modifier ->
            Text(value, modifier, textAlign = TextAlign.End, color = if (summary) colours.secondaryText else colours.text,
                style = MaterialTheme.typography.bodyMedium)
        }
        val valueArea = Modifier.weight(if (summary) 1.25f else 1.75f)
        if (supportingValue == null) {
            valueText(valueArea)
        } else {
            Column(valueArea, horizontalAlignment = Alignment.End) {
                valueText(Modifier)
                Text(supportingValue, textAlign = TextAlign.End, color = colours.secondaryText,
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (!summary) Box(Modifier.fillMaxWidth().height(1.dp).background(colours.secondaryText.copy(alpha = 0.23f)))
}

@Composable
private fun DiagnosticAddress(label: Int, address: String?, count: Int?) {
    val value = when {
        count == null -> stringResource(R.string.bench_unavailable)
        address == null -> stringResource(R.string.diagnostics_none_reported)
        else -> address
    }
    val more = if (address != null && count != null && count > 1) {
        stringResource(R.string.diagnostics_more, count - 1)
    } else null
    DiagnosticFact(label, value, summary = true, supportingValue = more)
}

@Composable
private fun connectionLabel(snapshot: LocalNetworkDiagnostics, includeDefault: Boolean = false): String {
    val transport = when (snapshot.transport) {
        PhysicalTransport.WIFI -> stringResource(R.string.bench_wifi)
        PhysicalTransport.ETHERNET -> stringResource(R.string.bench_ethernet)
        null -> null
    }
    return when (snapshot.connection) {
        ConnectionObservation.DEFAULT_PHYSICAL -> if (transport == null) stringResource(R.string.bench_unknown)
            else if (includeDefault) stringResource(R.string.diagnostics_app_default, transport) else transport
        ConnectionObservation.VISIBLE_PHYSICAL -> stringResource(R.string.diagnostics_visible_connection, transport.orEmpty())
        ConnectionObservation.MULTIPLE -> stringResource(R.string.diagnostics_multiple_connections)
        ConnectionObservation.DISCONNECTED -> stringResource(R.string.diagnostics_no_physical)
        ConnectionObservation.UNKNOWN -> stringResource(R.string.bench_unknown)
        ConnectionObservation.UNAVAILABLE -> stringResource(R.string.bench_unavailable)
    }
}

@Composable
private fun routeValue(route: LocalRoute): String {
    val forwarding = when (route.kind) {
        RouteKind.UNREACHABLE -> stringResource(R.string.diagnostics_route_unreachable)
        RouteKind.CONTINUE_LOOKUP -> stringResource(R.string.diagnostics_route_continue)
        RouteKind.UNKNOWN -> stringResource(R.string.diagnostics_route_unknown)
        RouteKind.UNICAST, null -> route.gateway?.let { stringResource(R.string.diagnostics_route_gateway, it) }
            ?: stringResource(R.string.diagnostics_no_gateway)
    }
    return listOfNotNull(route.destination, forwarding,
        route.interfaceName?.let { stringResource(R.string.diagnostics_route_interface, it) }).joinToString("\n")
}

private val VpnObservation.label get() = when (this) {
    VpnObservation.DETECTED -> R.string.diagnostics_vpn_detected_value
    VpnObservation.NOT_DETECTED -> R.string.diagnostics_vpn_not_detected
    VpnObservation.UNKNOWN -> R.string.bench_unknown
    VpnObservation.UNAVAILABLE -> R.string.bench_unavailable
}

private val PrivateDnsState.label get() = when (this) {
    PrivateDnsState.ACTIVE_NAMED -> R.string.diagnostics_private_dns_named
    PrivateDnsState.ACTIVE_AUTOMATIC -> R.string.diagnostics_private_dns_automatic
    PrivateDnsState.INACTIVE -> R.string.diagnostics_private_dns_inactive
    PrivateDnsState.UNAVAILABLE -> R.string.bench_unavailable
}

private val AddressScope.label get() = when (this) {
    AddressScope.GLOBAL -> R.string.diagnostics_scope_global
    AddressScope.UNIQUE_LOCAL -> R.string.diagnostics_scope_unique_local
    AddressScope.SITE_LOCAL -> R.string.diagnostics_scope_site_local
    AddressScope.LINK_LOCAL -> R.string.diagnostics_scope_link_local
    AddressScope.HOST -> R.string.diagnostics_scope_host
    AddressScope.UNKNOWN -> R.string.diagnostics_scope_unknown
}
