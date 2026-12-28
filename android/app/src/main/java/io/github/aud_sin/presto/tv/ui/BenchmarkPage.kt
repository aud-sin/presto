package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.ResolverProfile

@Composable
internal fun BenchmarkPage(
    title: Int?,
    fallback: FocusRequester?,
    pageFocus: FocusRequester,
    controls: TvPageFocus?,
    preferredFocus: Any? = null,
    restoreOnEntry: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val mobile = LocalMobileCompatibility.current
    var waiting by remember { mutableStateOf(true) }
    Column(
        Modifier.fillMaxSize().focusRequester(pageFocus)
            .focusProperties { onExit = { pageFocus.saveFocusedChild() } }.focusGroup()
            .onGloballyPositioned {
                if (!mobile && waiting && restoreOnEntry) {
                    waiting = false
                    val restored = controls?.restorePrevious() == true || pageFocus.restoreFocusedChild()
                    if (!restored && controls?.restore(preferredFocus) != true) fallback?.requestFocus()
                }
            }
            .then(if (title == null) Modifier else Modifier.verticalScroll(rememberScrollState()).padding(8.dp)),
        verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
    ) {
        if (title != null) PageTitle(title)
        CompositionLocalProvider(LocalTvPageFocus provides controls) { content() }
    }
}

@Composable
internal fun BenchmarkHeading(label: String) {
    Text(label, modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
}

@Composable
internal fun BenchmarkNote(label: String, warning: Boolean = false) {
    val colours = LocalPrestoColours.current
    Text(label, color = if (warning) colours.warning else colours.secondaryText,
        style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun BenchmarkAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    focusId: Any? = null,
    minHeight: Dp = TvTokens.rowHeight,
    destructive: Boolean = false,
) {
    PrestoButton(onClick, modifier, enabled, focusId, minHeight, destructive) { Text(label) }
}

@Composable
internal fun BenchmarkChoice(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
    multi: Boolean = false,
    focusId: Any? = null,
    description: String? = null,
    modifier: Modifier = Modifier,
    minHeight: Dp = TvTokens.rowHeight,
) {
    PrestoOption(
        label, selected, onClick, modifier.trackTvFocus(focusId, enabled), description, enabled,
        role = if (multi) Role.Checkbox else Role.RadioButton,
        minHeight = minHeight,
    )
}

@Composable
internal fun BenchmarkConfirm(
    title: Int,
    message: Int,
    accept: Int,
    dismiss: () -> Unit,
    onConfirm: () -> Unit,
    dismissLabel: Int = R.string.bench_back,
    destructive: Boolean = false,
    messageArgument: String? = null,
    preferHorizontalActions: Boolean = false,
) {
    val focus = remember { FocusRequester() }
    val mobile = LocalMobileCompatibility.current
    var waiting by remember { mutableStateOf(true) }
    Dialog(onDismissRequest = dismiss) {
        Box(
            Modifier.widthIn(max = 560.dp).background(LocalPrestoColours.current.surface, TvTokens.dialogueShape),
        ) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(TvTokens.gutter)
                    .onGloballyPositioned {
                        if (!mobile && waiting) {
                            waiting = false
                            focus.requestFocus()
                        }
                    },
                verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
            ) {
                BenchmarkHeading(stringResource(title))
                Text(if (messageArgument == null) stringResource(message) else stringResource(message, messageArgument))
                if (destructive) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
                        BenchmarkAction(stringResource(dismissLabel), dismiss, Modifier.weight(1f).focusRequester(focus))
                        BenchmarkAction(stringResource(accept), onConfirm, Modifier.weight(1f), destructive = true)
                    }
                } else if (preferHorizontalActions) {
                    AdaptiveConfirmActions(stringResource(dismissLabel), stringResource(accept), dismiss, onConfirm, focus)
                } else {
                    BenchmarkAction(stringResource(dismissLabel), dismiss, Modifier.focusRequester(focus))
                    BenchmarkAction(stringResource(accept), onConfirm)
                }
            }
        }
    }
}

@Composable
internal fun AdaptiveConfirmActions(
    dismissLabel: String,
    acceptLabel: String,
    dismiss: () -> Unit,
    confirm: () -> Unit,
    dismissFocus: FocusRequester,
) {
    val acceptFocus = remember { FocusRequester() }
    val textMeasurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelLarge
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val labelWidth = (maxWidth - TvTokens.rowSpacing) / 2 - TvTokens.gutter * 2
        val availablePixels = with(LocalDensity.current) { labelWidth.toPx() }
        val fits = listOf(dismissLabel, acceptLabel).all {
            textMeasurer.measure(it, style = style, maxLines = 1, softWrap = false).size.width <= availablePixels
        }
        if (fits) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                horizontalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
                BenchmarkAction(dismissLabel, dismiss, Modifier.weight(1f).fillMaxHeight()
                    .focusRequester(dismissFocus).focusProperties { right = acceptFocus })
                BenchmarkAction(acceptLabel, confirm, Modifier.weight(1f).fillMaxHeight()
                    .focusRequester(acceptFocus).focusProperties { left = dismissFocus })
            }
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
                BenchmarkAction(dismissLabel, dismiss, Modifier.fillMaxWidth().focusRequester(dismissFocus))
                BenchmarkAction(acceptLabel, confirm, Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
internal fun benchmarkNumbers(): BenchmarkNumbers {
    val locale = LocalResources.current.configuration.locales[0]
    return remember(locale) { BenchmarkNumbers(locale) }
}

@Composable
internal fun profileLabel(profile: DnsSelection?, fallback: String): String = when (profile) {
    CurrentNetworkDns -> stringResource(R.string.current_network_dns)
    is ResolverProfile -> stringResource(R.string.bench_profile,
        dnsServiceName(profile.name, profile.simplifiedChineseName), protocolLabel(profile.protocol), profile.family)
    null -> fallback
}

@Composable
internal fun runningProfileLabel(profile: DnsSelection?, fallback: String): String = when (profile) {
    CurrentNetworkDns -> stringResource(R.string.current_network_dns)
    is ResolverProfile -> stringResource(R.string.bench_running_profile,
        dnsServiceName(profile.name, profile.simplifiedChineseName),
        if (profile.protocol == DnsProtocol.UDP) stringResource(R.string.bench_udp) else protocolLabel(profile.protocol),
        profile.family)
    null -> fallback
}

@Composable
internal fun profileSuffixLabel(profile: DnsSelection?, fallback: String): String = when (profile) {
    is ResolverProfile -> stringResource(R.string.bench_profile_suffix, protocolLabel(profile.protocol), profile.family)
    else -> profileLabel(profile, fallback)
}

@Composable
internal fun protocolLabel(protocol: DnsProtocol, observed: Boolean = false): String = stringResource(when (protocol) {
    DnsProtocol.UDP -> if (observed) R.string.bench_udp else R.string.bench_udp_fallback
    DnsProtocol.TCP -> R.string.bench_tcp
    DnsProtocol.DOH -> R.string.bench_doh
    DnsProtocol.DOT -> R.string.bench_dot
})
