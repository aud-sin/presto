package io.github.aud_sin.presto.tv.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.ui.DarkColours
import io.github.aud_sin.presto.tv.ui.TvTokens
import kotlin.math.roundToInt

@Composable
internal fun MobilePlaybackTrackSheet(
    units: PlaybackUnits,
    title: Int,
    dismiss: () -> Unit,
    options: @Composable (Modifier) -> Unit,
) {
    var pull by remember { mutableFloatStateOf(0f) }
    val dismissDistance = with(LocalDensity.current) { 56.dp.toPx() }
    val onDismiss by rememberUpdatedState(dismiss)
    val dismissLabel = stringResource(R.string.mobile_close_track_selection)
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(
        dismissOnClickOutside = false, usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
    )) {
        MobilePlaybackFullscreen((LocalView.current.parent as? DialogWindowProvider)?.window)
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .55f))
                .clickable(interactionSource = null, indication = null, role = Role.Button, onClick = dismiss)
                .semantics { contentDescription = dismissLabel })
            BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.BottomCenter) {
                Column(Modifier.offset { IntOffset(0, pull.roundToInt()) }.widthIn(max = 480.dp)
                    .fillMaxWidth().heightIn(max = maxHeight * .86f)
                    .background(DarkColours.surface, RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp))
                    // Empty space on the sheet stays inside the sheet's hit area.
                    .pointerInput(Unit) { awaitEachGesture { awaitFirstDown(requireUnconsumed = false) } }
                    .padding(horizontal = units.dp(14f))) {
                    Box(Modifier.fillMaxWidth().height(36.dp)
                        .pointerInput(dismissDistance) {
                            detectVerticalDragGestures(
                                onDragCancel = { pull = 0f },
                                onDragEnd = {
                                    val close = pull >= dismissDistance
                                    pull = 0f
                                    if (close) onDismiss()
                                },
                            ) { _, delta -> pull = (pull + delta).coerceAtLeast(0f) }
                        }, contentAlignment = Alignment.Center) {
                        Box(Modifier.size(36.dp, 4.dp).background(DarkColours.secondaryText, TvTokens.pillShape))
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(title), Modifier.weight(1f).padding(start = 8.dp).semantics { heading() },
                            color = playbackWhite, style = units.type(20f, 25f, FontWeight.SemiBold))
                        MobilePlaybackControl(units, MobilePlaybackIcon.CLOSE, R.string.mobile_close_track_selection,
                            onClick = dismiss)
                    }
                    options(Modifier.weight(1f, fill = false).padding(bottom = 12.dp))
                }
            }
        }
    }
}
