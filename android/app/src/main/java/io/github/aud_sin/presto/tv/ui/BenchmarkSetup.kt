package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.network.NetworkSnapshot
import io.github.aud_sin.presto.tv.network.PhysicalNetwork

@Composable
internal fun BenchmarkSetup(
    session: BenchmarkSession,
    catalogues: Catalogues?,
    selected: PhysicalNetwork?,
    blocked: Int?,
    unavailableFamilies: List<Int>,
    notice: Int?,
    open: (BenchmarkPageId) -> Unit,
    start: () -> Unit,
) {
    val plan = session.plan
    val services = session.configuration.selectedDnsServices(catalogues)
    val mobile = LocalMobileCompatibility.current
    SetupColumns(home = true, identity = { wide ->
        if (mobile) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    PageTitle(R.string.nav_benchmark, Modifier.weight(1f))
                    val dark = LocalPrestoColours.current == DarkColours
                    Image(painterResource(if (dark) R.drawable.presto_logo else R.drawable.presto_logo_light),
                        contentDescription = "Presto", modifier = Modifier.size(36.dp))
                }
                BenchmarkNote(stringResource(R.string.phone_description))
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                BenchmarkMark(Modifier.padding(bottom = 9.dp))
                PageTitle(R.string.nav_benchmark)
                BenchmarkNote(stringResource(R.string.bench_description))
            }
            if (!wide) Spacer(Modifier.height(TvTokens.rowSpacing))
            Text(
                stringResource(R.string.bench_public_trailers),
                color = LocalPrestoColours.current.secondaryText,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }) { wide ->
        if (plan != null) PlanSummary(plan)
        SettingsGroup {
            if (plan == null) {
                val summary = when (val service = services.singleOrNull()) {
                    CurrentNetworkDns -> stringResource(R.string.current_network_dns)
                    is ResolverProfile -> dnsServiceName(service.name, service.simplifiedChineseName)
                    null -> stringResource(R.string.bench_dns_count, services.size)
                }
                PrestoSettingsRow(stringResource(R.string.bench_dns), summary, BenchmarkPageId.DNS, phoneIcon = R.drawable.ic_dns) { open(BenchmarkPageId.DNS) }
            }
            PrestoSettingsRow(
                stringResource(R.string.bench_network),
                selected?.let { networkLabel(it) } ?: stringResource(R.string.bench_unavailable),
                BenchmarkPageId.NETWORK, phoneIcon = R.drawable.ic_wifi,
            ) { open(BenchmarkPageId.NETWORK) }
            PrestoSettingsRow(stringResource(R.string.bench_advanced), null, BenchmarkPageId.ADVANCED, phoneIcon = R.drawable.ic_measurement_sliders) { open(BenchmarkPageId.ADVANCED) }
        }
        if (plan == null && services.isEmpty()) {
            BenchmarkNote(stringResource(R.string.bench_need_dns), warning = true)
        }
        if (plan == null && catalogues != null && session.configuration.unresolvedDns(catalogues).isNotEmpty()) {
            BenchmarkNote(stringResource(R.string.bench_saved_dns_issue), warning = true)
        }
        if (plan == null && catalogues?.let(session.configuration::unavailableProgramme) != null) {
            BenchmarkNote(stringResource(R.string.bench_saved_programme_issue), warning = true)
        }
        if (catalogues == null) BenchmarkNote(stringResource(R.string.bench_catalogue_missing), warning = true)
        blocked?.let { BenchmarkNote(stringResource(it), warning = true) }
        for (family in unavailableFamilies) {
            BenchmarkNote(stringResource(R.string.bench_family_unavailable, family), warning = true)
        }
        notice?.takeIf { it != blocked }?.let { BenchmarkNote(stringResource(it), warning = true) }
        if (wide && plan == null && services.isNotEmpty() && catalogues != null && blocked == null &&
            unavailableFamilies.isEmpty() && notice == null
        ) {
            Spacer(Modifier.height(10.dp))
        }
        BenchmarkAction(
            stringResource(if (plan == null) R.string.bench_start else R.string.bench_start_plan),
            start, Modifier.fillMaxWidth(), focusId = R.string.bench_start,
            enabled = blocked == null && catalogues != null && (plan != null || session.configuration.canStart(catalogues)),
        )
        if (mobile) {
            Text(stringResource(R.string.phone_source), Modifier.fillMaxWidth(),
                color = LocalPrestoColours.current.secondaryText, style = MaterialTheme.typography.bodySmall,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}

@Composable
internal fun SetupColumns(
    home: Boolean = false,
    centreControls: Boolean = false,
    child: Boolean = false,
    identityFooter: (@Composable () -> Unit)? = null,
    controlsScroll: ScrollState? = null,
    identityFraction: Float? = null,
    identity: @Composable ColumnScope.(wide: Boolean) -> Unit,
    controls: @Composable ColumnScope.(wide: Boolean) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val phone = LocalMobileCompatibility.current
        val wide = maxWidth >= 600.dp * scale
        if (wide) {
            val identityWeight = identityFraction ?: when {
                home -> 0.35f
                child -> 0.39f
                else -> 0.43f
            }
            val viewportHeight = maxHeight
            Row(
                Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(if (home) 26.dp else 18.dp),
            ) {
                Column(
                    Modifier.weight(identityWeight).fillMaxHeight().verticalScroll(rememberScrollState())
                        .then(if (home && !phone) Modifier.padding(top = minOf(77.dp, viewportHeight * 0.16f), bottom = 36.dp) else Modifier),
                    verticalArrangement = when {
                        home || identityFooter != null -> Arrangement.SpaceBetween
                        child && !centreControls -> Arrangement.Top
                        else -> Arrangement.Center
                    },
                ) {
                    if (identityFooter == null) identity(true)
                    else {
                        Column { identity(true) }
                        Column(Modifier.padding(top = 12.dp, bottom = 16.dp)) { identityFooter() }
                    }
                }
                Column(
                    Modifier.weight(1f - identityWeight).fillMaxHeight().verticalScroll(controlsScroll ?: rememberScrollState())
                        .padding(
                            start = 8.dp, end = if (home) 0.dp else 12.dp,
                            top = when {
                                home && !phone -> minOf(52.dp, viewportHeight * 0.107f)
                                child && !centreControls -> 20.dp
                                else -> 12.dp
                            },
                            bottom = 12.dp,
                        ),
                    verticalArrangement = Arrangement.spacedBy(
                        if (home) 18.dp else TvTokens.rowSpacing,
                        if (centreControls) Alignment.CenterVertically else Alignment.Top,
                    ),
                ) { controls(true) }
            }
        } else {
            Column(
                Modifier.fillMaxSize().verticalScroll(controlsScroll ?: rememberScrollState()).padding(
                    horizontal = if (phone) 0.dp else 12.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(if (phone && home) 22.dp else TvTokens.rowSpacing),
            ) {
                Column { identity(false) }
                identityFooter?.invoke()
                controls(false)
            }
        }
    }
}

@Composable
internal fun SetupIdentity(icon: Int, title: Int, description: String?, wide: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(if (wide) 16.dp else 8.dp)) {
        if (!LocalMobileCompatibility.current) TvIcon(icon, Modifier.size(if (wide) 90.dp else 48.dp))
        PageTitle(title, Modifier.widthIn(max = 300.dp))
        if (description != null) BenchmarkNote(description)
    }
}

@Composable
private fun BenchmarkMark(modifier: Modifier = Modifier) {
    val colours = LocalPrestoColours.current
    Canvas(modifier.size(88.dp, 60.dp)) {
        fun bar(x: Float, tipX: Float, tipY: Float, colour: Color) {
            drawLine(
                colour, Offset(x.dp.toPx(), 51.dp.toPx()), Offset(tipX.dp.toPx(), tipY.dp.toPx()),
                strokeWidth = 11.dp.toPx(), cap = StrokeCap.Round,
            )
        }
        bar(8f, 9.6f, 45f, colours.text)
        bar(28f, 32f, 34f, colours.text)
        bar(48f, 55f, 22f, colours.text)
        bar(68f, 78f, 9f, colours.accent)
    }
}

@Composable
internal fun BenchmarkNetworkSetup(
    snapshot: NetworkSnapshot,
    selected: PhysicalNetwork?,
    automatic: Boolean,
    problem: Int?,
    select: (PhysicalNetwork?) -> Unit,
) {
    SetupColumns(centreControls = true, identity = { wide ->
        SetupIdentity(R.drawable.ic_wifi, R.string.bench_network, stringResource(R.string.bench_network_description), wide)
    }) {
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            val duplicateTransports = snapshot.physical.groupingBy { it.transport }.eachCount()
            for (network in snapshot.physical) {
                val label = networkLabel(network)
                val handle = network.network.networkHandle
                val unique = if (duplicateTransports.getValue(network.transport) > 1) {
                    stringResource(R.string.bench_network_number, label, handle.toString())
                } else label
                key(handle) {
                    BenchmarkChoice(
                        unique, !automatic && network == selected, { select(network) }, focusId = handle,
                        description = if (network.isDefault) stringResource(R.string.bench_network_default) else null,
                        minHeight = TvTokens.descriptiveChoiceHeight,
                    )
                }
            }
            BenchmarkChoice(
                stringResource(R.string.bench_automatic), automatic, { select(null) },
                focusId = R.string.bench_automatic, description = stringResource(R.string.bench_network_automatic),
                minHeight = TvTokens.descriptiveChoiceHeight,
            )
        }
        problem?.let { BenchmarkNote(stringResource(it), warning = true) }
    }
}

@Composable
private fun networkLabel(network: PhysicalNetwork) =
    stringResource(if (network.transport == PhysicalPreference.WIFI.transport) R.string.bench_wifi else R.string.bench_ethernet)

@Composable
internal fun DevelopmentEntry(
    content: @Composable ((Boolean) -> Unit) -> Unit,
    back: () -> Unit,
    onBusy: (Boolean) -> Unit,
) {
    val shellBack = LocalMobilePageBack.current
    val exitFocus = remember { FocusRequester() }
    var waiting by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().onGloballyPositioned {
        if (!shellBack && waiting) {
            waiting = false
            exitFocus.requestFocus()
        }
    }, verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
        if (!shellBack) {
            BenchmarkAction(stringResource(R.string.bench_back), back, Modifier.focusRequester(exitFocus), enabled = !busy)
        }
        content {
            busy = it
            onBusy(it)
        }
    }
}
