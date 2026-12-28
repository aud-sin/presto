package io.github.aud_sin.presto.tv.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import io.github.aud_sin.presto.tv.ui.LocalMobileCompatibility
import io.github.aud_sin.presto.tv.ui.mobileTap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.cdn.CdnProvider
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.playback.history.ReportState
import io.github.aud_sin.presto.tv.playback.history.ReportValue
import io.github.aud_sin.presto.tv.playback.history.ReportFact
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange
import io.github.aud_sin.presto.tv.ui.DarkColours
import io.github.aud_sin.presto.tv.ui.LocalPrestoColours
import java.util.Locale

internal val PlaybackPage.label get() = when (this) {
    PlaybackPage.OVERVIEW -> R.string.player_overview
    PlaybackPage.VIDEO -> R.string.player_video
    PlaybackPage.AUDIO -> R.string.player_audio
    PlaybackPage.NETWORK -> R.string.player_network
    PlaybackPage.EVENTS -> R.string.player_events
}

private data class PlaybackCard(val label: Int, val value: String, val detail: String? = null)

private data class PlaybackMediaDisplay(
    val videoInput: RendererInput?,
    val audioInput: RendererInput?,
    val videoRange: ObservedVideoRange?,
    val videoMedia: PlaybackMediaReadout,
    val audioMedia: PlaybackMediaReadout,
    val droppedFrames: ReportFact,
)

@Composable
private fun playbackMediaDisplay(playback: State<PlaybackState>): PlaybackMediaDisplay {
    val media by remember(playback) {
        derivedStateOf(structuralEqualityPolicy()) {
            val state = playback.value
            PlaybackMediaDisplay(state.videoInput, state.audioInput, state.videoRange, state.videoMedia, state.audioMedia, state.droppedFrames)
        }
    }
    return media
}

