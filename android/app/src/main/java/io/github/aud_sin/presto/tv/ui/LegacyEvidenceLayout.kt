package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp

@Composable
internal fun LegacyEvidenceLayout(
    controls: @Composable ColumnScope.() -> Unit,
    evidence: @Composable (Modifier) -> Unit,
) {
    val controlsScroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val sideBySide = maxWidth >= 640.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        // Allow room for the focus scale at the clipping edges of each scroll viewport.
        val focusPadding = 8.dp
        if (sideBySide) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(TvTokens.gutter)) {
                Column(
                    Modifier.weight(0.95f).verticalScroll(controlsScroll).padding(focusPadding),
                    verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
                    content = controls,
                )
                evidence(Modifier.weight(1.25f).padding(vertical = focusPadding))
            }
        } else {
            val evidenceHeight = (maxHeight - focusPadding * 2).coerceAtLeast(1.dp)
            Column(
                Modifier.fillMaxSize().verticalScroll(controlsScroll).padding(focusPadding),
                verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing),
            ) {
                controls()
                // An explicitly bounded panel remains reachable and scrollable with the D-pad.
                evidence(Modifier.fillMaxWidth().height(evidenceHeight))
            }
        }
    }
}
