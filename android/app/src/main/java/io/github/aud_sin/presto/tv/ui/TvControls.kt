package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceColors
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Glow
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.ProvideTextStyle
import androidx.tv.material3.SelectableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R

@Composable
internal fun PrestoButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    focusId: Any? = null,
    minHeight: Dp = TvTokens.rowHeight,
    destructive: Boolean = false,
    followFocusTarget: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val colours = LocalPrestoColours.current
    val mobile = LocalMobileCompatibility.current
    val frame = modifier.trackTvFocus(focusId, enabled).heightIn(min = if (mobile) maxOf(48.dp, minHeight.coerceAtMost(52.dp)) else minHeight).widthIn(min = 64.dp)
    if (mobile) {
        MobileSurface(frame, onClick, enabled, TvTokens.rowShape, Role.Button,
            container = if (enabled && !destructive && focusId in setOf(R.string.bench_start, PlaybackSetupControl.PLAY)) colours.accent else colours.control,
            foreground = when {
                !enabled -> colours.disabledText
                destructive -> colours.error
                focusId in setOf(R.string.bench_start, PlaybackSetupControl.PLAY) -> colours.onAccent
                else -> colours.text
            }) { ButtonLabel(content) }
        return
    }
    if (!enabled) {
        Box(frame.background(colours.control, TvTokens.pillShape).semantics(mergeDescendants = true) {
            role = Role.Button
            disabled()
        }) {
            CompositionLocalProvider(LocalContentColor provides colours.disabledText) {
                ButtonLabel(content)
            }
        }
        return
    }
    // This action can gain focus before TV Material starts collecting focus interactions.
    val visualFocus = if (followFocusTarget) {
        remember { mutableStateOf(false) }
    } else null
    val surfaceFrame = if (visualFocus != null) {
        frame.onFocusChanged { visualFocus.value = it.isFocused }
    } else frame
    val focused = visualFocus?.value
    val focusScale = if (focused == false) 1f else TvTokens.rowFocusScale
    val focusGlow = if (focused == false) Glow.None else colours.focusGlow
    Surface(
        onClick = onClick,
        modifier = surfaceFrame.mobileTap(onClick).semantics { role = Role.Button },
        shape = ClickableSurfaceDefaults.shape(shape = TvTokens.pillShape),
        colors = actionColours(destructive, focused),
        scale = ClickableSurfaceDefaults.scale(scale = if (focused == true) focusScale else 1f, focusedScale = focusScale),
        glow = ClickableSurfaceDefaults.glow(glow = if (focused == true) focusGlow else Glow.None, focusedGlow = focusGlow),
    ) { ButtonLabel(content) }
}

@Composable
private fun actionColours(destructive: Boolean = false, focused: Boolean? = null): ClickableSurfaceColors {
    val colours = LocalPrestoColours.current
    val destructiveOnLight = Color(0xFFC50012)
    val focusedText = if (destructive) destructiveOnLight else colours.onFocus
    val actionText = when {
        !destructive -> colours.text
        colours == DarkColours -> colours.error
        else -> destructiveOnLight
    }
    return ClickableSurfaceDefaults.colors(
        containerColor = if (focused == true) colours.focus else colours.control,
        contentColor = if (focused == true) focusedText else actionText,
        focusedContainerColor = if (focused == false) colours.control else colours.focus,
        focusedContentColor = if (focused == false) actionText else focusedText,
        pressedContainerColor = colours.focus, pressedContentColor = focusedText,
        disabledContainerColor = colours.control, disabledContentColor = colours.disabledText,
    )
}

