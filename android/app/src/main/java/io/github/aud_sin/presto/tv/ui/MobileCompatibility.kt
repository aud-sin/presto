package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier

internal val LocalMobileCompatibility = staticCompositionLocalOf { false }

/** Add touch activation to the remote-driven controls on mobile. */
@Composable
internal fun Modifier.mobileTap(action: (() -> Unit)?): Modifier {
    if (!LocalMobileCompatibility.current || action == null) return this
    return clickable(onClick = action)
}
