package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.playback.PlaybackDnsValidity
import io.github.aud_sin.presto.tv.playback.setup.SetupConfiguration
import io.github.aud_sin.presto.tv.playback.setup.SetupDnsProfileOption
import io.github.aud_sin.presto.tv.playback.setup.SetupDnsServiceOption
import io.github.aud_sin.presto.tv.tvResultScrolling

private data class ServiceFocus(val id: String)
private data class ProfileFocus(val id: String)
private data object UnavailableProfilesFocus

@Composable
internal fun AdvancedDnsPage(host: PlaybackSetupHost, configuration: SetupConfiguration, chinese: Boolean, wide: Boolean) {
    val focus = host.focus
    val services = configuration.dnsServices
    val confirmed = configuration.networkRequest.dns as? ResolverProfile
    val service = services.firstOrNull { it.id == host.browsedService }
    val qualified = service?.profiles.orEmpty().filter { it.validity == PlaybackDnsValidity.POLICY_COMPATIBLE }
    val unavailable = service?.profiles.orEmpty().filter { it.validity != PlaybackDnsValidity.POLICY_COMPATIBLE }
    val serviceIds = services.map { ServiceFocus(it.id) }
    val profileIds = qualified.map { ProfileFocus(it.id) }
    val done = PlaybackSetupControl.DONE
    val left = service?.let { ServiceFocus(it.id) } ?: serviceIds.firstOrNull()
    val read = UnavailableProfilesFocus.takeIf { unavailable.isNotEmpty() }
    val available = serviceIds + profileIds + listOfNotNull(read, done)
    val preferred = service?.let { ServiceFocus(it.id) } ?: done
    var panesPlaced by remember(focus, wide) { mutableStateOf(false) }
    var restorePending by remember(focus) { mutableStateOf(true) }
    var openProfiles by remember { mutableStateOf<String?>(null) }
    val profileScrollStates = rememberSaveableStateHolder()

    // The entry effect runs after the pane layout and its focus registrations have been applied.
    LaunchedEffect(panesPlaced, available) {
        if (!panesPlaced) return@LaunchedEffect
        val previous = focus.previousId
        if ((restorePending || (previous != null && previous !in available)) &&
            focus.restoreAvailable(preferred, available)
        ) restorePending = false
    }

    LaunchedEffect(openProfiles) {
        val requested = openProfiles ?: return@LaunchedEffect
        withFrameNanos { }
        if (service?.id == requested) {
            val preferred = host.preferredProfile(service)?.let(::ProfileFocus) ?: read
            if (preferred != null) focus.restoreControl(preferred)
        }
        openProfiles = null
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
        PageTitle(R.string.playback_advanced_dns)
        val selectedDns = stringResource(R.string.playback_selected_dns, dnsRequestLabel(configuration, chinese))
        PlaybackNote(if (configuration.dnsValidity == PlaybackDnsValidity.POLICY_COMPATIBLE) selectedDns
            else stringResource(R.string.playback_dns_request, selectedDns, dnsValidityLabel(configuration.dnsValidity)))
        Box(Modifier.weight(1f).onGloballyPositioned { panesPlaced = true }) {
            val servicesPane: @Composable () -> Unit = {
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                        .padding(TvTokens.rowSpacing).selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
                ) {
                    Text(stringResource(R.string.playback_dns_service), style = MaterialTheme.typography.titleMedium)
                    services.forEachIndexed { index, item ->
                        val id = serviceIds[index]
                        val enter = {
                            host.browseService(item.id)
                            openProfiles = item.id
                        }
                        key(id) {
                            PrestoOption(
                                item.label(chinese), confirmed?.resolver == item.id, onClick = enter,
                                modifier = Modifier.onPreviewKeyEvent { event ->
                                    if (event.type != KeyEventType.KeyDown) false
                                    else when (event.key) {
                                        Key.DirectionUp -> moveFocus(focus, serviceIds.getOrNull(index - 1))
                                        Key.DirectionDown -> moveFocus(focus, serviceIds.getOrNull(index + 1) ?: done)
                                        Key.DirectionRight -> {
                                            enter()
                                            true
                                        }
                                        Key.DirectionLeft -> true
                                        else -> false
                                    }
                                }.trackTvFocus(id).onFocusChanged {
                                    if (it.isFocused) host.browseService(item.id)
                                },
                                description = item.legacyLabel(), minHeight = TvTokens.denseRowHeight,
                            )
                        }
                    }
                }
            }
            val profilesPane: @Composable () -> Unit = {
                if (service == null) {
                    PlaybackNote(stringResource(R.string.playback_no_qualified_profiles))
                } else profileScrollStates.SaveableStateProvider(service.id) {
                    DnsProfiles(
                        service, qualified, unavailable, profileIds, confirmed, focus, left, read, chinese,
                        onFocus = { host.recordProfileFocus(service.id, it) },
                        onConfirm = { host.confirmProfile(it) },
                    )
                }
            }
            if (wide) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(TvTokens.gutter)) {
                    Box(Modifier.weight(0.38f)) { servicesPane() }
                    Box(Modifier.weight(0.62f)) { profilesPane() }
                }
            } else {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
                    Box(Modifier.weight(1f)) { servicesPane() }
                    Box(Modifier.weight(1f)) { profilesPane() }
                }
            }
        }
        PlaybackDone(host, Modifier.align(Alignment.End).onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && (event.key == Key.DirectionLeft || event.key == Key.DirectionUp)) {
                moveFocus(focus, left)
            } else false
        })
    }
}

