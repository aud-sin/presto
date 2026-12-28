package io.github.aud_sin.presto.tv.playback

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange
import io.github.aud_sin.presto.tv.ui.DarkColours
import io.github.aud_sin.presto.tv.ui.LocalMobileCompatibility
import androidx.compose.ui.unit.dp
import java.util.Locale

@Composable
internal fun PlaybackEventCards(units: PlaybackUnits, events: List<PlaybackEvent>, visit: PlaybackEventsVisit,
    focus: Modifier, focused: Boolean) {
    if (LocalMobileCompatibility.current) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (event in events) key(event.id) { EventCard(units, event, false, Modifier.fillMaxWidth()) }
        }
        return
    }
    val first = visit.firstIndex(events)
    val visibleEnd = (first + VisiblePlaybackEvents).coerceAtMost(events.size)
    val start = (first - 1).coerceAtLeast(0)
    val end = (visibleEnd + 1).coerceAtMost(events.size)
    Layout(
        modifier = Modifier.fillMaxWidth().heightIn(min = units.dp(115.5f)).drawWithContent {
            val verticalAllowance = units.dp(16f).toPx()
            clipRect(top = -verticalAllowance, bottom = size.height + verticalAllowance) {
                this@drawWithContent.drawContent()
            }
        },
        content = {
            for (index in start until end) {
                val event = events[index]
                key(event.id) {
                    val complete = index in first until visibleEnd
                    val bright = complete && focused && event.id == visit.card
                    val cardModifier = when {
                        !complete -> Modifier.semantics { hideFromAccessibility() }
                        bright -> focus
                        else -> Modifier
                    }
                    EventCard(units, event, bright, cardModifier)
                }
            }
        },
    ) { children, constraints ->
        val margin = units.dp(40f).roundToPx()
        val gap = units.dp(20f).roundToPx()
        val width = constraints.maxWidth
        val cardWidth = ((width - 2 * margin - (VisiblePlaybackEvents - 1) * gap) / VisiblePlaybackEvents).coerceAtLeast(0)
        val height = constraints.constrainHeight(children.maxOfOrNull { it.minIntrinsicHeight(cardWidth) } ?: constraints.minHeight)
        val cardConstraints = Constraints.fixed(cardWidth, height)
        val cards = children.map { it.measure(cardConstraints) }
        layout(width, height) {
            for ((index, card) in cards.withIndex()) {
                card.place(margin + (start + index - first) * (cardWidth + gap), 0)
            }
        }
    }
}

@Composable
private fun EventCard(units: PlaybackUnits, event: PlaybackEvent, focused: Boolean, modifier: Modifier) {
    val detail = event.detail
    val unknown = stringResource(R.string.player_unknown)
    val label = when (detail) {
        is PlaybackEvent.Detail.Started -> R.string.player_event_started
        is PlaybackEvent.Detail.QualityChanged -> R.string.player_event_quality
        is PlaybackEvent.Detail.AudioFormatChanged -> R.string.player_event_audio_format
        is PlaybackEvent.Detail.AudioTrackChanged -> R.string.playback_report_audio_track_changed
        is PlaybackEvent.Detail.Rebuffered -> R.string.playback_report_rebuffering
        PlaybackEvent.Detail.Completed -> R.string.player_event_ended
        is PlaybackEvent.Detail.Error -> R.string.player_event_error
    }
    val value = when (detail) {
        is PlaybackEvent.Detail.Started -> detail.durationMs?.let {
            stringResource(R.string.player_seconds_value, String.format(Locale.UK, "%.1f", it / 1_000.0))
        } ?: unknown
        is PlaybackEvent.Detail.QualityChanged -> {
            val showDimensions = detail.previous != detail.current &&
                detail.previous.resolutionClass == detail.current.resolutionClass
            stringResource(R.string.player_event_transition, eventQuality(detail.previous, showDimensions, detail.previousRange),
                eventQuality(detail.current, showDimensions, detail.currentRange))
        }
        is PlaybackEvent.Detail.AudioFormatChanged -> eventAudioFormat(detail.current)
        is PlaybackEvent.Detail.AudioTrackChanged -> stringResource(R.string.player_event_transition,
            detail.previous.trackReportLabel() ?: unknown, detail.current.trackReportLabel() ?: unknown)
        is PlaybackEvent.Detail.Rebuffered -> when {
            detail.interrupted -> stringResource(R.string.playback_history_interrupted)
            detail.ongoing -> stringResource(R.string.player_waiting)
            else -> unknown
        }
        PlaybackEvent.Detail.Completed -> stringResource(R.string.player_event_completed)
        is PlaybackEvent.Detail.Error -> stringResource(R.string.player_event_unknown_error)
    }
    val position = event.positionMs?.let { String.format(Locale.UK, "%02d:%02d", it / 60_000, it / 1_000 % 60) } ?: unknown
    val scale by animateFloatAsState(if (focused) 1.08f else 1f, tween(200), label = "Event card focus")
    val opacity by animateFloatAsState(if (focused) .20f else .06f, tween(70), label = "Event card surface")
    Column(modifier.graphicsLayer { scaleX = scale; scaleY = scale }
        .heightIn(min = units.dp(115.5f))
        .background(DarkColours.text.copy(alpha = opacity), RoundedCornerShape(units.dp(16f)))
        .padding(units.dp(14f)), verticalArrangement = Arrangement.spacedBy(units.dp(5f))) {
        Text(stringResource(label), color = Color(0xFFE2E2E5), style = units.type(14f, 19f))
        Text(value, color = if (detail is PlaybackEvent.Detail.Error) Color(0xFFFF8A80) else DarkColours.text,
            style = units.type(20f, 24f, FontWeight.Medium))
        Text(position, color = Color(0xFFD0D0D3), style = units.type(13f, 16f))
    }
}

@Composable
private fun eventQuality(quality: VideoQuality, showDimensions: Boolean, range: SetupVideoRange?): String {
    val dimensions = quality.resolutionClass?.takeUnless { showDimensions }
        ?: stringResource(R.string.player_resolution_value, quality.width, quality.height)
    val rangeName = when (range) {
        SetupVideoRange.DOLBY_VISION -> stringResource(R.string.playback_dolby_vision)
        SetupVideoRange.UNKNOWN, null -> null
        else -> range.displayName
    }
    return listOfNotNull(dimensions, rangeName).joinToString(" · ")
}

@Composable
private fun eventAudioFormat(format: AudioInputFormat): String = listOfNotNull(
    audioCodecName(format.mimeType) ?: format.mimeType,
    format.channels?.let { pluralStringResource(R.plurals.player_event_audio_channels, it, it) },
    format.sampleRate?.let { stringResource(R.string.player_event_audio_sample_rate, it) },
).joinToString(" · ")
