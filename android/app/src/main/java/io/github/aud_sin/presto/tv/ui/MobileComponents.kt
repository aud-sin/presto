package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R

private val LocalGrouped = staticCompositionLocalOf { false }

// No extra layout node on TV. On phones, adjoining opaque rows reveal just a thin separator.
@Composable
internal fun SettingsGroup(content: @Composable () -> Unit) {
    if (!LocalMobileCompatibility.current) {
        content()
        return
    }
    Column(Modifier.fillMaxWidth().clip(TvTokens.cardShape)
        .background(LocalPrestoColours.current.secondaryText.copy(alpha = .18f)),
        verticalArrangement = Arrangement.spacedBy(1.dp)) {
        CompositionLocalProvider(LocalGrouped provides true, content = content)
    }
}

@Composable
internal fun MobileRow(
    modifier: Modifier,
    label: String,
    value: String?,
    description: String?,
    icon: Int?,
    showChevron: Boolean,
    highlighted: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val colours = LocalPrestoColours.current
    val secondary = if (enabled) colours.secondaryText else colours.disabledText
    MobileSurface(modifier, onClick, enabled, if (LocalGrouped.current) RectangleShape else TvTokens.cardShape,
        Role.Button, container = colours.surface, foreground = if (enabled) colours.text else colours.disabledText,
        outlined = highlighted) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) TvIcon(icon, Modifier.size(22.dp), if (enabled) colours.accent else secondary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (value == null) Text(label, style = MaterialTheme.typography.titleMedium)
                else MobilePair(
                    { Text(label, style = MaterialTheme.typography.titleMedium) },
                    { Text(value, color = secondary, style = MaterialTheme.typography.bodyMedium) },
                )
                if (description != null) Text(description, color = secondary, style = MaterialTheme.typography.bodySmall)
            }
            if (showChevron) TvIcon(R.drawable.ic_chevron_right, Modifier.size(16.dp), secondary)
        }
    }
}

// Both texts are measured once at the full available width. Long values get their own line.
internal fun mobilePairFits(width: Int, label: Int, value: Int, gap: Int) = label + gap + value <= width

@Composable
internal fun MobilePair(label: @Composable () -> Unit, value: @Composable () -> Unit) {
    Layout(content = { label(); value() }, modifier = Modifier.fillMaxWidth()) { children, bounds ->
        val loose = bounds.copy(minWidth = 0, minHeight = 0)
        val first = children[0].measure(loose)
        val second = children[1].measure(loose)
        val width = bounds.maxWidth
        val inline = mobilePairFits(width, first.width, second.width, 12.dp.roundToPx())
        val height = if (inline) maxOf(first.height, second.height)
            else first.height + 3.dp.roundToPx() + second.height
        layout(width, height) {
            first.placeRelative(0, if (inline) (height - first.height) / 2 else 0)
            second.placeRelative(if (inline) width - second.width else 0,
                if (inline) (height - second.height) / 2 else height - second.height)
        }
    }
}

@Composable
internal fun <T> MobileSegments(
    entries: List<T>,
    current: T,
    label: (T) -> Int,
    role: Role,
    modifier: Modifier = Modifier,
    itemModifier: @Composable (T) -> Modifier = { Modifier },
    choose: (T) -> Unit,
) {
    val colours = LocalPrestoColours.current
    Row(modifier.fillMaxWidth().background(colours.surface, TvTokens.cardShape).padding(3.dp).selectableGroup(),
        verticalAlignment = Alignment.CenterVertically) {
        entries.forEach { entry ->
            val selected = entry == current
            MobileSurface(Modifier.weight(1f).heightIn(min = 48.dp).then(itemModifier(entry)), { choose(entry) },
                true, TvTokens.rowShape, role, selected,
                container = if (selected) colours.text else colours.surface,
                foreground = if (selected) colours.background else colours.secondaryText) {
                Text(stringResource(label(entry)), Modifier.padding(horizontal = 4.dp, vertical = 5.dp),
                    style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
internal fun MobileFacts(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().background(LocalPrestoColours.current.surface, TvTokens.cardShape)
        .padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
}

// A stable local treatment for missing art, including the default debug build. No bitmap or fetch.
@Composable
internal fun MobilePosterPlaceholder(id: String, modifier: Modifier) {
    val seed = id.hashCode() and Int.MAX_VALUE
    val brush = remember(seed) {
        val hue = (seed % 360).toFloat()
        Brush.linearGradient(listOf(Color.hsl(hue, .48f, .45f), Color.hsl((hue + 42f) % 360f, .55f, .15f)))
    }
    Canvas(modifier.background(brush)) {
        val w = size.width
        val h = size.height
        val anchor = .3f + (seed % 37) / 100f
        drawCircle(Color.White.copy(alpha = .12f), w * .45f, Offset(w * anchor, h * .37f))
        repeat(4) { i ->
            val x = w * (.13f + i * .21f)
            val y = h * (.73f - i * .12f)
            drawLine(Color.White.copy(alpha = .52f), Offset(x, h * .83f),
                Offset(x + (h * .83f - y) * .21f, y), w * .085f, StrokeCap.Round)
        }
    }
}