@Composable
private fun DnsProfiles(
    service: SetupDnsServiceOption,
    qualified: List<SetupDnsProfileOption>,
    unavailable: List<SetupDnsProfileOption>,
    profileIds: List<ProfileFocus>,
    confirmed: ResolverProfile?,
    focus: TvPageFocus,
    left: ServiceFocus?,
    read: UnavailableProfilesFocus?,
    chinese: Boolean,
    onFocus: (String) -> Unit,
    onConfirm: (String) -> Unit,
) {
    val done = PlaybackSetupControl.DONE
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(TvTokens.rowSpacing).selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
    ) {
        Text(stringResource(R.string.playback_profiles_for, service.label(chinese)),
            style = MaterialTheme.typography.titleMedium)
        if (qualified.isEmpty()) PlaybackNote(stringResource(R.string.playback_no_qualified_profiles))
        qualified.forEachIndexed { index, profile ->
            val id = profileIds[index]
            key(id) {
                PrestoOption(dnsProfileName(profile.protocol, profile.family), profile.id == confirmed?.id,
                    onClick = { onConfirm(profile.id) },
                    modifier = Modifier.onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) false
                        else when (event.key) {
                            Key.DirectionUp -> moveFocus(focus, profileIds.getOrNull(index - 1))
                            Key.DirectionDown -> moveFocus(focus, profileIds.getOrNull(index + 1) ?: read ?: done)
                            Key.DirectionLeft -> moveFocus(focus, left ?: done)
                            Key.DirectionRight -> true
                            else -> false
                        }
                    }.trackTvFocus(id).onFocusChanged { if (it.isFocused) onFocus(profile.id) },
                    minHeight = TvTokens.denseRowHeight)
            }
        }
        if (read != null) {
            val scroll = rememberScrollState()
            Column(
                Modifier.fillMaxWidth().heightIn(max = 152.dp).onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) false
                    else when (event.key) {
                        Key.DirectionLeft -> moveFocus(focus, left ?: done)
                        Key.DirectionRight -> true
                        Key.DirectionUp -> !scroll.canScrollBackward && moveFocus(focus, profileIds.lastOrNull() ?: left ?: done)
                        Key.DirectionDown -> !scroll.canScrollForward && moveFocus(focus, done)
                        else -> false
                    }
                }.trackTvFocus(read).tvResultScrolling(scroll, focusWhenContentFits = true)
                    .padding(TvTokens.rowSpacing),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                unavailable.forEach { profile ->
                    PrestoOption(dnsProfileName(profile.protocol, profile.family), profile.id == confirmed?.id,
                        onClick = {}, description = dnsValidityLabel(profile.validity), enabled = false,
                        minHeight = TvTokens.denseRowHeight)
                }
            }
        }
    }
}

private fun moveFocus(focus: TvPageFocus, id: Any?): Boolean {
    if (id != null) focus.restoreControl(id)
    return true
}
