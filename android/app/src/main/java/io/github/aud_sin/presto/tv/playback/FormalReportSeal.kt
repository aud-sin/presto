package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.family
import io.github.aud_sin.presto.tv.network.addressIssue
import io.github.aud_sin.presto.tv.playback.history.PlaybackReport
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportOutcome
import io.github.aud_sin.presto.tv.playback.history.ReportAddressFamily
import io.github.aud_sin.presto.tv.playback.history.ReportContent
import io.github.aud_sin.presto.tv.playback.history.ReportDnsTransport
import io.github.aud_sin.presto.tv.playback.history.ReportEvent
import io.github.aud_sin.presto.tv.playback.history.ReportEventKind
import io.github.aud_sin.presto.tv.playback.history.ReportFact
import io.github.aud_sin.presto.tv.playback.history.ReportField
import io.github.aud_sin.presto.tv.playback.history.videoBitrateReportField
import io.github.aud_sin.presto.tv.playback.history.ReportNetwork
import io.github.aud_sin.presto.tv.playback.history.ReportSource
import io.github.aud_sin.presto.tv.playback.history.ReportState
import io.github.aud_sin.presto.tv.playback.history.ReportValue
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange
import java.util.UUID

/** Project the sealed Attempt and passive delivery evidence without retaining their native owners. */
internal fun sealFormalReport(id: UUID, confirmedAtMs: Long, content: ReportContent, state: PlaybackState,
    evidence: PlaybackTransportEvidence?, binding: PlaybackNetworkBinding<*>): PlaybackReport {
    val terminal = checkNotNull(state.terminal)
    val videoBitrate = state.videoMedia.bitrate
    val facts = buildMap {
        fun whole(field: ReportField, number: Long?, source: ReportSource, association: Long? = null) {
            if (number != null) put(field, ReportFact(ReportState.EXACT, ReportValue.Whole(number), source, association))
        }
        fun text(field: ReportField, value: String?, source: ReportSource = ReportSource.RENDERER_INPUT) {
            val safe = value.safeTrackName() ?: return
            put(field, ReportFact(ReportState.EXACT, ReportValue.Text(safe), source))
        }
        fun bitrate(field: ReportField, readout: PlaybackMediaReadout) {
            val mbps = readout.bitrateMbps?.takeIf { it > 0 && it.isFinite() }
            put(field, when {
                readout.member == null && field == ReportField.AUDIO_BITRATE_BPS -> ReportFact.Unknown
                mbps == null -> ReportFact(ReportState.INSUFFICIENT_DATA)
                else -> ReportFact(ReportState.EXACT, ReportValue.Decimal(mbps * 1_000_000), ReportSource.LOGICAL_MEDIA,
                    checkNotNull(readout.member).rendition)
            })
        }
        val started = state.events.firstNotNullOfOrNull { (it.detail as? PlaybackEvent.Detail.Started)?.durationMs }
        whole(ReportField.START_UP, started.toReportUs(), ReportSource.FIRST_FRAME)
        if (state.firstFrame == null && state.engine.media == null) {
            put(ReportField.START_UP, ReportFact(ReportState.NOT_STARTED))
        }
        whole(ReportField.TERMINAL_MEDIA_POSITION, terminal.mediaPositionMs.toReportUs(), ReportSource.TERMINAL_DECISION)
        if (state.observedPositionAtMs?.let { it <= terminal.cutOffMs } == true) {
            whole(ReportField.MEDIA_DURATION, state.engine.durationMs.toReportUs(), ReportSource.LOGICAL_MEDIA)
        }
        val video = state.videoInput.takeIf { state.videoInputAtMs?.let { it <= terminal.cutOffMs } == true }
        val audio = state.audioInput.takeIf { state.audioInputAtMs?.let { it <= terminal.cutOffMs } == true }
        text(ReportField.VIDEO_QUALITY, video?.videoQuality()?.resolutionClass)
        text(ReportField.VIDEO_CODEC, video?.videoCodec())
        state.videoRange?.let { observed ->
            val classification = observed.classification
            if (classification.range != SetupVideoRange.UNKNOWN) {
                put(ReportField.VIDEO_DYNAMIC_RANGE, ReportFact(ReportState.EXACT,
                    ReportValue.Text(classification.range.displayName), observed.source, observed.association))
            }
            classification.profile?.let { profile ->
                put(ReportField.VIDEO_PROFILE, ReportFact(ReportState.EXACT,
                    ReportValue.Text("Profile $profile"), observed.source, observed.association))
            }
        }
        whole(ReportField.VIDEO_WIDTH, video?.width?.toLong(), ReportSource.RENDERER_INPUT)
        whole(ReportField.VIDEO_HEIGHT, video?.height?.toLong(), ReportSource.RENDERER_INPUT)
        video?.frameRate?.toDouble()?.takeIf { it > 0 && it.isFinite() }?.let {
            put(ReportField.VIDEO_FRAME_RATE, ReportFact(ReportState.EXACT, ReportValue.Decimal(it), ReportSource.RENDERER_INPUT))
        }
        text(ReportField.AUDIO_CODEC, audio?.audioCodec())
        whole(ReportField.AUDIO_SAMPLE_RATE_HZ, audio?.sampleRate?.toLong(), ReportSource.RENDERER_INPUT)
        state.videoMedia.member?.let { member ->
            whole(ReportField.VARIANT_AVERAGE_BPS, member.averageBps, ReportSource.ORIGINAL_DECLARATION, member.rendition)
            whole(ReportField.VARIANT_PEAK_BPS, member.peakBps, ReportSource.ORIGINAL_DECLARATION, member.rendition)
        }
        state.audioMedia.member?.let { member ->
            val label = member.trackReportLabel()
            if (label != null) put(ReportField.AUDIO_TRACK,
                ReportFact(ReportState.EXACT, ReportValue.Text(label), ReportSource.ORIGINAL_DECLARATION, member.rendition))
            text(ReportField.AUDIO_LANGUAGE, member.language, ReportSource.ORIGINAL_DECLARATION)
        }
        bitrate(videoBitrate?.basis.videoBitrateReportField(), state.videoMedia)
        bitrate(ReportField.AUDIO_BITRATE_BPS, state.audioMedia)
        // RAG01 has no partial aggregate display. Qualified intervals remain available through Events.
        val unstarted = state.firstFrame == null && state.engine.media == null
        val rebuffering = if (unstarted) ReportFact(ReportState.NOT_APPLICABLE) else ReportFact.Unknown
        put(ReportField.REBUFFERING_EVENTS, rebuffering)
        put(ReportField.REBUFFERING_DURATION, rebuffering)
        put(ReportField.DROPPED_FRAMES, state.droppedFrames)
    }
    val latest = evidence?.snapshot()?.latest
    val network = latest?.let { delivery ->
        val dns = delivery.dns?.takeIf { it.status == DnsStatus.RESOLVED }
        val protocol = dns?.protocol?.name?.let(ReportDnsTransport::valueOf)
            ?: ReportDnsTransport.SYSTEM.takeIf { dns != null && binding.dns == CurrentNetworkDns }
        ReportNetwork(delivery.exchangeId, dns?.profile, protocol,
            dns?.resolverFamily.toReportFamily(), delivery.peer.family.toReportFamily(), null,
            delivery.peer.hostAddress?.takeIf { addressIssue(delivery.peer) == null && '%' !in it })
    }
    val events = state.events.asReversed().map { it.reportEvent(confirmedAtMs) }
    return PlaybackReport.project(id, content, terminal.utcMs, PlaybackReportOutcome.valueOf(terminal.outcome.name),
        facts, network, evidence?.cdnEvidence()?.persistent().orEmpty(), events, videoBitrate?.compositions.orEmpty())
}