@Composable
internal fun PrestoSettingsRow(
    label: String,
    value: String?,
    focusId: Any,
    modifier: Modifier = Modifier,
    showChevron: Boolean = true,
    highlighted: Boolean = false,
    minHeight: Dp = TvTokens.rowHeight,
    description: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colours = LocalPrestoColours.current
    var focused by remember { mutableStateOf(false) }
    val mobile = LocalMobileCompatibility.current
    val frame = modifier.fillMaxWidth().heightIn(min = if (mobile) maxOf(48.dp, minHeight.coerceAtMost(58.dp)) else minHeight)
    val row: @Composable BoxScope.() -> Unit = {
        Row(
            Modifier.align(Alignment.Center).fillMaxWidth()
                .padding(horizontal = if (showChevron) TvTokens.gutter else 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BoxWithConstraints(Modifier.weight(1f)) {
                val style = MaterialTheme.typography.titleMedium
                val valueStyle = if (showChevron) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodySmall
                val valueColour = colours.secondaryControlText(focused, enabled)
                val labelColour = if (enabled) LocalContentColor.current else colours.disabledText
                if (value == null) Column {
                    Text(label, color = labelColour, style = style)
                    description?.let { Text(it, color = valueColour, style = MaterialTheme.typography.bodySmall) }
                }
                else if (!mobile && maxWidth >= 360.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
                    Row(
                        Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvTokens.gutter),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(label, Modifier.weight(if (showChevron) 1f else 1.5f), color = labelColour, style = style)
                        Text(value, Modifier.weight(1f), color = valueColour, textAlign = TextAlign.End, style = valueStyle)
                    }
                } else {
                    Column {
                        Text(label, color = labelColour, style = style)
                        Text(value, Modifier.fillMaxWidth(), color = valueColour, textAlign = if (mobile) TextAlign.Start else TextAlign.End, style = valueStyle)
                    }
                }
            }
            if (showChevron) TvIcon(R.drawable.ic_chevron_right, tint = if (enabled) LocalContentColor.current else colours.disabledText)
        }
    }
    if (mobile) {
        MobileSurface(frame.trackTvFocus(focusId, enabled), onClick, enabled, TvTokens.rowShape, Role.Button,
            container = colours.surface, foreground = if (enabled) colours.text else colours.disabledText,
            outlined = highlighted, content = row)
        return
    }
    if (!enabled) {
        Box(frame.background(colours.control, TvTokens.rowShape).semantics(mergeDescendants = true) {
            role = Role.Button
            disabled()
        }, content = row)
        return
    }
    Surface(
        onClick = onClick,
        modifier = frame.mobileTap(onClick).trackTvFocus(focusId)
            .onFocusChanged { focused = it.isFocused }.semantics { role = Role.Button },
        shape = ClickableSurfaceDefaults.shape(shape = TvTokens.rowShape),
        colors = actionColours(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = TvTokens.rowFocusScale),
        border = ClickableSurfaceDefaults.border(
            border = if (highlighted) Border(BorderStroke(1.dp, colours.secondaryText)) else Border.None,
            focusedBorder = Border.None,
        ),
        glow = ClickableSurfaceDefaults.glow(focusedGlow = colours.focusGlow),
        content = row,
    )
}

