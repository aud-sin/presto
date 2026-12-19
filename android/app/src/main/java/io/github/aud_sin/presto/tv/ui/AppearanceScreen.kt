package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R

private val appearances = listOf(UiAppearance.LIGHT, UiAppearance.DARK, UiAppearance.AUTOMATIC)

@Composable
internal fun ColumnScope.AppearanceScreen(selected: UiAppearance, enabled: Boolean, back: () -> Unit, choose: (UiAppearance) -> Unit) {
    val initialSelection = remember { selected }
    val requester = remember { FocusRequester() }
    val entryFocus = Modifier.focusRequester(requester).focusOnFirstPlacement(requester)
    val card: @Composable (UiAppearance, Modifier) -> Unit = { option, modifier ->
        AppearanceCard(option, option == selected, enabled,
            if (enabled && option == initialSelection) modifier.then(entryFocus) else modifier) { choose(option) }
    }
    PageTitle(R.string.settings_appearance)
    BoxWithConstraints(Modifier.weight(1f).fillMaxSize()) {
        val wide = maxWidth >= 600.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(TvTokens.gutter)) {
            if (wide) {
                Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(TvTokens.gutter)) {
                    for (option in appearances) {
                        card(option, Modifier.weight(1f))
                    }
                }
            } else {
                Column(Modifier.fillMaxWidth().selectableGroup(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
                    for (option in appearances) {
                        card(option, Modifier.widthIn(max = 260.dp).fillMaxWidth())
                    }
                }
            }
            if (selected == UiAppearance.AUTOMATIC) {
                BenchmarkNote(stringResource(R.string.settings_appearance_automatic_hint))
            }
        }
    }
    SettingsExit(back, done = true)
}

@Composable
private fun AppearanceCard(option: UiAppearance, selected: Boolean, enabled: Boolean, modifier: Modifier, choose: () -> Unit) {
    val colours = LocalPrestoColours.current
    var focused by remember { mutableStateOf(false) }
    PrestoChoice(selected, choose, modifier.trackTvFocus(option, enabled).onFocusChanged { focused = it.isFocused },
        enabled = enabled, card = true) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            Canvas(Modifier.fillMaxWidth().aspectRatio(1.6f).clip(TvTokens.rowShape)
                .border(1.dp, colours.secondaryText.copy(alpha = 0.4f), TvTokens.rowShape)) {
                when (option) {
                    UiAppearance.LIGHT -> drawMiniature(LightColours)
                    UiAppearance.DARK -> drawMiniature(DarkColours)
                    UiAppearance.AUTOMATIC -> {
                        clipRect(right = size.width / 2f) { drawMiniature(LightColours) }
                        clipRect(left = size.width / 2f) { drawMiniature(DarkColours) }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(option.label), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                PrestoSelectionMark(selected, focused, enabled)
            }
        }
    }
}

private fun DrawScope.drawMiniature(colours: PrestoColours) {
    val width = size.width
    val height = size.height
    val light = colours == LightColours
    val body = if (light) colours.control else colours.background
    drawRect(body)
    drawRect(if (light) lerp(body, colours.text, 0.18f) else lerp(body, colours.control, 0.32f),
        size = Size(width * 0.15f, height))
    for (index in 0..3) {
        drawRoundRect(if (index == 1) (if (light) colours.secondaryText else colours.focus) else colours.selectionDot,
            Offset(width * 0.036f, height * (0.12f + index * 0.18f)), Size(width * 0.078f, width * 0.078f),
            CornerRadius(height * 0.027f))
    }
    for (index in 0..2) {
        drawRoundRect(if (light) colours.surface else lerp(colours.control, colours.text, 0.055f),
            Offset(width * 0.23f, height * (0.14f + index * 0.27f)), Size(width * 0.69f, height * 0.18f),
            CornerRadius(height * 0.04f))
    }
}
