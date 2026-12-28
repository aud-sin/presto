package io.github.aud_sin.presto.tv.playback

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.ui.DarkColours
import kotlinx.coroutines.delay

@Composable
internal fun MobilePlaybackViewport(
    native: NativePlaybackAttempt,
    interaction: PlaybackInteraction,
    programme: String,
    preview: String,
    playback: State<PlaybackState>,
    overlay: PlaybackOverlay,
    subtitles: PlaybackSubtitles,
    availableCircles: Set<PlaybackCircleIcon>,
    interactive: Boolean,
    preparing: Boolean,
    diagnosticsContent: @Composable (PlaybackUnits) -> Unit,
    hud: @Composable (PlaybackUnits, Modifier) -> Unit,
    trackSelection: @Composable (PlaybackUnits) -> Unit,
) {
    val state = playback.value
    val diagnostics = overlay.region == PlaybackRegion.DIAGNOSTICS
    val controls = overlay.region != PlaybackRegion.PICTURE
    val modal = overlay.region == PlaybackRegion.SELECTOR || overlay.region == PlaybackRegion.RECOVERY
    val seekable = state.engine.canSeek && state.engine.media != null &&
        state.engine.durationMs?.let { it > 0 } == true && state.previewPositionMs == null
    var dragging by remember(interaction) { mutableStateOf(false) }
    val canHide = interactive && controls && !diagnostics && !modal && !dragging &&
        state.firstFrame != null && state.intentPlaying && state.engine.playing && state.waiting == null
    LaunchedEffect(interaction, canHide, overlay.hideAtMs) {
        if (canHide) {
            delay(10_000)
            interaction.hideTouchControls()
        }
    }
    val panelProgress by animateFloatAsState(if (diagnostics) 1f else 0f,
        animationSpec = tween(320, easing = playbackEase), label = "Playback diagnostics placement")
    val units = PlaybackUnits(.85f)
    val timeline: @Composable (Modifier) -> Unit = { modifier ->
        PlaybackTimeline(units, playback, overlay.previewLevel, dimmed = modal, onActivate = null,
            modifier = modifier, onTouchSeek = interaction::touchSeek.takeIf { interactive && !modal && seekable },
            onTouchDrag = { dragging = it }, touchLayout = true)
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().clipToBounds()) {
            val landscape = maxWidth > maxHeight
            val playerWidth = if (landscape) maxWidth * .57f else maxWidth
            val stageWidth = maxWidth - (maxWidth - playerWidth) * panelProgress
            val topInset = if (landscape) 0.dp else minOf(48.dp, maxHeight * .18f)
            val stagedHeight = if (landscape) maxHeight else minOf(maxWidth * (9f / 16f), maxHeight * .45f)
            val stageTop = topInset * panelProgress
            val stageHeight = maxHeight - (maxHeight - stagedHeight) * panelProgress

            // The same SurfaceView stays in composition while the viewport moves.
            PlaybackPicture(native.presentation,
                modifier = Modifier.offset(y = stageTop).size(stageWidth, stageHeight),
                subtitleCues = native.subtitles?.cues,
                subtitleControlsInset = if (controls && !diagnostics && landscape) .25f else 0f) {
                val ordinaryShade = rememberUpdatedState(if (controls && !diagnostics) 1f else 0f)
                val expandedShade = remember { mutableStateOf(0f) }
                PlaybackScrim(ordinaryShade, expandedShade)
                if (interactive && !modal) {
                    val tapLabel = stringResource(when {
                        diagnostics -> R.string.mobile_close_diagnostics
                        controls -> R.string.mobile_hide_controls
                        else -> R.string.mobile_show_controls
                    })
                    Box(Modifier.fillMaxSize()
                        .clickable(interactionSource = null, indication = null, role = Role.Button,
                            onClick = interaction::touchPicture)
                        .semantics { contentDescription = tapLabel })
                }
                if (preparing) {
                    PlaybackPreparingLabel(units, Modifier.align(Alignment.Center))
                } else if (interactive && controls && state.engine.canPlayPause) {
                    val lift = if (landscape && !diagnostics) (140.dp - stageHeight / 2).coerceAtLeast(0.dp) else 0.dp
                    Row(Modifier.align(Alignment.Center).offset(y = -lift),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (seekable) {
                            MobilePlaybackControl(units, MobilePlaybackIcon.BACK_TEN, R.string.mobile_seek_back_ten,
                                onClick = { interaction.touchSkip(-10) })
                        }
                        MobilePlaybackControl(units,
                            if (state.intentPlaying) MobilePlaybackIcon.PAUSE else MobilePlaybackIcon.PLAY,
                            if (state.intentPlaying) R.string.mobile_pause else R.string.mobile_play,
                            diameter = 60.dp, onClick = interaction::touchPlayPause)
                        if (seekable) {
                            MobilePlaybackControl(units, MobilePlaybackIcon.FORWARD_TEN, R.string.mobile_seek_forward_ten,
                                onClick = { interaction.touchSkip(10) })
                        }
                    }
                }
            }

            if (interactive && controls) {
                MobilePlaybackControl(units, MobilePlaybackIcon.CLOSE, R.string.mobile_stop,
                    modifier = Modifier.align(Alignment.TopStart).padding(start = 8.dp), onClick = interaction::touchStop)
            }
            if (overlay.hud && !diagnostics) {
                hud(PlaybackUnits(.75f), Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 8.dp))
            }
            if (controls && !diagnostics) {
                Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, bottom = 4.dp)) {
                    PlaybackControlTop(units, programme, preview, overlay, Modifier, { it in availableCircles },
                        subtitles, interaction::activateCircle.takeIf { interactive && !modal }, Modifier)
                    timeline(Modifier)
                    PlaybackEntries(units, overlay, Modifier, interaction::activateEntry.takeIf { interactive && !modal },
                        Modifier.padding(top = 2.dp))
                }
            }
            if (diagnostics) {
                val panelTop = if (landscape) 0.dp else stageTop + stageHeight
                val panelWidth = if (landscape) maxWidth - playerWidth else maxWidth
                val panelX = if (landscape) stageWidth else 0.dp
                Column(Modifier.offset(x = panelX, y = panelTop).size(panelWidth, maxHeight - panelTop)
                    .clipToBounds().background(DarkColours.background)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        timeline(Modifier.weight(1f))
                        MobilePlaybackControl(units, MobilePlaybackIcon.COLLAPSE, R.string.mobile_close_diagnostics,
                            onClick = interaction::touchBack)
                    }
                    PlaybackEntries(units, overlay, Modifier, interaction::touchDiagnosticPage,
                        Modifier.padding(horizontal = 12.dp), selectedPage = overlay.page)
                    key(overlay.page) {
                        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                            .padding(vertical = 8.dp)) {
                            diagnosticsContent(units)
                        }
                    }
                }
            }
            trackSelection(units)
        }
    }
}