@Composable
internal fun PlaybackDiagnostics(
    units: PlaybackUnits,
    page: PlaybackPage,
    playback: State<PlaybackState>,
    bufferMs: Long?,
    speed: PlaybackDownloadSpeed?,
    dns: DnsSelection,
    delivery: PlaybackNetworkReadout?,
    focus: Modifier,
    focused: Boolean,
    eventsVisit: PlaybackEventsVisit,
    modifier: Modifier = Modifier,
    onTab: ((PlaybackPage) -> Unit)? = null,
    showTabs: Boolean = true,
) {
    val mobile = LocalMobileCompatibility.current
    val unknown = stringResource(R.string.player_unknown)
    val media = playbackMediaDisplay(playback)
    val video = media.videoInput
    val audio = media.audioInput
    val resolution = video.resolution()
    val quality = video?.resolutionClass() ?: resolution
    val dolbyVision = stringResource(R.string.playback_dolby_vision)
    val codec = video?.videoCodec()?.localisedVideoLabel(dolbyVision)
    val audioFormat = audio?.audioCodec()
    val variant = media.videoMedia.member
    val audioMember = media.audioMedia.member
    val videoBitrate = playbackVideoBitrate(media.videoMedia)
    val cards = when (page) {
        PlaybackPage.OVERVIEW -> listOf(
            PlaybackCard(R.string.player_quality, quality ?: unknown, resolution.takeIf { quality != resolution }),
            PlaybackCard(videoBitrate.first, videoBitrate.second),
            PlaybackCard(R.string.player_download_speed, playbackSpeed(speed),
                if ((speed as? PlaybackDownloadSpeed.Measured)?.activity == PlaybackDownloadActivity.NO_DOWNLOAD_ACTIVITY)
                    stringResource(R.string.player_download_idle) else null),
            PlaybackCard(R.string.player_buffer, playbackBuffer(bufferMs)),
        )
        PlaybackPage.VIDEO -> listOf(
            PlaybackCard(R.string.player_resolution, resolution ?: unknown, video.frameRateLabel()),
            PlaybackCard(R.string.player_video_format, codec ?: unknown),
            PlaybackCard(R.string.playback_report_dynamic_range, when (val range = media.videoRange?.classification?.range) {
                SetupVideoRange.DOLBY_VISION -> dolbyVision
                SetupVideoRange.UNKNOWN, null -> unknown
                else -> range.displayName
            }),
            PlaybackCard(R.string.player_declared_bandwidth,
                variant?.averageBps?.let { mbps(it / 1_000_000.0) } ?: unknown,
                listOfNotNull(
                    variant?.peakBps?.let { stringResource(R.string.player_peak_value, mbps(it / 1_000_000.0)) },
                    stringResource(videoBitrate.first) + " · " + videoBitrate.second,
                ).joinToString("\n")),
            PlaybackCard(R.string.player_dropped_frames, playbackDroppedFrames(media.droppedFrames)),
        )
        PlaybackPage.AUDIO -> {
            val trackName = audioMember?.track.safeTrackName()
            val languageDetail = audioMember?.language?.takeUnless { language ->
                trackName == null || trackName.equals(language, ignoreCase = true) ||
                    (language.length in 2..3 && language.all { it in 'a'..'z' || it in 'A'..'Z' } &&
                        trackName.equals(Locale.forLanguageTag(language).getDisplayLanguage(Locale.UK), ignoreCase = true))
            }
            listOf(
                PlaybackCard(R.string.player_audio_track, trackName ?: audioMember?.language ?: unknown, languageDetail),
                PlaybackCard(R.string.player_audio_format, audioFormat ?: unknown),
                PlaybackCard(R.string.player_audio_bitrate, playbackBitrate(media.audioMedia, video = false), audio?.sampleRate?.let {
                    stringResource(R.string.player_khz_value, decimal(it / 1_000.0, 1))
                }),
                PlaybackCard(R.string.player_output_mode, unknown),
            )
        }
        PlaybackPage.NETWORK -> listOf(
            playbackDns(dns, delivery?.dns),
            PlaybackCard(R.string.player_cdn_provider, when (delivery?.provider) {
                CdnProvider.APPLE -> "Apple"
                CdnProvider.FASTLY -> "Fastly"
                CdnProvider.AKAMAI -> "Akamai"
                null -> unknown
            }, delivery?.let { current ->
                val revision = current.validityChanges?.collectAsState()?.value
                val locale = LocalConfiguration.current.locales[0]
                remember(current, revision, locale) {
                    current.location().label(locale).ifBlank { null }
                }
            }),
            PlaybackCard(R.string.player_media_connection,
                delivery?.let { stringResource(R.string.player_ip_family, it.family) } ?: unknown, delivery?.peer),
        )
        PlaybackPage.EVENTS -> emptyList()
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(units.dp(18f))) {
        val margin = if (mobile) 12.dp else units.dp(40f)
        if (showTabs) Row(Modifier.fillMaxWidth().padding(horizontal = margin).then(if (mobile) Modifier.horizontalScroll(rememberScrollState()) else Modifier.offset(x = units.dp(-9f))),
            horizontalArrangement = Arrangement.spacedBy(units.dp(10f)),
            verticalAlignment = Alignment.CenterVertically) {
            for (tab in PlaybackPage.entries) key(tab) {
                val selected = page == tab
                val tabFocus = selected && eventsVisit.card == null
                val bright = !mobile && tabFocus && focused
                val surface = when {
                    mobile && selected -> DarkColours.accent.copy(alpha = .25f)
                    bright -> Color(0xFFE5E5E5)
                    selected -> DarkColours.text.copy(alpha = .20f)
                    else -> Color.Transparent
                }
                Box((if (tabFocus && !mobile) focus else Modifier)
                    .mobileTap(onTab?.let { { it(tab) } })
                    .semantics { this.selected = selected; if (mobile) role = Role.Tab }
                    .graphicsLayer { scaleX = if (bright) 1.15f else 1f; scaleY = scaleX }
                    .heightIn(min = if (mobile) 48.dp else units.dp(34f))
                    .background(surface, RoundedCornerShape(units.dp(7.5f)))
                    .padding(horizontal = units.dp(12f)), contentAlignment = Alignment.Center) {
                    Text(stringResource(tab.label), color = if (bright) DarkColours.onFocus else DarkColours.text,
                        style = units.type(17f, 22f, FontWeight.Medium), maxLines = 1)
                }
            }
        }
        if (page == PlaybackPage.EVENTS) {
            val events by remember(playback) { derivedStateOf(structuralEqualityPolicy()) { playback.value.events } }
            PlaybackEventCards(units, events, eventsVisit, focus, focused)
        } else if (mobile) {
            Column(Modifier.fillMaxWidth().padding(horizontal = margin), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (card in cards) {
                    Column(Modifier.fillMaxWidth().background(DarkColours.surface.copy(alpha = .92f), RoundedCornerShape(12.dp))
                        .padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(stringResource(card.label), color = DarkColours.secondaryText, style = units.type(16f, 20f))
                        Text(card.value, color = DarkColours.text, style = units.type(23f, 28f, FontWeight.Medium))
                        card.detail?.let { Text(it, color = DarkColours.secondaryText, style = units.type(16f, 20f)) }
                    }
                }
            }
        } else Row(Modifier.fillMaxWidth().padding(horizontal = margin),
            horizontalArrangement = Arrangement.spacedBy(units.dp(20f))) {
            for (card in cards) {
                Column(Modifier.weight(1f).heightIn(min = units.dp(115.5f))
                    .background(DarkColours.text.copy(alpha = .06f), RoundedCornerShape(units.dp(16f)))
                    .padding(units.dp(14f)), verticalArrangement = Arrangement.spacedBy(units.dp(5f))) {
                    Text(stringResource(card.label), color = Color(0xFFE2E2E5), style = units.type(14f, 19f))
                    Text(card.value, color = DarkColours.text, style = units.type(20f, 24f, FontWeight.Medium))
                    card.detail?.let { Text(it, color = Color(0xFFD0D0D3), style = units.type(13f, 16f)) }
                }
            }
            if (cards.size == 3) Box(Modifier.weight(1f))
        }
    }
}

