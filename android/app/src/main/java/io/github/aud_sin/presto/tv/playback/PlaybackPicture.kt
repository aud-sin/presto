package io.github.aud_sin.presto.tv.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.compose.ContentFrame
import androidx.media3.ui.compose.SURFACE_TYPE_SURFACE_VIEW
import androidx.media3.ui.compose.state.rememberPresentationState
import androidx.media3.ui.SubtitleView
import kotlinx.coroutines.flow.StateFlow

/** A picture and overlay viewport with a non-owning reference to the current attempt. */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun PlaybackPicture(
    presentation: PlaybackPresentation?,
    modifier: Modifier = Modifier,
    subtitleCues: StateFlow<CueGroup>? = null,
    subtitleControlsInset: Float = 0f,
    overlays: @Composable BoxScope.() -> Unit = {},
) {
    val player = presentation?.player?.collectAsState()?.value
    Box(modifier.fillMaxSize().background(Color.Black)) {
        if (player != null) key(presentation) {
            ContentFrame(
                player = player,
                modifier = Modifier.fillMaxSize(),
                surfaceType = SURFACE_TYPE_SURFACE_VIEW,
                contentScale = ContentScale.Fit,
                keepContentOnReset = true,
            )
            if (subtitleCues != null) {
                val cues by subtitleCues.collectAsState()
                val size = rememberPresentationState(player, keepContentOnReset = true).videoSizeDp
                if (size != null && cues.cues.isNotEmpty()) {
                    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        val ratio = size.width / size.height
                        val height = minOf(maxHeight.value, maxWidth.value / ratio)
                        // Keep authored cues in the picture. Lift default-position cues above the controls.
                        val inset = (maxHeight.value * subtitleControlsInset - (maxHeight.value - height) / 2) / height
                        AndroidView(
                            factory = { context ->
                                SubtitleView(context).apply {
                                    setUserDefaultStyle()
                                    setUserDefaultTextSize()
                                }
                            },
                            modifier = Modifier.aspectRatio(ratio),
                            update = { view ->
                                view.setBottomPaddingFraction(inset.coerceAtLeast(.08f))
                                view.setCues(cues.cues)
                            },
                        )
                    }
                }
            }
        }
        overlays()
    }
}
