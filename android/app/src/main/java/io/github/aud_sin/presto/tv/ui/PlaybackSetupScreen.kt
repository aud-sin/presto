package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.layout.size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsCatalogueStatus
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.playback.PlaybackDnsValidity
import io.github.aud_sin.presto.tv.playback.PreparingPlaybackPlayer
import io.github.aud_sin.presto.tv.playback.FormalPlayRejection
import io.github.aud_sin.presto.tv.playback.accepted
import io.github.aud_sin.presto.tv.playback.SetupMaterialWork
import io.github.aud_sin.presto.tv.playback.OfficialAppleTv
import io.github.aud_sin.presto.tv.playback.setup.AutomaticPlaybackNetwork
import io.github.aud_sin.presto.tv.playback.setup.ExplicitPlaybackNetwork
import io.github.aud_sin.presto.tv.playback.setup.PlaybackNetworkRequest
import io.github.aud_sin.presto.tv.playback.setup.SetupConfiguration
import io.github.aud_sin.presto.tv.playback.setup.SetupDnsServiceOption
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialOutcome
import io.github.aud_sin.presto.tv.playback.setup.SetupNetworkAvailability
import io.github.aud_sin.presto.tv.playback.setup.SetupPlayReadiness

internal enum class PlaybackSetupControl {
    DNS, CURRENT_DNS, NETWORK, ADVANCED_DNS, DONE, TRAILER, RANDOM, CANCEL_SELECTION,
    WATCH_ON_APPLE_TV, PLAY,
}

