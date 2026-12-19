package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.ResolverProfile

internal fun BenchmarkConfiguration.selectedDnsServices(catalogues: Catalogues?): List<DnsSelection> =
    if (catalogues == null) listOf(CurrentNetworkDns).filter { it.id in dns }
    else resolveDns(catalogues).distinctBy { (it as? ResolverProfile)?.resolver ?: it.id }

@Composable
internal fun BenchmarkDnsSetup(
    configuration: BenchmarkConfiguration,
    catalogues: Catalogues?,
    update: (BenchmarkConfiguration) -> Unit,
    openProfiles: () -> Unit,
) {
    val count = configuration.selectedDnsServices(catalogues).size
    SetupColumns(identity = { wide ->
        SetupIdentity(R.drawable.ic_dns, R.string.bench_dns_picker, stringResource(R.string.bench_dns_description, count), wide)
    }) {
        BenchmarkChoice(
            stringResource(R.string.current_network_dns), CurrentNetworkDns.id in configuration.dns,
            { update(configuration.toggleDns(CurrentNetworkDns.id)) }, multi = true, focusId = CurrentNetworkDns.id,
            description = stringResource(R.string.bench_system_dns_description),
            minHeight = TvTokens.descriptiveChoiceHeight,
        )
        DnsDivider()
        for ((resolver, profiles) in catalogues?.activeProfiles.orEmpty()) {
            val selected = profiles.any { it.id in configuration.dns }
            val available = selected || profiles.defaultProfile() != null
            BenchmarkChoice(
                dnsServiceName(resolver.name, resolver.simplifiedChineseName), selected,
                { update(configuration.toggleService(profiles)) },
                enabled = available, multi = true, focusId = resolver.id,
                description = if (available) null else stringResource(R.string.bench_no_udp4),
            )
        }
        if (catalogues != null) {
            val pending = configuration.unresolvedDns(catalogues)
            if (pending.isNotEmpty()) {
                DnsDivider()
                BenchmarkNote(stringResource(R.string.bench_saved_dns_issue), warning = true)
                for (id in pending) {
                    val legacy = catalogues.profiles.firstOrNull { it.id == id }
                    val label = if (legacy == null) id else
                        "${dnsServiceName(legacy.name, legacy.simplifiedChineseName)} · $id"
                    val status = stringResource(if (legacy == null) R.string.bench_saved_dns_unknown else R.string.bench_saved_dns_legacy)
                    PrestoSettingsRow(stringResource(R.string.bench_remove_saved_dns, label), status, id, showChevron = false) {
                        update(configuration.toggleDns(id))
                    }
                }
            }
        }
        if (catalogues == null) BenchmarkNote(stringResource(R.string.bench_catalogue_missing), warning = true)
        DnsDivider()
        BenchmarkNote(stringResource(R.string.bench_service_explanation))
        PrestoSettingsRow(stringResource(R.string.bench_profiles), null, BenchmarkPageId.PROFILES, onClick = openProfiles)
    }
}

@Composable
private fun DnsDivider() {
    Spacer(
        Modifier.padding(vertical = 3.dp).fillMaxWidth().height(1.dp)
            .background(LocalPrestoColours.current.secondaryText.copy(alpha = 0.35f)),
    )
}

