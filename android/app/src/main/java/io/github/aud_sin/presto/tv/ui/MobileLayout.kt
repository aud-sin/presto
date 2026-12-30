package io.github.aud_sin.presto.tv.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R

// The shell owns the visible exit on mobile child pages. Dialogues retain their own actions.
internal val LocalMobilePageBack = staticCompositionLocalOf { false }

internal const val MobilePosterGap = 10

internal fun mobilePosterColumns(widthDp: Float): Int =
    ((widthDp + MobilePosterGap) / (96 + MobilePosterGap)).toInt().coerceIn(2, 8)

@Composable
internal fun MobileShell(
    current: Destination,
    showNavigation: Boolean,
    controlsLocked: Boolean,
    onNavigate: (Destination) -> Unit,
    content: @Composable () -> Unit,
) {
    val colours = LocalPrestoColours.current
    BoxWithConstraints(Modifier.fillMaxSize().background(colours.background).safeDrawingPadding()) {
        val compact = maxHeight < 420.dp
        val labels = maxWidth >= 306.dp * LocalDensity.current.fontScale && !compact
        Column(Modifier.fillMaxSize()) {
            if (!showNavigation) {
                val activity = LocalActivity.current as? ComponentActivity
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    val backLabel = stringResource(R.string.bench_back)
                    MobileSurface(Modifier.size(48.dp).semantics { contentDescription = backLabel },
                        { activity?.onBackPressedDispatcher?.onBackPressed() }, true, TvTokens.pillShape,
                        Role.Button, container = Color.Transparent, foreground = colours.text) {
                        TvIcon(R.drawable.ic_chevron_right, Modifier.size(22.dp).rotate(180f))
                    }
                    Text(stringResource(current.label), Modifier.weight(1f), color = colours.secondaryText,
                        style = MaterialTheme.typography.labelLarge, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (current == Destination.PLAYBACK) 0.dp else 16.dp,
                vertical = if (current == Destination.PLAYBACK || compact) 0.dp else 8.dp)) {
                CompositionLocalProvider(LocalMobilePageBack provides !showNavigation) { content() }
            }
            if (showNavigation) {
                Row(Modifier.fillMaxWidth().background(colours.surface).padding(horizontal = 4.dp, vertical = if (compact) 0.dp else 4.dp)
                    .selectableGroup(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    for (destination in Destination.entries) {
                        val selected = destination == current
                        val enabled = !controlsLocked || selected
                        val tint = if (!enabled) colours.disabledText else if (selected) colours.text else colours.secondaryText
                        val title = stringResource(destination.label)
                        val short = when (destination) {
                            Destination.BENCHMARK -> R.string.phone_test
                            Destination.DIAGNOSTICS -> R.string.phone_network
                            Destination.HISTORY -> R.string.phone_history
                            else -> destination.label
                        }
                        Column(Modifier.weight(1f).heightIn(min = if (compact) 48.dp else 56.dp).clip(TvTokens.rowShape)
                            .semantics { contentDescription = title }
                            .selectable(selected, enabled = enabled, role = Role.Tab, onClick = { onNavigate(destination) }),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                            Box(Modifier.size(48.dp, 30.dp).background(
                                if (selected) colours.accent else Color.Transparent, TvTokens.pillShape),
                                contentAlignment = Alignment.Center) {
                                TvIcon(if (destination == Destination.PLAYBACK) R.drawable.ic_test_material else destination.icon,
                                    Modifier.size(23.dp), if (selected) colours.onAccent else tint)
                            }
                            if (labels) Text(stringResource(short), Modifier.clearAndSetSemantics {},
                                color = tint, style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp,
                                    lineHeight = 15.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium),
                                textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun MobileSurface(
    modifier: Modifier,
    onClick: () -> Unit,
    enabled: Boolean,
    shape: Shape,
    role: Role,
    selected: Boolean? = null,
    container: Color,
    foreground: Color,
    outlined: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val colours = LocalPrestoColours.current
    val action = if (selected == null) Modifier.clickable(enabled = enabled, role = role, onClick = onClick)
    else Modifier.selectable(selected, enabled = enabled, role = role, onClick = onClick)
    Box(modifier.clip(shape).background(container, shape)
        .then(if (outlined) Modifier.border(1.dp, colours.secondaryText.copy(alpha = .5f), shape) else Modifier)
        .then(action), contentAlignment = Alignment.Center) {
        CompositionLocalProvider(LocalContentColor provides foreground) { content() }
    }
}