/** Presentation can be mounted again without admitting a new logical Setup. */
@Composable
internal fun PlaybackSetupScreen(host: PlaybackSetupHost, language: UiLanguage, onExit: () -> Unit) {
    val configuration by host.context.configuration.collectAsState()
    val work by host.context.materialWork.collectAsState()
    val identity = configuration.material?.identity
    val titles by key(host, identity) {
        produceState<PlaybackSetupTitles?>(null) {
            if (identity != null) value = host.lockedTitles(identity)
        }
    }
    val chinese = language == UiLanguage.SIMPLIFIED_CHINESE
    val page = host.page
    val trailerVisit = host.trailerVisit
    val activity = LocalActivity.current
    val appleTv = remember(activity) { activity?.let(OfficialAppleTv::forActivity) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, host) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> host.appleTvHostPaused()
                Lifecycle.Event.ON_RESUME -> host.appleTvHostResumed()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val preparingPlay by host.preparingFormalPlay.collectAsState()
    if (preparingPlay) {
        val shown = host.requestedPreview?.titles ?: titles
        PreparingPlaybackPlayer(shown?.programme?.displayTitle(chinese) ?: identity?.programmeId.orEmpty(),
            shown?.preview?.displayTitle(chinese) ?: identity?.previewId.orEmpty(), host::cancelFormalPreparation)
        return
    }
    val focus = host.focus
    val colours = LocalPrestoColours.current
    val scrollStates = rememberSaveableStateHolder()
    BackHandler {
        if (!host.back()) onExit()
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(
        Brush.linearGradient(listOf(colours.gradientStart, colours.background)),
    ).safeDrawingPadding()) {
        val mobile = LocalMobileCompatibility.current
        val horizontalMargin = if (mobile) 16.dp else (maxWidth * 0.06f).coerceIn(16.dp, 72.dp)
        val wide = maxWidth - horizontalMargin * 2 >= 600.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        Box(Modifier.fillMaxSize().padding(
            horizontal = if (page == PlaybackSetupPage.TRAILER) 0.dp else horizontalMargin,
            vertical = if (mobile || page == PlaybackSetupPage.TRAILER) 0.dp else (maxHeight * 0.052f).coerceIn(12.dp, 36.dp),
        )) {
            scrollStates.SaveableStateProvider(page.name) {
                CompositionLocalProvider(LocalTvPageFocus provides focus) {
                    when (page) {
                        PlaybackSetupPage.SETUP -> SetupOverview(host, configuration, work, titles, chinese)
                        PlaybackSetupPage.DNS -> DnsServicePage(host, configuration, chinese)
                        PlaybackSetupPage.NETWORK -> NetworkConnectionPage(host, configuration)
                        PlaybackSetupPage.ADVANCED_DNS -> AdvancedDnsPage(host, configuration, chinese, wide)
                        PlaybackSetupPage.PROGRAMME -> host.programmeVisit?.let {
                            ProgrammeSelection(host, it, identity?.programmeId, chinese)
                        }
                        PlaybackSetupPage.TRAILER -> trailerVisit?.let {
                            TrailerSelection(host, it, identity, chinese, appleTv)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupOverview(
    host: PlaybackSetupHost,
    configuration: SetupConfiguration,
    work: SetupMaterialWork,
    titles: PlaybackSetupTitles?,
    chinese: Boolean,
) {
    val requested = host.requestedPreview
    val shown = requested?.titles ?: titles
    val identity = requested?.identity ?: configuration.material?.identity
    val programme = shown?.programme?.displayTitle(chinese) ?: identity?.programmeId
    val preview = shown?.preview?.displayTitle(chinese) ?: identity?.previewId
    val preparing = work is SetupMaterialWork.Preparing
    val readiness = configuration.nativePlayReadiness
    val failure = (work as? SetupMaterialWork.Finished)?.outcome?.takeIf { !it.accepted }
    val materialUnavailable = readiness == SetupPlayReadiness.MATERIAL_INVALID ||
        readiness == SetupPlayReadiness.MATERIAL_UNVERIFIABLE || readiness == SetupPlayReadiness.MATERIAL_REVALIDATION_REQUIRED
    val retry = !preparing && (failure != null || materialUnavailable || host.playRejection == FormalPlayRejection.MATERIAL_NOT_CURRENT)
    val canPlay = !preparing && readiness == SetupPlayReadiness.READY &&
        requested?.receivedBy(configuration) != false
    val available = listOf(PlaybackSetupControl.TRAILER, PlaybackSetupControl.DNS) +
        listOf(PlaybackSetupControl.PLAY).filter { canPlay || retry }
    RestorePlaybackFocus(host.focus, PlaybackSetupControl.TRAILER, available)
    val mobile = LocalMobileCompatibility.current
    SetupColumns(centreControls = true, controlsScroll = rememberScrollState(), identityFraction = 0.35f, identity = {
        Column(verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            PageTitle(R.string.playback_setup)
            if (!mobile && programme != null) {
                Column(
                    Modifier.fillMaxWidth().background(LocalPrestoColours.current.surface, TvTokens.cardShape)
                        .padding(TvTokens.gutter),
                ) {
                    Text(programme, style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }) {
        val trailer = stringResource(R.string.playback_trailer)
        val value = preview ?: stringResource(R.string.playback_unresolved)
        if (mobile) {
            PrestoSettingsRow(programme ?: stringResource(R.string.phone_choose), null, PlaybackSetupControl.TRAILER,
                modifier = Modifier.materialSelectionActivation(host), description = "$trailer · $value",
                phoneIcon = R.drawable.ic_test_material, onClick = host::openProgrammes)
        } else {
            PrestoSettingsRow(trailer, value, PlaybackSetupControl.TRAILER,
                modifier = Modifier.materialSelectionActivation(host), onClick = host::openProgrammes)
        }
        PrestoSettingsRow(stringResource(R.string.playback_dns_service), dnsRequestLabel(configuration, chinese),
            PlaybackSetupControl.DNS, phoneIcon = R.drawable.ic_dns, onClick = host::openDns)
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PrestoButton(onClick = { if (retry) host.retryPreview(titles) else host.play(configuration) },
                modifier = Modifier.fillMaxWidth(), focusId = PlaybackSetupControl.PLAY, enabled = canPlay || retry) {
                if (mobile && !retry) TvIcon(R.drawable.ic_phone_play, Modifier.size(24.dp))
                Text(stringResource(if (retry) R.string.playback_session_try_again else R.string.playback_play))
            }
            val note = when {
                preparing -> null
                failure != null -> materialWorkLabel(SetupMaterialWork.Finished(failure))
                materialUnavailable -> R.string.playback_setup_material_not_ready
                host.playRejection != null -> host.playRejection?.let(::formalPlayRejectionLabel)
                readiness == SetupPlayReadiness.MATERIAL_UNRESOLVED -> R.string.playback_play_needs_material
                readiness == SetupPlayReadiness.VPN_BLOCKED -> R.string.playback_play_vpn_blocked
                readiness == SetupPlayReadiness.NETWORK_UNAVAILABLE -> R.string.playback_play_network_unavailable
                readiness == SetupPlayReadiness.NETWORK_AMBIGUOUS -> R.string.playback_network_ambiguous
                readiness == SetupPlayReadiness.NETWORK_UNVERIFIABLE -> R.string.playback_network_pending
                readiness == SetupPlayReadiness.DNS_UNVERIFIABLE -> R.string.playback_dns_pending
                readiness == SetupPlayReadiness.DNS_INCOMPATIBLE -> R.string.playback_dns_policy_incompatible
                else -> null
            }
            note?.let { PlaybackNote(stringResource(it)) }
        }
    }
}

@Composable
private fun DnsServicePage(host: PlaybackSetupHost, configuration: SetupConfiguration, chinese: Boolean) {
    val selected = configuration.networkRequest.dns
    val confirmed = selected as? ResolverProfile
    val serviceFocus = configuration.dnsServices.filter {
        it.id == confirmed?.resolver || it.defaultProfile?.validity == PlaybackDnsValidity.POLICY_COMPATIBLE
    }.map { OrdinaryDnsFocus(it.id) }
    val preferred = confirmed?.let { OrdinaryDnsFocus(it.resolver) } ?: PlaybackSetupControl.CURRENT_DNS
    RestorePlaybackFocus(host.focus, preferred, serviceFocus + listOf(
        PlaybackSetupControl.CURRENT_DNS, PlaybackSetupControl.NETWORK, PlaybackSetupControl.ADVANCED_DNS,
        PlaybackSetupControl.DONE,
    ))
    SetupColumns(child = true, controlsScroll = rememberScrollState(), identity = {
        PageTitle(R.string.playback_dns_service)
        PlaybackNote(dnsRequestLabel(configuration, chinese))
        if (configuration.dnsValidity != PlaybackDnsValidity.POLICY_COMPATIBLE) {
            PlaybackNote(dnsValidityLabel(configuration.dnsValidity))
        }
    }) {
        PrestoOption(stringResource(R.string.current_network_dns), selected == CurrentNetworkDns, host::confirmCurrentNetworkDns,
            modifier = Modifier.trackTvFocus(PlaybackSetupControl.CURRENT_DNS),
            description = stringResource(R.string.playback_current_dns_description))
        PrestoSettingsRow(stringResource(R.string.playback_network_connection),
            networkRequestName(configuration.networkRequest.network), PlaybackSetupControl.NETWORK, onClick = host::openNetwork)
        PrestoSettingsRow(stringResource(R.string.playback_advanced_dns), null, PlaybackSetupControl.ADVANCED_DNS,
            onClick = host::openAdvancedDns)
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            configuration.dnsServices.forEach { service ->
                val id = OrdinaryDnsFocus(service.id)
                val isConfirmed = service.id == confirmed?.resolver
                val enabled = id in serviceFocus
                key(id) {
                    PrestoOption(service.label(chinese), isConfirmed,
                        onClick = { host.confirmOrdinaryDns(service.id) },
                        description = ordinaryDnsDescription(service, confirmed?.takeIf { isConfirmed }, configuration.dnsValidity),
                        modifier = Modifier.trackTvFocus(id, enabled = enabled),
                        enabled = enabled, minHeight = TvTokens.denseRowHeight)
                }
            }
        }
        PlaybackDone(host)
    }
}

private data class OrdinaryDnsFocus(val service: String)

@Composable
private fun ordinaryDnsDescription(
    service: SetupDnsServiceOption,
    confirmed: ResolverProfile?,
    validity: PlaybackDnsValidity,
): String {
    if (confirmed != null) {
        val name = dnsProfileName(confirmed.protocol, confirmed.family)
        return if (validity == PlaybackDnsValidity.POLICY_COMPATIBLE) name
        else stringResource(R.string.playback_dns_request, name, dnsValidityLabel(validity))
    }
    service.legacyLabel()?.let { return it }
    val profile = service.defaultProfile ?: return stringResource(R.string.playback_no_default_profile)
    val name = dnsProfileName(profile.protocol, profile.family)
    return if (profile.validity == PlaybackDnsValidity.POLICY_COMPATIBLE) name
    else stringResource(R.string.playback_dns_request, name, dnsValidityLabel(profile.validity))
}

@Composable
private fun NetworkConnectionPage(host: PlaybackSetupHost, configuration: SetupConfiguration) {
    val selection = configuration.networkRequest.network
    val focusable = listOf(AutomaticPlaybackNetwork) + configuration.networkOptions.mapNotNull { it.target } +
        PlaybackSetupControl.DONE
    val explicitOption = configuration.networkOptions.firstOrNull { it.target === selection }
    RestorePlaybackFocus(host.focus, explicitOption?.target ?: AutomaticPlaybackNetwork, focusable)
    SetupColumns(child = true, controlsScroll = rememberScrollState(), identity = {
        PageTitle(R.string.playback_network_connection)
        PlaybackNote(networkRequestName(selection))
        if (configuration.networkAvailability != SetupNetworkAvailability.AVAILABLE) {
            PlaybackNote(networkAvailabilityLabel(configuration.networkAvailability))
        }
    }) {
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            PrestoOption(stringResource(R.string.bench_automatic), selection == AutomaticPlaybackNetwork,
                onClick = { host.confirmNetwork(AutomaticPlaybackNetwork) },
                description = stringResource(R.string.bench_network_automatic),
                modifier = Modifier.trackTvFocus(AutomaticPlaybackNetwork))
            if (selection is ExplicitPlaybackNetwork && explicitOption == null) {
                PrestoOption(networkRequestName(selection), true, onClick = {}, enabled = false,
                    description = networkAvailabilityLabel(configuration.networkAvailability))
            }
            configuration.networkOptions.forEach { option ->
                val target = option.target
                key(target ?: option.transport) {
                    PrestoOption(transportName(option.transport), target != null && target === selection,
                        onClick = { if (target != null) host.confirmNetwork(target) },
                        description = if (option.availability == SetupNetworkAvailability.AVAILABLE) null
                            else networkAvailabilityLabel(option.availability),
                        modifier = Modifier.trackTvFocus(target), enabled = target != null)
                }
            }
        }
        PlaybackDone(host)
    }
}

@Composable
internal fun RestorePlaybackFocus(focus: TvPageFocus, preferred: Any, available: List<Any>? = null) {
    if (LocalMobileCompatibility.current) return
    LaunchedEffect(focus) {
        withFrameNanos { }
        focus.restore(preferred)
    }
    LaunchedEffect(available) {
        if (available != null && focus.previousId != null && focus.previousId !in available) {
            withFrameNanos { }
            focus.restore(preferred)
        }
    }
}

@Composable
internal fun PlaybackDone(host: PlaybackSetupHost, modifier: Modifier = Modifier) {
    if (LocalMobilePageBack.current) return
    PrestoButton(onClick = { host.back() }, modifier = modifier, focusId = PlaybackSetupControl.DONE) {
        Text(stringResource(R.string.bench_done))
    }
}

@Composable
internal fun PlaybackNote(text: String) {
    Text(text, color = LocalPrestoColours.current.secondaryText, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun SetupDnsServiceOption.label(chinese: Boolean) = simplifiedChineseName?.takeIf { chinese } ?: name

@Composable
internal fun SetupDnsServiceOption.legacyLabel(): String? =
    if (status == DnsCatalogueStatus.LEGACY) stringResource(R.string.playback_legacy_service) else null

@Composable
internal fun dnsRequestLabel(configuration: SetupConfiguration, chinese: Boolean): String =
    when (val request = configuration.networkRequest.dns) {
        CurrentNetworkDns -> stringResource(R.string.current_network_dns)
        is ResolverProfile -> stringResource(R.string.playback_dns_request,
            request.simplifiedChineseName?.takeIf { chinese } ?: request.name, dnsProfileName(request.protocol, request.family))
    }

@Composable
internal fun dnsProfileName(protocol: DnsProtocol, family: Int) = stringResource(R.string.playback_dns_profile_name,
    when (protocol) {
        DnsProtocol.UDP -> "UDP"
        DnsProtocol.TCP -> "TCP"
        DnsProtocol.DOH -> "DoH"
        DnsProtocol.DOT -> "DoT"
    }, family)

@Composable
internal fun dnsValidityLabel(validity: PlaybackDnsValidity) = stringResource(when (validity) {
    PlaybackDnsValidity.PENDING -> R.string.playback_dns_pending
    PlaybackDnsValidity.POLICY_COMPATIBLE -> R.string.playback_dns_policy_compatible
    PlaybackDnsValidity.INCOMPATIBLE -> R.string.playback_dns_policy_incompatible
})

@Composable
private fun networkRequestName(request: PlaybackNetworkRequest) = when (request) {
    AutomaticPlaybackNetwork -> stringResource(R.string.bench_automatic)
    is ExplicitPlaybackNetwork -> transportName(request.transport)
}

@Composable
private fun transportName(transport: String) = when (transport) {
    "Wi-Fi" -> stringResource(R.string.bench_wifi)
    "Ethernet" -> stringResource(R.string.bench_ethernet)
    else -> transport
}

@Composable
private fun networkAvailabilityLabel(availability: SetupNetworkAvailability) = stringResource(when (availability) {
    SetupNetworkAvailability.PENDING -> R.string.playback_network_pending
    SetupNetworkAvailability.AVAILABLE -> R.string.playback_network_available
    SetupNetworkAvailability.UNAVAILABLE -> R.string.bench_unavailable
    SetupNetworkAvailability.AMBIGUOUS -> R.string.playback_network_ambiguous
    SetupNetworkAvailability.VPN_BLOCKED -> R.string.bench_vpn
})

private fun materialWorkLabel(work: SetupMaterialWork): Int? = when (work) {
    SetupMaterialWork.Idle -> null
    is SetupMaterialWork.Preparing -> R.string.playback_material_preparing
    is SetupMaterialWork.Finished -> when (work.outcome) {
        SetupMaterialOutcome.COMMITTED, SetupMaterialOutcome.REUSED -> null
        SetupMaterialOutcome.DEADLINE -> R.string.playback_material_deadline
        SetupMaterialOutcome.CANCELLED -> R.string.playback_material_cancelled
        SetupMaterialOutcome.INSUFFICIENT -> R.string.playback_material_evidence_insufficient
        SetupMaterialOutcome.BLOCKING_DECLARATION -> R.string.playback_material_blocked
        SetupMaterialOutcome.RATE_LIMITED -> R.string.playback_material_try_later
        else -> R.string.playback_material_failed
    }
}
