package io.github.aud_sin.presto.tv.playback

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import kotlinx.coroutines.delay

internal val playbackWhite = Color(0xFFFDFDFD)
internal val playbackEase = CubicBezierEasing(.42f, 0f, .58f, 1f)

@Composable
internal fun PlaybackTimeline(
    units: PlaybackUnits,
    playback: State<PlaybackState>,
    previewLevel: Int,
    dimmed: Boolean,
    onActivate: (() -> Unit)?,
    modifier: Modifier = Modifier,
    onTouchSeek: ((Float) -> Unit)? = null,
    onTouchDrag: ((Boolean) -> Unit)? = null,
    touchLayout: Boolean = false,
) {
    val seek by rememberUpdatedState(onTouchSeek)
    val onDrag by rememberUpdatedState(onTouchDrag)
    var dragFraction by remember { mutableStateOf<Float?>(null) }
    val state = playback.value
    val actualTimeline = state.timelineValues()
    val candidate = dragFraction?.let { fraction -> actualTimeline.durationMs?.let { (it * fraction).toLong() } }
    val timeline = if (candidate == null) actualTimeline else actualTimeline.copy(markerMs = candidate)
    val marker = timeline.markerMs?.let { it.toFloat() / checkNotNull(timeline.durationMs) }
    val optics by animateFloatAsState(if (dimmed) 1f else 0f, tween(200, easing = playbackEase), label = "Timeline optics")
    val opacity = 1f - optics * .5f
    val preview = previewLevel != 0 && state.previewPositionMs != null
    val paused = !preview && !state.intentPlaying && state.terminal == null
    val waiting = state.waiting != null && state.failure == null && state.terminal == null
    val label = stringResource(R.string.player_timeline)
    val elapsed = timeline.elapsed()
    val remaining = timeline.remaining()
    val time = stringResource(R.string.player_time_value, elapsed, remaining)
    val status = when {
        preview -> stringResource(R.string.player_preview_time, elapsed)
        waiting && paused -> stringResource(R.string.player_paused) + ", " + stringResource(R.string.player_waiting)
        waiting -> stringResource(R.string.player_waiting)
        paused -> stringResource(R.string.player_paused)
        state.engine.playing -> stringResource(R.string.player_playing)
        else -> stringResource(R.string.player_unknown)
    }
    Column(modifier.fillMaxWidth().clearAndSetSemantics {
        contentDescription = label
        stateDescription = "$time, $status"
        progressBarRangeInfo = if (preview || marker == null) ProgressBarRangeInfo.Indeterminate
            else ProgressBarRangeInfo(marker, 0f..1f)
        if (onActivate != null) onClick { onActivate(); true }
        if (onTouchSeek != null) setProgress { fraction -> onTouchSeek(fraction); true }
    }) {
        val touchTrack = if (onTouchSeek != null) Modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                if (size.width == 0) return@awaitEachGesture
                fun fraction(x: Float) = (x / size.width).coerceIn(0f, 1f)
                down.consume()
                onDrag?.invoke(true)
                dragFraction = fraction(down.position.x)
                try {
                    if (drag(down.id) { change ->
                            dragFraction = fraction(change.position.x)
                            change.consume()
                        }
                    ) dragFraction?.let { seek?.invoke(it) }
                } finally {
                    dragFraction = null
                    onDrag?.invoke(false)
                }
            }
        } else Modifier
        val touchTrackSize = touchLayout || onTouchSeek != null
        Canvas(Modifier.fillMaxWidth().then(touchTrack).height(if (touchTrackSize) 48.dp else units.dp(8f))) {
            val playedEnd = (timeline.playedMs?.toFloat()?.div(timeline.durationMs ?: 1L) ?: 0f) * size.width
            val bufferedEnd = timeline.bufferedThroughMs?.let { it.toFloat() / checkNotNull(timeline.durationMs) * size.width }
                ?: playedEnd
            val trackTop = if (touchTrackSize) (size.height - units.dp(7f).toPx()) / 2 else units.dp(.5f).toPx()
            val trackHeight = units.dp(7f).toPx()
            val track = Path().apply {
                addRoundRect(RoundRect(0f, trackTop, size.width, trackTop + trackHeight, CornerRadius(trackHeight / 2)))
            }
            clipPath(track) {
                fun range(start: Float, end: Float, alpha: Float) {
                    if (end > start) drawRect(Color.White.copy(alpha = alpha + (.235f - alpha) * optics),
                        Offset(start, trackTop), Size(end - start, trackHeight))
                }
                range(0f, playedEnd, .529f)
                range(playedEnd, bufferedEnd, .365f)
                range(bufferedEnd, size.width, .235f)
            }
            fun markerAt(x: Float, width: Float, top: Float, height: Float) {
                drawRect(playbackWhite, Offset((x - width / 2).coerceIn(0f, (size.width - width).coerceAtLeast(0f)), top),
                    Size(width, height))
            }
            if (preview) markerAt(playedEnd, units.dp(.5f).toPx(), trackTop, trackHeight)
            if (marker != null) markerAt(marker * size.width, units.dp(1f).toPx(),
                if (touchTrackSize) trackTop else 0f, if (touchTrackSize) trackHeight else size.height)
        }
        Spacer(Modifier.height(units.dp(1f)))
        if (touchLayout) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TimeText(units, elapsed, opacity)
                TimeText(units, remaining, opacity)
            }
        } else SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val left = subcompose("Before elapsed") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (preview && previewLevel < 0) {
                        DirectionLevel(units, -previewLevel, before = true)
                        Spacer(Modifier.width(units.dp(7f)))
                    }
                }
            }.single().measure(loose)
            val timeText = subcompose("Elapsed") { TimeText(units, elapsed, opacity) }.single().measure(loose)
            val right = subcompose("After elapsed") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (paused) {
                        Spacer(Modifier.width(units.dp(7f)))
                        TimelineIcon(units, 0, opacity)
                    }
                    if (preview && previewLevel > 0) {
                        Spacer(Modifier.width(units.dp(7f)))
                        DirectionLevel(units, previewLevel, before = false)
                    }
                    if (waiting) {
                        Spacer(Modifier.width(units.dp(7f)))
                        WaitingSpokes(units, opacity)
                    }
                }
            }.single().measure(loose)
            val rest = subcompose("Remaining") { TimeText(units, remaining, opacity) }.single().measure(loose)
            val height = maxOf(left.height, timeText.height, right.height, rest.height)
            val width = constraints.maxWidth
            val position = playbackTimeLayout(width, marker?.times(width), timeText.width, left.width, right.width,
                rest.width, units.dp(16f).roundToPx())
            layout(width, height) {
                left.place(position.groupLeft, (height - left.height) / 2)
                timeText.place(position.groupLeft + left.width, (height - timeText.height) / 2)
                right.place(position.groupLeft + left.width + timeText.width, (height - right.height) / 2)
                if (position.showRemaining) rest.place(width - rest.width, (height - rest.height) / 2)
            }
        }
    }
}