private fun Long?.toReportUs(): Long? = this?.takeIf { it in 0..Long.MAX_VALUE / 1_000 }?.times(1_000)

private fun Int?.toReportFamily() = when (this) {
    4 -> ReportAddressFamily.IPV4
    6 -> ReportAddressFamily.IPV6
    else -> null
}

private fun PlaybackEvent.reportEvent(originMs: Long): ReportEvent {
    val position = positionMs.toReportUs()
    fun elapsed(at: Long?) = at?.minus(originMs).toReportUs()
    return when (val observed = detail) {
        is PlaybackEvent.Detail.Started -> ReportEvent(ReportEventKind.STARTED, ReportSource.FIRST_FRAME, position,
            elapsed((occurrence as? PlaybackEvent.Occurrence.FirstFrame)?.renderedAtMs), observed.durationMs.toReportUs())
        PlaybackEvent.Detail.Completed -> ReportEvent(ReportEventKind.ENDED, ReportSource.TERMINAL_DECISION, position,
            elapsed((occurrence as? PlaybackEvent.Occurrence.TerminalDecision)?.decidedAtMs))
        is PlaybackEvent.Detail.Error -> ReportEvent(ReportEventKind.ERROR, ReportSource.TERMINAL_DECISION, position,
            elapsed((occurrence as? PlaybackEvent.Occurrence.TerminalDecision)?.decidedAtMs),
            errorCode = observed.code?.takeIf { it >= 0 })
        is PlaybackEvent.Detail.QualityChanged -> ReportEvent(ReportEventKind.VIDEO_QUALITY_CHANGED,
            if (occurrence is PlaybackEvent.Occurrence.SampleRead) ReportSource.LOGICAL_MEDIA else ReportSource.RENDERER_INPUT,
            position, null, previous = observed.previous.reportDimensions(observed.previousRange),
            current = observed.current.reportDimensions(observed.currentRange))
        is PlaybackEvent.Detail.AudioFormatChanged -> ReportEvent(ReportEventKind.AUDIO_FORMAT_CHANGED, ReportSource.RENDERER_INPUT,
            position, null, previous = observed.previous.reportFormat(), current = observed.current.reportFormat())
        is PlaybackEvent.Detail.AudioTrackChanged -> ReportEvent(ReportEventKind.AUDIO_TRACK_CHANGED, ReportSource.LOGICAL_MEDIA,
            position, null, previous = observed.previous.trackReportLabel(), current = observed.current.trackReportLabel())
        is PlaybackEvent.Detail.Rebuffered -> ReportEvent(ReportEventKind.REBUFFERING, ReportSource.PLAYING_INTENT,
            position, elapsed((occurrence as? PlaybackEvent.Occurrence.Rebuffering)?.startedAtMs), interrupted = observed.interrupted)
    }
}

private fun VideoQuality.reportDimensions(range: SetupVideoRange?) =
    listOfNotNull("${width}×${height}", range?.displayName).joinToString(" · ")

private fun AudioInputFormat.reportFormat() = listOfNotNull(
    mimeType.takeIf { it.matches(Regex("audio/[A-Za-z0-9.+-]{1,70}")) },
    channels?.let { "$it ch" }, sampleRate?.let { "$it Hz" },
).joinToString(" · ").ifEmpty { null }