internal enum class MobilePlaybackIcon { PLAY, PAUSE, BACK_TEN, FORWARD_TEN, CLOSE, COLLAPSE }

@Composable
internal fun MobilePlaybackControl(
    units: PlaybackUnits,
    image: MobilePlaybackIcon,
    label: Int,
    modifier: Modifier = Modifier,
    diameter: Dp = 48.dp,
    onClick: () -> Unit,
) {
    PlaybackCircleControl(units, label, modifier = modifier.background(Color.Black.copy(alpha = .64f), CircleShape),
        onClick = onClick, diameter = diameter) { ink ->
        Box(contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(if (diameter > 48.dp) 26.dp else 22.dp)) {
                val scale = size.width / 24f
                fun point(x: Float, y: Float) = Offset(x * scale, y * scale)
                fun line(x: Float, y: Float, x2: Float, y2: Float) =
                    drawLine(ink, point(x, y), point(x2, y2), 2f * scale, StrokeCap.Round)
                when (image) {
                    MobilePlaybackIcon.PLAY -> drawPath(Path().apply {
                        moveTo(8f * scale, 4f * scale)
                        lineTo(20f * scale, 12f * scale)
                        lineTo(8f * scale, 20f * scale)
                        close()
                    }, ink)
                    MobilePlaybackIcon.PAUSE -> {
                        line(9f, 5f, 9f, 19f)
                        line(15f, 5f, 15f, 19f)
                    }
                    MobilePlaybackIcon.CLOSE -> {
                        line(6f, 6f, 18f, 18f)
                        line(18f, 6f, 6f, 18f)
                    }
                    MobilePlaybackIcon.COLLAPSE -> {
                        line(6f, 9f, 12f, 15f)
                        line(12f, 15f, 18f, 9f)
                    }
                    MobilePlaybackIcon.BACK_TEN, MobilePlaybackIcon.FORWARD_TEN -> {
                        val direction = if (image == MobilePlaybackIcon.BACK_TEN) 1f else -1f
                        withTransform({ scale(direction, 1f, center) }) {
                            drawArc(ink, -125f, 285f, false, point(3f, 5f), Size(18f * scale, 18f * scale),
                                style = Stroke(2f * scale, cap = StrokeCap.Round))
                            line(3f, 3f, 3f, 9f)
                            line(3f, 9f, 8f, 9f)
                        }
                    }
                }
            }
            if (image == MobilePlaybackIcon.BACK_TEN || image == MobilePlaybackIcon.FORWARD_TEN) {
                Text("10", Modifier.offset(y = 2.dp).clearAndSetSemantics {}, color = ink,
                    style = units.type(12f, 14f, FontWeight.SemiBold))
            }
        }
    }
}