@Composable
internal fun PlaybackHud(units: PlaybackUnits, playback: State<PlaybackState>, bufferMs: Long?, speed: PlaybackDownloadSpeed?,
    modifier: Modifier = Modifier) {
    val colours = LocalPrestoColours.current
    val background = colours.background.copy(alpha = if (colours == DarkColours) .84f else .90f)
    val unknown = stringResource(R.string.player_unknown)
    val media = playbackMediaDisplay(playback)
    val video = media.videoInput
    val resolution = video.resolution() ?: unknown
    val frameRate = video.frameRateLabel()
    val resolutionClass = video?.resolutionClass()
    val supportingVideo = listOfNotNull(resolution.takeIf { resolutionClass != null }, frameRate).joinToString(" · ")
    val lines = listOfNotNull(
        stringResource(R.string.player_quality) + " · " + (resolutionClass ?: resolution),
        supportingVideo.takeIf { it.isNotEmpty() },
        (video?.videoCodec()?.localisedVideoLabel(stringResource(R.string.playback_dolby_vision)) ?: unknown) +
            " · " + (media.audioInput?.audioCodec() ?: unknown),
    )
    Column(modifier.width(units.dp(216f)).heightIn(min = units.dp(122f))
        .background(background, RoundedCornerShape(units.dp(12f)))
        .padding(horizontal = units.dp(12f), vertical = units.dp(9f))) {
        for ((index, line) in lines.withIndex()) {
            Text(line, color = if (index == 0) colours.text else colours.secondaryText,
                style = units.type(12f, 15f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.padding(vertical = units.dp(4f)).fillMaxWidth().heightIn(min = units.dp(1f))
            .background(colours.secondaryText.copy(alpha = .25f)))
        val columns = listOf(
            listOf(playbackVideoBitrate(media.videoMedia),
                R.string.player_dropped_frames to playbackDroppedFrames(media.droppedFrames)),
            listOf(R.string.player_download_speed to playbackSpeed(speed), R.string.player_buffer to playbackBuffer(bufferMs)),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(units.dp(8f))) {
            for (column in columns) {
                Column(Modifier.weight(1f)) {
                    for ((label, value) in column) {
                        Text(stringResource(label), color = colours.secondaryText, style = units.type(10f, 12f))
                        Text(value, color = colours.text, style = units.type(12f, 15f, FontWeight.Medium))
                    }
                }
            }
        }
    }
}

@Composable
private fun playbackDns(selection: DnsSelection, observation: PlaybackDeliveryDns?): PlaybackCard {
    val applicable = observation?.takeIf { it.appliesTo(selection) }
    return when (selection) {
        CurrentNetworkDns -> {
            val system = stringResource(R.string.player_dns_system)
            val detail = if (applicable != null) null else stringResource(R.string.player_dns_configured, system)
            PlaybackCard(R.string.player_dns_service, stringResource(R.string.player_current_dns), detail)
        }
        is ResolverProfile -> {
            val protocol = applicable?.protocol ?: selection.protocol
            val family = applicable?.resolverFamily ?: selection.family
            val route = stringResource(R.string.player_dns_protocol, protocol.name, family)
            PlaybackCard(R.string.player_dns_service, selection.name,
                if (applicable != null) route else stringResource(R.string.player_dns_configured, route))
        }
    }
}

@Composable
private fun playbackBuffer(bufferMs: Long?): String = if (bufferMs == null) stringResource(R.string.player_unknown)
    else stringResource(R.string.player_seconds_value, decimal(bufferMs / 1_000.0, 1))

@Composable
private fun playbackSpeed(speed: PlaybackDownloadSpeed?): String = when (speed) {
    is PlaybackDownloadSpeed.Measured -> mbps(speed.mbps)
    PlaybackDownloadSpeed.WaitingForData -> stringResource(R.string.player_download_waiting)
    PlaybackDownloadSpeed.Unavailable -> stringResource(R.string.player_unavailable)
    PlaybackDownloadSpeed.Unknown, null -> stringResource(R.string.player_unknown)
}

@Composable
private fun mbps(value: Double) = stringResource(R.string.player_mbps_value, decimal(value, 1))

internal fun videoBitrateLabel(basis: MediaBitrateBasis?) =
    if (basis == MediaBitrateBasis.VIDEO_AUDIO_SEGMENT_BODY) R.string.player_video_audio_bitrate
    else R.string.player_video_bitrate

@Composable
private fun playbackVideoBitrate(media: PlaybackMediaReadout): Pair<Int, String> =
    videoBitrateLabel(media.bitrate?.basis) to playbackBitrate(media, video = true)

@Composable
private fun playbackBitrate(media: PlaybackMediaReadout, video: Boolean): String {
    if (!video && media.member == null) return stringResource(R.string.player_unknown)
    val value = media.bitrateMbps ?: return stringResource(R.string.player_insufficient)
    return if (video) mbps(value) else stringResource(R.string.playback_report_kbps, decimal(value * 1_000, 0))
}

@Composable
private fun playbackDroppedFrames(droppedFrames: ReportFact): String {
    val count = (droppedFrames.value as? ReportValue.Whole)?.number
    return count?.toString()?.takeIf { droppedFrames.state == ReportState.EXACT } ?: stringResource(R.string.player_unknown)
}

@Composable
private fun RendererInput?.resolution(): String? = this?.let {
    val w = width ?: return@let null
    val h = height ?: return@let null
    stringResource(R.string.player_resolution_value, w, h)
}

@Composable
private fun RendererInput?.frameRateLabel(): String? = this?.frameRate?.let {
    stringResource(R.string.player_fps_value, decimal(it.toDouble(), 2).trimEnd('0').trimEnd('.'))
}

private fun decimal(value: Double, places: Int) = String.format(Locale.UK, "%.${places}f", value)