@Composable
private fun TimeText(units: PlaybackUnits, text: String, alpha: Float) {
    Text(text, Modifier.offset(y = units.dp(-1f)), style = units.type(12f, 16f, FontWeight.Medium),
        color = playbackWhite.copy(alpha = alpha), maxLines = 1, softWrap = false)
}

@Composable
private fun DirectionLevel(units: PlaybackUnits, level: Int, before: Boolean) {
    if (before && level > 1) {
        TimeText(units, level.toString(), 1f)
        Spacer(Modifier.width(units.dp(3.5f)))
    }
    TimelineIcon(units, if (before) -1 else 1, 1f)
    if (!before && level > 1) {
        Spacer(Modifier.width(units.dp(3.5f)))
        TimeText(units, level.toString(), 1f)
    }
}

@Composable
private fun TimelineIcon(units: PlaybackUnits, direction: Int, alpha: Float) {
    Canvas(Modifier.size(units.dp(14.5f))) {
        val white = playbackWhite.copy(alpha = alpha)
        val stroke = size.width * .085f
        drawCircle(white, radius = size.width / 2 - stroke / 2, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
        if (direction == 0) {
            for (x in listOf(.36f, .55f)) drawRect(white, Offset(size.width * x, size.height * .3f),
                Size(size.width * .09f, size.height * .4f))
        } else {
            rotate(if (direction < 0) 180f else 0f) {
                for (x in listOf(.29f, .5f)) drawPath(Path().apply {
                    moveTo(size.width * x, size.height * .33f)
                    lineTo(size.width * (x + .24f), size.height * .5f)
                    lineTo(size.width * x, size.height * .67f)
                    close()
                }, white)
            }
        }
    }
}

@Composable
internal fun WaitingSpokes(units: PlaybackUnits, opacity: Float) {
    var step by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(150)
            step = (step + 1) % 8
        }
    }
    Box(Modifier.offset(y = units.dp(-1.5f))) {
        Canvas(Modifier.size(units.dp(12f))) {
            for (index in 0..7) rotate(45f * (index + step)) {
                val alpha = opacity * (1f - index * .1f)
                drawRoundRect(playbackWhite.copy(alpha = alpha), Offset(size.width * 2 / 3, size.height * 5 / 12),
                    Size(size.width / 3, size.height / 6), CornerRadius(size.height / 12))
            }
        }
    }
}