@Composable
private fun BoxScope.ButtonLabel(content: @Composable RowScope.() -> Unit) {
    ProvideTextStyle(MaterialTheme.typography.labelLarge.copy(textAlign = TextAlign.Center)) {
        Row(
            Modifier.align(Alignment.Center).padding(horizontal = TvTokens.gutter, vertical = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

@Composable
internal fun PrestoChoice(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    role: Role = Role.RadioButton,
    minHeight: Dp = TvTokens.rowHeight,
    transparentWhenUnselected: Boolean = false,
    selectedContainer: Color? = null,
    card: Boolean = false,
    shape: Shape = if (card) TvTokens.cardShape else TvTokens.rowShape,
    content: @Composable BoxScope.() -> Unit,
) {
    val colours = LocalPrestoColours.current
    if (LocalMobileCompatibility.current) {
        MobileSurface(modifier.heightIn(min = maxOf(48.dp, minHeight.coerceAtMost(58.dp)))
            .semantics { prestoChoiceSemantics(role, selected) }, onClick, enabled, shape, role, selected,
            container = when {
                selected -> selectedContainer ?: colours.accent.copy(alpha = .15f)
                transparentWhenUnselected -> Color.Transparent
                else -> colours.surface
            }, foreground = if (enabled) colours.text else colours.disabledText, content = content)
        return
    }
    Surface(
        selected = selected,
        onClick = onClick,
        modifier = modifier.heightIn(min = minHeight).mobileTap(onClick.takeIf { enabled }).focusProperties { if (!enabled) canFocus = false }
            .semantics { prestoChoiceSemantics(role, selected) },
        enabled = enabled,
        shape = SelectableSurfaceDefaults.shape(shape = shape),
        colors = SelectableSurfaceDefaults.colors(
            containerColor = if (transparentWhenUnselected) Color.Transparent else colours.control,
            contentColor = colours.text,
            selectedContainerColor = selectedContainer ?: colours.control,
            selectedContentColor = colours.text,
            focusedContainerColor = colours.focus,
            focusedContentColor = colours.onFocus,
            focusedSelectedContainerColor = colours.focus,
            focusedSelectedContentColor = colours.onFocus,
            pressedContainerColor = colours.focus,
            pressedContentColor = colours.onFocus,
            pressedSelectedContainerColor = colours.focus,
            pressedSelectedContentColor = colours.onFocus,
            disabledContainerColor = colours.control,
            disabledContentColor = colours.disabledText,
        ),
        scale = if (card) SelectableSurfaceDefaults.scale(
            focusedScale = TvTokens.cardFocusScale, focusedSelectedScale = TvTokens.cardFocusScale,
        ) else SelectableSurfaceDefaults.scale(
            focusedScale = TvTokens.rowFocusScale, focusedSelectedScale = TvTokens.rowFocusScale,
        ),
        glow = SelectableSurfaceDefaults.glow(focusedGlow = colours.focusGlow, focusedSelectedGlow = colours.focusGlow),
        content = content,
    )
}

internal fun SemanticsPropertyReceiver.prestoChoiceSemantics(role: Role, selected: Boolean) {
    this.role = role
    if (role == Role.Checkbox) toggleableState = ToggleableState(selected)
}

@Composable
internal fun PrestoOption(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    enabled: Boolean = true,
    role: Role = Role.RadioButton,
    minHeight: Dp = TvTokens.rowHeight,
    showSelectionIndicator: Boolean = true,
) {
    val colours = LocalPrestoColours.current
    var focused by remember { mutableStateOf(false) }
    val selectedBackground = if (showSelectionIndicator) null
        else lerp(colours.control, colours.focus, if (colours == DarkColours) 0.10f else 0.45f)
    PrestoChoice(
        selected, onClick, modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
        enabled, role, minHeight,
        selectedContainer = selectedBackground,
    ) {
        Row(
            Modifier.fillMaxWidth().align(Alignment.Center).padding(horizontal = 18.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    label, color = if (enabled) LocalContentColor.current else colours.disabledText,
                    style = MaterialTheme.typography.titleMedium,
                )
                if (description != null) Text(
                    description, color = colours.secondaryControlText(focused, enabled),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (showSelectionIndicator) {
                PrestoSelectionMark(selected, focused, enabled)
            }
        }
    }
}

@Composable
internal fun PrestoSelectionMark(selected: Boolean, focused: Boolean, enabled: Boolean) {
    val mark = LocalPrestoColours.current.choiceMark(selected, focused, enabled)
    Box(Modifier.size(TvTokens.icon), contentAlignment = Alignment.Center) {
        if (selected) TvIcon(R.drawable.ic_selected, tint = mark)
        else Box(Modifier.size(TvTokens.choiceDot).background(mark, CircleShape))
    }
}

@Composable
internal fun TvIcon(drawable: Int, modifier: Modifier = Modifier.size(TvTokens.icon), tint: Color = LocalContentColor.current) {
    Image(painterResource(drawable), contentDescription = null, modifier = modifier, colorFilter = ColorFilter.tint(tint))
}
