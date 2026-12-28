package io.github.aud_sin.presto.tv.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R

// The shell owns the visible exit on mobile child pages. Dialogues retain their own actions.
internal val LocalMobilePageBack = staticCompositionLocalOf { false }

internal fun mobilePosterColumns(widthDp: Float): Int =
    ((widthDp + 10f) / 106f).toInt().coerceIn(2, 8)

@Composable
internal fun MobileShell(
    current: Destination,
    showNavigation: Boolean,
    controlsLocked: Boolean,
    onNavigate: (Destination) -> Unit,
    content: @Composable () -> Unit,
) {
    val colours = LocalPrestoColours.current
    Column(Modifier.fillMaxSize().background(colours.background).safeDrawingPadding()) {
        if (showNavigation) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Image(painterResource(if (colours == DarkColours) R.drawable.presto_logo else R.drawable.presto_logo_light),
                    contentDescription = null, modifier = Modifier.size(26.dp))
                Text("Presto", style = MaterialTheme.typography.titleLarge)
            }
        }
        if (!showNavigation) {
            val activity = LocalActivity.current as? ComponentActivity
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrestoButton({ activity?.onBackPressedDispatcher?.onBackPressed() }, minHeight = 48.dp) {
                    Text(stringResource(R.string.bench_back))
                }
                Text(stringResource(current.label), style = MaterialTheme.typography.titleMedium)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (current == Destination.PLAYBACK) 0.dp else 12.dp)) {
            CompositionLocalProvider(LocalMobilePageBack provides !showNavigation) { content() }
        }
        if (showNavigation) {
            Row(Modifier.fillMaxWidth().background(colours.surface).padding(horizontal = 4.dp, vertical = 5.dp)
                .selectableGroup(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                for (destination in Destination.entries) {
                    val selected = destination == current
                    val enabled = !controlsLocked || selected
                    val tint = if (selected) colours.accent else if (enabled) colours.secondaryText else colours.disabledText
                    Column(Modifier.weight(1f).heightIn(min = 56.dp).clip(TvTokens.rowShape)
                        .background(if (selected) colours.accent.copy(alpha = .15f) else Color.Transparent)
                        .selectable(selected, enabled = enabled, role = Role.Tab, onClick = { onNavigate(destination) })
                        .padding(horizontal = 2.dp, vertical = 5.dp),
                        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        TvIcon(destination.icon, Modifier.size(22.dp), tint)
                        Text(stringResource(if (destination == Destination.DIAGNOSTICS) R.string.mobile_network else destination.label),
                            color = tint, style = MaterialTheme.typography.labelMedium.copy(fontSize = 10.sp, lineHeight = 13.sp), textAlign = TextAlign.Center)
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