@Composable
internal fun AdvancedDnsSetup(
    configuration: BenchmarkConfiguration,
    catalogues: Catalogues?,
    update: (BenchmarkConfiguration) -> Unit,
) {
    val providers = catalogues?.activeProfiles.orEmpty()
    val selectedCount = providers.values.sumOf { profiles -> profiles.count { it.id in configuration.dns } }
    var providerId by rememberSaveable { mutableStateOf(providers.keys.firstOrNull()?.id) }
    val provider = providers.keys.firstOrNull { it.id == providerId } ?: providers.keys.firstOrNull()
    val providerFocus = remember(providers) { providers.keys.associate { it.id to FocusRequester() } }
    val firstProfile = remember { FocusRequester() }
    var enteringProfiles by remember { mutableStateOf(false) }

    LaunchedEffect(provider, enteringProfiles) {
        if (enteringProfiles) {
            firstProfile.requestFocus()
            enteringProfiles = false
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 650.dp * LocalDensity.current.fontScale.coerceAtLeast(1f) && maxHeight >= 330.dp
        Column(
            Modifier.fillMaxSize().then(if (wide) Modifier else Modifier.verticalScroll(rememberScrollState())),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column {
                PageTitle(R.string.bench_profiles)
                BenchmarkNote(pluralStringResource(R.plurals.bench_profiles_selected, selectedCount, selectedCount))
            }
            if (provider == null) {
                BenchmarkNote(stringResource(R.string.bench_catalogue_missing), warning = true)
            } else {
                val providerPane: @Composable (Modifier) -> Unit = { modifier ->
                    AdvancedDnsPane(
                        stringResource(R.string.bench_dns_provider_list), modifier, wide,
                    ) {
                        for ((item, profiles) in providers) {
                            val selected = profiles.filter { it.id in configuration.dns }
                            val summary = when (selected.size) {
                                0 -> stringResource(R.string.bench_profiles_none)
                                1 -> compactProfileLabel(selected.single())
                                else -> pluralStringResource(R.plurals.bench_profiles_count, selected.size, selected.size)
                            }
                            val context = stringResource(R.string.bench_profiles_viewing)
                            PrestoSettingsRow(
                                dnsServiceName(item.name, item.simplifiedChineseName), summary, item.id,
                                showChevron = false, highlighted = item == provider,
                                modifier = Modifier.focusRequester(providerFocus.getValue(item.id))
                                    .then(if (wide) {
                                        Modifier.onDirection(Key.DirectionRight) {
                                            if (profiles.isNotEmpty()) {
                                                providerId = item.id
                                                enteringProfiles = true
                                            }
                                        }
                                    } else Modifier)
                                    .semantics { if (item == provider) stateDescription = context },
                                minHeight = TvTokens.denseRowHeight,
                            ) { providerId = item.id }
                        }
                    }
                }
                val profilePane: @Composable (Modifier) -> Unit = { modifier ->
                    val profiles = providers.getValue(provider)
                    key(provider.id) {
                        AdvancedDnsPane(
                            dnsServiceName(provider.name, provider.simplifiedChineseName), (if (wide) modifier.onDirection(Key.DirectionLeft) {
                                providerFocus.getValue(provider.id).requestFocus()
                            } else modifier), wide,
                        ) {
                            for ((index, profile) in profiles.withIndex()) {
                                BenchmarkChoice(
                                    compactProfileLabel(profile), profile.id in configuration.dns,
                                    { update(configuration.toggleDns(profile.id)) },
                                    multi = true, focusId = profile.id, description = profileEndpoint(profile),
                                    modifier = if (index == 0) Modifier.focusRequester(firstProfile)
                                        .then(if (wide) Modifier else Modifier.onDirection(Key.DirectionUp) {
                                            providerFocus.getValue(provider.id).requestFocus()
                                        }) else Modifier,
                                    minHeight = 56.dp,
                                )
                            }
                        }
                    }
                }
                if (wide) {
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        providerPane(Modifier.weight(1.08f).fillMaxHeight())
                        profilePane(Modifier.weight(1f).fillMaxHeight())
                    }
                } else {
                    providerPane(Modifier.fillMaxWidth())
                    profilePane(Modifier.fillMaxWidth())
                }
            }
            Text(
                stringResource(R.string.bench_profile_explanation),
                color = LocalPrestoColours.current.secondaryText, style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun AdvancedDnsPane(
    title: String,
    modifier: Modifier,
    scroll: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier.focusProperties {
            onExit = {
                if (scroll && (requestedFocusDirection == FocusDirection.Up || requestedFocusDirection == FocusDirection.Down)) {
                    cancelFocusChange()
                }
            }
        }.focusGroup(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.padding(horizontal = 8.dp)) { BenchmarkHeading(title) }
        val list = if (scroll) Modifier.weight(1f).verticalScroll(rememberScrollState()) else Modifier
        Column(
            list.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

private fun Modifier.onDirection(direction: Key, action: () -> Unit): Modifier = onPreviewKeyEvent { event ->
    if (event.key != direction) return@onPreviewKeyEvent false
    if (event.type == KeyEventType.KeyDown) action()
    true
}

@Composable
private fun compactProfileLabel(profile: ResolverProfile): String = stringResource(
    R.string.bench_compact_profile,
    if (profile.protocol == DnsProtocol.UDP) stringResource(R.string.bench_udp) else protocolLabel(profile.protocol),
    profile.family,
)

@Composable
private fun profileEndpoint(profile: ResolverProfile): String {
    val address = profile.address?.hostAddress
    val host = profile.tlsHostname
    return when {
        host == null -> address.orEmpty()
        address == null -> stringResource(R.string.bench_dynamic_endpoint, host, profile.family)
        else -> stringResource(R.string.bench_menu_value, host, address)
    }
}

@Composable
internal fun dnsServiceName(name: String, chineseName: String?): String =
    if (LocalResources.current.configuration.locales[0].language == "zh") chineseName ?: name else name
