package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.playback.history.ReportFact
import io.github.aud_sin.presto.tv.playback.history.ReportSource
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class EnginePhase { IDLE, BUFFERING, READY, ENDED }
internal enum class PlaybackOutcome { COMPLETED, STOPPED, SKIPPED_TO_END, FAILED, INTERRUPTED }
internal enum class PlaybackWaiting { INITIAL, PLAYBACK, UNKNOWN_CAUSE }
internal enum class PlayerRelease { RETURNED, FAILED }

internal data class EngineState(
    val phase: EnginePhase = EnginePhase.IDLE,
    val playing: Boolean = false,
    val playWhenReady: Boolean = false,
    val suppression: Int = 0,
    val loading: Boolean = false,
    val canPlayPause: Boolean = false,
    val canSeek: Boolean = false,
    val positionMs: Long? = null,
    val durationMs: Long? = null,
    val bufferedPositionMs: Long? = null,
    val media: Any? = null,
    val totalBufferedDurationMs: Long? = null,
)

internal sealed interface PlaybackObservation {
    data class State(val value: EngineState) : PlaybackObservation
    data class Frame(val renderedAtMs: Long?, val evidence: RendererEvidence? = null) : PlaybackObservation
    data class Discontinuity(val media: Any?, val positionMs: Long, val reason: Int, val seek: Boolean,
        val seekAdjustment: Boolean = false) : PlaybackObservation
    class Failure(val code: Int) : PlaybackObservation
    data object FailureCleared : PlaybackObservation
    data class Input(val video: Boolean, val format: RendererInput?,
        val evidence: RendererEvidence? = null) : PlaybackObservation
    data object VideoContinuityLost : PlaybackObservation
    data object AudioContinuityLost : PlaybackObservation
    data class EngineIntent(val playWhenReady: Boolean, val reason: Int) : PlaybackObservation
    data class Member(val video: Boolean, val media: Any, val epoch: Long, val value: EffectiveMediaMember?) : PlaybackObservation
    data class Segment(val member: EffectiveMediaMember, val segment: AssociatedOrdinaryMediaSegment,
        val transfer: PlaybackTransferObservation, val receivedAtMs: Long) : PlaybackObservation
    data class Counter(val id: Any, val phase: RendererCounterPhase, val atMs: Long, val droppedFrames: Long?) : PlaybackObservation
    data class Stall(val evidence: PlaybackStall) : PlaybackObservation
}

internal data class RendererInput(
    val mimeType: String?,
    val codecs: String?,
    val width: Int?,
    val height: Int?,
    val channels: Int?,
    val frameRate: Float? = null,
    val sampleRate: Int? = null,
    val videoColour: VideoColourEvidence? = null,
)

internal data class PlaybackTerminal(
    val outcome: PlaybackOutcome,
    val cutOffMs: Long,
    val utcMs: Long? = null,
    val mediaPositionMs: Long? = null,
)

internal data class PlaybackState(
    val intentPlaying: Boolean,
    val engine: EngineState = EngineState(),
    val firstFrame: PlaybackObservation.Frame? = null,
    val waiting: PlaybackWaiting? = null,
    val previewPositionMs: Long? = null,
    val previewOriginMs: Long? = null,
    val committedSeekMs: Long? = null,
    val positionRevision: Long = 0,
    val discontinuity: PlaybackObservation.Discontinuity? = null,
    val engineIntent: PlaybackObservation.EngineIntent? = null,
    val failure: PlaybackObservation.Failure? = null,
    val videoInput: RendererInput? = null,
    val audioInput: RendererInput? = null,
    val observedPositionAtMs: Long? = null,
    val videoInputAtMs: Long? = null,
    val videoRange: ObservedVideoRange? = null,
    val audioInputAtMs: Long? = null,
    val videoMedia: PlaybackMediaReadout = PlaybackMediaReadout(),
    val audioMedia: PlaybackMediaReadout = PlaybackMediaReadout(),
    val droppedFrames: ReportFact = ReportFact.Unknown,
    val rebufferingCount: ReportFact = ReportFact.Unknown,
    val rebufferingDuration: ReportFact = ReportFact.Unknown,
    val terminal: PlaybackTerminal? = null,
    val release: PlayerRelease? = null,
    val events: List<PlaybackEvent> = emptyList(),
)

internal interface AttemptPlayer {
    fun prepare(playing: Boolean, observe: (PlaybackObservation) -> Unit)
    fun playWhenReady(playing: Boolean)
    fun seek(positionMs: Long)
    fun refreshPosition() = Unit
    fun terminalPositionMs(): Long? = null
    fun closeAdmission(cutOffMs: Long): Long? = null
    fun release()
}

/** Main-thread owner of one confirmed attempt. Engine observations carry no URL or raw exception. */
internal class PlaybackAttempt(
    player: AttemptPlayer?,
    private val checkThread: () -> Unit,
    private val elapsedMs: () -> Long,
    initiallyPlaying: Boolean,
    private val playConfirmedAtMs: Long? = null,
    private val terminalUtcMs: (() -> Long)? = null,
    private val closeOpeningAdmission: ((Long) -> Long?)? = null,
    private val typedMedia: Boolean = false,
) {
    private data class Seek(val media: Any, val targetMs: Long, val settled: Boolean = false, val confirmed: Boolean = false)
    private data class EffectiveVideo(val quality: VideoQuality, val evidence: RendererEvidence, val range: SetupVideoRange?)
    private data class QualifiedVideo(val processing: EffectiveVideo, val member: EffectiveMediaMember, val range: SetupVideoRange?)
    private data class EffectiveAudio(val format: AudioInputFormat, val evidence: RendererEvidence)

    private val mutableState = MutableStateFlow(PlaybackState(initiallyPlaying))
    val state = mutableState.asStateFlow()
    private val current get() = mutableState.value
    private var player: AttemptPlayer? = player
    private var started = false
    private var finished = false
    private var seek: Seek? = null
    private var waitingForSeekState = false
    private var host: Any? = null
    private var effectiveVideo: EffectiveVideo? = null
    private var qualifiedVideo: QualifiedVideo? = null
    private var effectiveAudio: EffectiveAudio? = null
    private var eventId = 0L
    private val videoMedia = PlaybackMediaDiagnostics(PlaybackLoadRole.VIDEO)
    private val audioMedia = PlaybackMediaDiagnostics(PlaybackLoadRole.AUDIO)
    private val drops = PlaybackRendererDrops()
    private val stalls = PlaybackStalls()
    private val videoHistory = mutableListOf<Pair<Long, RendererInput>>()
    private val videoRangeHistory = mutableListOf<Pair<Long, ObservedVideoRange?>>()
    // Once sample association begins, an asynchronous Renderer callback cannot identify its current epoch.
    private var observedVideoMember = false
    private var videoRangeBoundaryMs = playConfirmedAtMs ?: 0L
    private val audioHistory = mutableListOf<Pair<Long, RendererInput>>()
    private val sessionMedia = Any()
    private var intentBoundaryMs = playConfirmedAtMs ?: 0

    fun receivePlayer(player: AttemptPlayer) {
        checkThread()
        check(this.player == null && !started && !finished)
        this.player = player
    }

    fun prepare() {
        checkThread()
        check(!started && !finished)
        started = true
        try {
            checkNotNull(player).prepare(current.intentPlaying, ::observe)
        } catch (failure: RuntimeException) {
            terminate(PlaybackOutcome.FAILED)
        }
    }

    fun setPlaying(playing: Boolean): Boolean {
        checkThread()
        if (!canChangeIntent()) return false
        if (current.intentPlaying != playing) intentBoundaryMs = elapsedMs()
        val state = if (playing) current else closeStall(current, intentBoundaryMs, interrupted = true)
        publish(state.copy(intentPlaying = playing))
        if (finished || current.intentPlaying != playing) return true
        if (playing && atCommittedEnd(current.engine)) {
            terminate(PlaybackOutcome.SKIPPED_TO_END)
        } else {
            player?.playWhenReady(playing)
        }
        return true
    }

    fun refreshPosition() {
        checkThread()
        if (started && !finished) player?.refreshPosition()
    }

    fun previewSeek(positionMs: Long): Boolean {
        checkThread()
        if (!validSeek(positionMs) || !current.engine.canPlayPause || waitingForSeekState) return false
        val first = current.previewPositionMs == null
        val origin = current.previewOriginMs ?: current.engine.positionMs ?: return false
        if (first) intentBoundaryMs = elapsedMs()
        val state = if (first) closeStall(current, intentBoundaryMs, interrupted = true) else current
        publish(state.copy(previewPositionMs = positionMs, previewOriginMs = origin))
        if (first && current.intentPlaying && current.previewPositionMs != null) player?.playWhenReady(false)
        return true
    }

    fun cancelSeekPreview(): Boolean {
        checkThread()
        if (finished || current.previewPositionMs == null || current.failure != null) return false
        val origin = current.previewOriginMs
        val actual = current.engine.positionMs
        if (origin != null && actual != null && actual != origin && validSeek(origin) && current.engine.canPlayPause)
            return commitSeek(origin)
        publish(current.copy(previewPositionMs = null, previewOriginMs = null))
        if (current.previewPositionMs == null && current.engine.canPlayPause) player?.playWhenReady(current.intentPlaying)
        return true
    }

    fun seekBy(offsetMs: Long): Boolean {
        checkThread()
        val engine = current.engine
        if (current.previewPositionMs != null) return false
        val duration = engine.durationMs?.takeIf { it > 0 } ?: return false
        val currentPosition = seek?.targetMs?.takeIf { waitingForSeekState } ?: engine.positionMs ?: return false
        val position = currentPosition.coerceIn(0, duration)
        return commitSeek(position + offsetMs.coerceIn(-position, duration - position))
    }

    fun commitSeek(positionMs: Long): Boolean {
        checkThread()
        if (!validSeek(positionMs)) return false
        val wasPreviewing = current.previewPositionMs != null
        if (wasPreviewing && !current.engine.canPlayPause) return false
        val committed = Seek(checkNotNull(current.engine.media), positionMs)
        seek = committed
        waitingForSeekState = true
        effectiveAudio = null
        intentBoundaryMs = elapsedMs()
        invalidateMembers()
        publish(closeStall(current, intentBoundaryMs, interrupted = true).copy(
            videoMedia = videoMedia.current, audioMedia = audioMedia.current, videoRange = null,
            engine = current.engine.withoutBuffer(), previewPositionMs = null, previewOriginMs = null,
            committedSeekMs = positionMs, discontinuity = null, positionRevision = current.positionRevision + 1))
        if (seek === committed) player?.seek(positionMs)
        if (wasPreviewing && current.previewPositionMs == null) player?.playWhenReady(current.intentPlaying)
        return true
    }

    fun attachHost(hostIdentity: Any) {
        checkThread()
        if (!finished) host = hostIdentity
    }

    fun hostStopped(hostIdentity: Any, changingConfigurations: Boolean, confirmedDeparture: Boolean) {
        checkThread()
        if (host === hostIdentity && !changingConfigurations && confirmedDeparture) {
            terminate(PlaybackOutcome.INTERRUPTED)
        }
    }

    fun stop() {
        checkThread()
        terminate(PlaybackOutcome.STOPPED)
    }

    fun invalidateContext() {
        checkThread()
        terminate(PlaybackOutcome.INTERRUPTED)
    }

    fun confirmUnrecoverable(failure: PlaybackObservation.Failure) {
        checkThread()
        if (current.failure === failure) terminate(PlaybackOutcome.FAILED, failure)
    }

    private fun canChangeIntent() = started && !finished && current.engine.canPlayPause &&
        current.previewPositionMs == null && current.failure == null

    private fun validSeek(positionMs: Long): Boolean {
        val engine = current.engine
        return started && !finished && current.failure == null && engine.canSeek && engine.media != null &&
            engine.durationMs?.let { it > 0 && positionMs in 0..it } == true
    }

    private fun observe(observation: PlaybackObservation) {
        checkThread()
        if (!started || finished) return
        when (observation) {
            is PlaybackObservation.State -> observeState(observation.value)
            is PlaybackObservation.Frame -> observeFrame(observation)
            is PlaybackObservation.Discontinuity -> {
                val pending = seek
                if (observation.media != null && observation.media == current.engine.media) {
                    if (typedMedia && !observation.seek) {
                        // The child stream owns actual reset continuity for each media role.
                        publish(current.copy(discontinuity = observation, positionRevision = current.positionRevision + 1))
                        return
                    }
                    effectiveAudio = null
                    if (observation.seek && pending?.media == observation.media) {
                        val exact = pending.targetMs == observation.positionMs
                        if (exact || observation.seekAdjustment) {
                            seek = pending.copy(settled = true, confirmed = pending.confirmed || exact)
                        }
                    }
                    intentBoundaryMs = elapsedMs()
                    if (!observation.seek) invalidateMembers()
                    publish(closeStall(current, intentBoundaryMs, interrupted = true).copy(discontinuity = observation,
                        videoMedia = videoMedia.current, audioMedia = audioMedia.current,
                        videoRange = current.videoRange.takeIf { observation.seek && !waitingForSeekState },
                        positionRevision = current.positionRevision + 1))
                }
            }
            is PlaybackObservation.Failure -> publish(current.copy(failure = observation))
            PlaybackObservation.FailureCleared -> publish(current.copy(failure = null))
            is PlaybackObservation.Input -> if (observation.video) observeVideo(observation) else observeAudio(observation)
            PlaybackObservation.VideoContinuityLost -> {
                effectiveVideo = null
                publish(current.copy(videoInput = null, videoInputAtMs = null,
                    videoRange = current.videoRange.takeIf { observedVideoMember }))
            }
            PlaybackObservation.AudioContinuityLost -> {
                effectiveAudio = null
                publish(current.copy(audioInput = null, audioInputAtMs = null))
            }
            is PlaybackObservation.EngineIntent -> publish(current.copy(engineIntent = observation))
            is PlaybackObservation.Member -> observeMember(observation)
            is PlaybackObservation.Segment -> {
                val receiver = if (observation.member.video) videoMedia else audioMedia
                receiver.segment(observation.member, observation.segment, observation.transfer, observation.receivedAtMs)
                publish(current.copy(videoMedia = videoMedia.current, audioMedia = audioMedia.current))
            }
            is PlaybackObservation.Counter -> {
                if (observation.atMs >= (playConfirmedAtMs ?: 0)) {
                    drops.receive(observation.id, observation.phase, observation.atMs, observation.droppedFrames)
                    publish(current.copy(droppedFrames = drops.live(observation.atMs)))
                }
            }
            is PlaybackObservation.Stall -> observeStall(observation.evidence)
        }
    }

    private fun invalidateMembers() {
        videoMedia.invalidate()
        audioMedia.invalidate()
        videoRangeBoundaryMs = elapsedMs()
        if (typedMedia) observedVideoMember = true
    }

    private fun observeMember(observed: PlaybackObservation.Member) {
        if (current.engine.media?.let { it != observed.media } == true ||
            observed.value?.atMs?.let { it < (playConfirmedAtMs ?: 0) } == true) return
        val receiver = if (observed.video) videoMedia else audioMedia
        val previousMember = receiver.current.member
        val previousBoundary = receiver.boundary
        val change = receiver.receive(observed.epoch, observed.value)
        var state = current.copy(videoMedia = videoMedia.current, audioMedia = audioMedia.current)
        if (observed.video && typedMedia) {
            val member = receiver.current.member
            if (member != previousMember || receiver.boundary > previousBoundary) {
                observedVideoMember = true
                val validMember = member?.takeIf { it.atMs >= videoRangeBoundaryMs }
                val range = validMember?.observedVideoRange()
                if (validMember != null) videoRangeHistory.add(validMember.detailsAtMs to range)
                state = state.copy(videoRange = range)
            }
            state = state.receiveQualifiedVideo()
        }
        if (!observed.video && change != null) {
            val (previous, member) = change
            state = state.withEvent(observed.media, null, PlaybackEvent.Occurrence.SampleRead(member.atMs),
                PlaybackEvent.Detail.AudioTrackChanged(previous, member))
        }
        publish(state)
    }

    private fun observeStall(stall: PlaybackStall) {
        val frame = current.firstFrame?.renderedAtMs ?: return
        if (stall.media != current.engine.media || stall.startedAtMs < frame || stall.startedAtMs <= intentBoundaryMs ||
            !current.intentPlaying || !current.engine.playWhenReady || current.engine.suppression != 0 ||
            current.previewPositionMs != null || waitingForSeekState || current.failure != null) return
        if (stalls.receive(stall)) publish(current.withStall(stall, stall.confirmedThroughMs, interrupted = false, ongoing = true))
    }

    private fun closeStall(state: PlaybackState, atMs: Long, interrupted: Boolean): PlaybackState {
        val closure = stalls.close(atMs, interrupted) ?: return state
        val (stall, cut) = closure
        return state.withStall(stall, atMs, interrupted = cut, ongoing = false)
    }

    private fun PlaybackState.withStall(stall: PlaybackStall, atMs: Long, interrupted: Boolean, ongoing: Boolean): PlaybackState {
        val occurrence = PlaybackEvent.Occurrence.Rebuffering(stall.startedAtMs, atMs)
        val detail = PlaybackEvent.Detail.Rebuffered(stall.confirmedThroughMs - stall.startedAtMs, interrupted, ongoing)
        val existing = events.firstOrNull {
            it.media == stall.media && (it.occurrence as? PlaybackEvent.Occurrence.Rebuffering)?.startedAtMs == stall.startedAtMs
        }
        val state = if (existing == null) withEvent(stall.media, null, occurrence, detail)
            else copy(events = events.map { if (it === existing) it.copy(occurrence = occurrence, detail = detail) else it })
        return state.withStallFacts(atMs)
    }

    private fun PlaybackState.withStallFacts(atMs: Long) = copy(
        rebufferingCount = experienceCount(false, stalls.countAt(atMs), ReportSource.PLAYING_INTENT),
        rebufferingDuration = experienceCount(false, stalls.durationAt(atMs) * 1_000, ReportSource.PLAYING_INTENT))

    private fun observeFrame(frame: PlaybackObservation.Frame) {
        if (current.firstFrame != null) return
        val evidence = frame.evidence
        if (evidence != null && current.engine.media?.let { it != evidence.media } == true) return
        var state = current.copy(firstFrame = frame)
        if (evidence != null) {
            val rendered = frame.renderedAtMs?.takeIf { it in 0..evidence.receivedAtMs }
            val startup = playConfirmedAtMs?.let { start ->
                rendered?.takeIf { it in start..evidence.receivedAtMs }?.minus(start)
            }
            // The renderer supplies the render time independently of the frame's media position.
            state = state.withEvent(evidence.media, null, PlaybackEvent.Occurrence.FirstFrame(rendered, evidence),
                PlaybackEvent.Detail.Started(startup))
        }
        publish(state)
    }

    private fun observeVideo(input: PlaybackObservation.Input) {
        val evidence = input.evidence
        if (evidence != null && (current.engine.media?.let { it != evidence.media } == true ||
                current.videoInputAtMs?.let { evidence.receivedAtMs < it } == true)) return
        if (evidence != null && input.format != null) videoHistory.add(evidence.receivedAtMs to input.format)
        var state = current.copy(videoInput = input.format, videoInputAtMs = evidence?.receivedAtMs)
        val colour = input.format?.videoColour ?: input.format?.let { VideoColourEvidence(it.mimeType, it.codecs) }
        val classification = colour?.let(::classifyVideoRange)
        val inputRange = classification?.range?.takeUnless { it == SetupVideoRange.UNKNOWN }
        if (!observedVideoMember && !waitingForSeekState) {
            val range = classification?.let { ObservedVideoRange(it, ReportSource.RENDERER_INPUT) }
            if (input.format != null && evidence != null && evidence.receivedAtMs >= videoRangeBoundaryMs)
                videoRangeHistory.add(evidence.receivedAtMs to range)
            state = state.copy(videoRange = range)
        }
        val quality = input.format?.videoQuality()
        val previous = effectiveVideo
        effectiveVideo = if (quality != null && evidence != null) EffectiveVideo(quality, evidence, inputRange) else null
        if (!typedMedia && previous != null && quality != null && evidence != null &&
            previous.evidence.media == evidence.media && previous.evidence.period == evidence.period
        ) {
            val knownRanges = previous.range != null && inputRange != null
            if (previous.quality != quality || knownRanges && previous.range != inputRange) {
                state = state.withEvent(evidence.media, null, PlaybackEvent.Occurrence.RendererInput(evidence),
                    PlaybackEvent.Detail.QualityChanged(previous.quality, quality, previous.evidence,
                        previous.range.takeIf { knownRanges }, inputRange.takeIf { knownRanges }))
            }
        }
        publish(if (typedMedia) state.receiveQualifiedVideo() else state)
    }

    private fun PlaybackState.receiveQualifiedVideo(): PlaybackState {
        val member = videoMedia.member?.takeIf { it.atMs >= videoRangeBoundaryMs } ?: return this
        val quality = member.nativeVideoQuality ?: return this
        val processing = effectiveVideo?.takeIf { it.quality == quality } ?: return this
        val previous = qualifiedVideo
        val observedRange = videoRange?.classification?.range?.takeUnless { it == SetupVideoRange.UNKNOWN }
        // Retain the last observed range only within the same consumed window.
        val range = observedRange ?: previous?.range.takeIf { member.sameWindow(previous?.member) }
        qualifiedVideo = QualifiedVideo(processing, member, range)
        if (previous == null || previous.processing.evidence.media != processing.evidence.media ||
            previous.processing.evidence.period != processing.evidence.period
        ) return this
        val knownRanges = previous.range != null && range != null
        val rangeChanged = knownRanges && previous.range != range && previous.member.rendition != member.rendition
        val qualityChanged = previous.processing.quality != quality
        if (!qualityChanged && !rangeChanged) return this
        // HDR comparisons are qualified by the actual consumed member, including when dimensions match.
        val occurrence = if (knownRanges) PlaybackEvent.Occurrence.SampleRead(
            maxOf(member.detailsAtMs, processing.evidence.receivedAtMs))
        else PlaybackEvent.Occurrence.RendererInput(processing.evidence)
        return withEvent(processing.evidence.media, null, occurrence,
            PlaybackEvent.Detail.QualityChanged(previous.processing.quality, quality, previous.processing.evidence,
                previous.range.takeIf { knownRanges }, range.takeIf { knownRanges }))
    }

    private fun observeAudio(input: PlaybackObservation.Input) {
        val evidence = input.evidence
        val previous = effectiveAudio
        if (evidence != null && (current.engine.media?.let { it != evidence.media } == true ||
                previous?.evidence?.let { evidence.receivedAtMs < it.receivedAtMs } == true)
        ) return
        if (evidence != null && input.format != null) audioHistory.add(evidence.receivedAtMs to input.format)
        var state = current.copy(audioInput = input.format, audioInputAtMs = evidence?.receivedAtMs)
        val format = input.format?.audioInputFormat()
        effectiveAudio = if (format != null && evidence != null && !waitingForSeekState)
            EffectiveAudio(format, evidence) else null
        val observed = effectiveAudio
        if (previous != null && observed != null && previous.evidence.media == observed.evidence.media &&
            previous.evidence.period == observed.evidence.period && observed.format.differsFrom(previous.format)
        ) {
            state = state.withEvent(observed.evidence.media, null, PlaybackEvent.Occurrence.RendererInput(observed.evidence),
                PlaybackEvent.Detail.AudioFormatChanged(previous.format, observed.format, previous.evidence))
        }
        publish(state)
    }

    private fun PlaybackState.withEvent(media: Any, positionMs: Long?, occurrence: PlaybackEvent.Occurrence,
        detail: PlaybackEvent.Detail): PlaybackState =
        copy(events = listOf(PlaybackEvent(++eventId, media, positionMs, occurrence, detail)) + events)

    private fun observeState(engine: EngineState) {
        val previous = current.engine
        val pending = seek
        if (pending != null && (engine.media != pending.media ||
                (engine.phase == EnginePhase.READY && engine.playing && pending.settled && pending.targetMs != engine.durationMs))
        ) {
            seek = null
        }
        val mediaChanged = previous.media != null && previous.media != engine.media
        if (mediaChanged) {
            effectiveVideo = null
            qualifiedVideo = null
            effectiveAudio = null
            invalidateMembers()
        }
        if (mediaChanged || (pending?.settled == true && engine.phase in setOf(EnginePhase.READY, EnginePhase.ENDED))) {
            waitingForSeekState = false
        }
        val invalidPreview = current.previewPositionMs?.let { candidate ->
            mediaChanged || !engine.canSeek || !engine.canPlayPause || engine.durationMs?.let { candidate !in 0..it } != false
        } == true
        val interrupted = mediaChanged || !engine.playWhenReady || engine.suppression != 0
        val state = if (previous.phase == EnginePhase.BUFFERING && (engine.phase != EnginePhase.BUFFERING || interrupted)) {
            closeStall(current, elapsedMs(), interrupted || !engine.playing)
        } else current
        publish(state.copy(engine = if (waitingForSeekState) engine.withoutBuffer() else engine,
            observedPositionAtMs = elapsedMs(),
            committedSeekMs = seek?.targetMs,
            positionRevision = current.positionRevision + if (mediaChanged) 1 else 0,
            previewPositionMs = current.previewPositionMs.takeUnless { invalidPreview },
            previewOriginMs = current.previewOriginMs.takeUnless { invalidPreview },
            videoInput = current.videoInput.takeUnless { mediaChanged },
            audioInput = current.audioInput.takeUnless { mediaChanged },
            videoInputAtMs = current.videoInputAtMs.takeUnless { mediaChanged },
            videoRange = current.videoRange.takeUnless { mediaChanged },
            audioInputAtMs = current.audioInputAtMs.takeUnless { mediaChanged },
            videoMedia = videoMedia.current, audioMedia = audioMedia.current))
        if (invalidPreview && engine.canPlayPause && !finished) player?.playWhenReady(current.intentPlaying)
        if (engine.phase != EnginePhase.ENDED || !current.intentPlaying || current.previewPositionMs != null ||
            engine.suppression != 0 || current.failure != null
        ) return
        if (atCommittedEnd(engine)) {
            terminate(PlaybackOutcome.SKIPPED_TO_END)
        } else if (seek == null && previous.playing && previous.playWhenReady && previous.media == engine.media &&
            engine.media != null && engine.durationMs != null && engine.positionMs != null &&
            engine.positionMs >= engine.durationMs
        ) {
            terminate(PlaybackOutcome.COMPLETED)
        }
    }

    private fun atCommittedEnd(engine: EngineState): Boolean {
        val pending = seek ?: return false
        return pending.confirmed && current.failure == null && engine.suppression == 0 &&
            engine.phase == EnginePhase.ENDED && engine.media == pending.media &&
            engine.durationMs == pending.targetMs && engine.positionMs?.let { it >= pending.targetMs } == true
    }

    private fun publish(state: PlaybackState) {
        val engine = state.engine
        val waiting = when {
            state.terminal != null || state.failure != null || engine.phase != EnginePhase.BUFFERING -> null
            state.previewPositionMs != null || engine.suppression != 0 -> null
            waitingForSeekState -> PlaybackWaiting.UNKNOWN_CAUSE
            !state.intentPlaying || !engine.playWhenReady -> null
            state.firstFrame == null -> PlaybackWaiting.INITIAL
            stalls.waiting -> PlaybackWaiting.PLAYBACK
            else -> PlaybackWaiting.UNKNOWN_CAUSE
        }
        mutableState.value = state.copy(waiting = waiting)
    }

    internal fun terminate(outcome: PlaybackOutcome, confirmedFailure: PlaybackObservation.Failure? = null) {
        checkThread()
        if (finished) return
        finished = true
        val retired = player
        player = null
        val position = try {
            retired?.terminalPositionMs()?.takeIf { it >= 0 }
        } catch (_: RuntimeException) {
            null
        }
        val decidedAt = elapsedMs()
        val utcMs = terminalUtcMs?.invoke()
        var admissionFailed = false
        val earlierCutOff = try {
            if (retired == null) closeOpeningAdmission?.invoke(decidedAt) else retired.closeAdmission(decidedAt)
        } catch (_: RuntimeException) {
            admissionFailed = true
            null
        }
        val cutOff = earlierCutOff?.coerceAtMost(decidedAt) ?: decidedAt
        val terminalPosition = position.takeIf { decidedAt <= cutOff }
        host = null
        seek = null
        waitingForSeekState = false
        val media = current.engine.media
        var state = closeStall(current.copy(events = current.events.mapNotNull { it.atCutOff(cutOff) }),
            cutOff, interrupted = true).withStallFacts(cutOff)
        if (decidedAt <= cutOff) {
            val occurrence = PlaybackEvent.Occurrence.TerminalDecision(decidedAt)
            if (outcome == PlaybackOutcome.COMPLETED && media != null) {
                state = state.withEvent(media, terminalPosition ?: current.engine.positionMs, occurrence, PlaybackEvent.Detail.Completed)
            } else if (outcome == PlaybackOutcome.FAILED && (confirmedFailure != null || playConfirmedAtMs != null)) {
                state = state.withEvent(media ?: sessionMedia, terminalPosition, occurrence, PlaybackEvent.Detail.Error(confirmedFailure?.code))
            }
        }
        effectiveVideo = null
        effectiveAudio = null
        val lastVideo = videoHistory.lastOrNull { it.first <= cutOff }
        val lastAudio = audioHistory.lastOrNull { it.first <= cutOff }
        publish(state.copy(terminal = PlaybackTerminal(outcome, cutOff, utcMs, terminalPosition), previewPositionMs = null,
            previewOriginMs = null, committedSeekMs = null, videoInput = lastVideo?.second, videoInputAtMs = lastVideo?.first,
            audioInput = lastAudio?.second, audioInputAtMs = lastAudio?.first,
            videoRange = videoRangeHistory.lastOrNull { it.first <= cutOff }?.second,
            videoMedia = videoMedia.lastAt(cutOff), audioMedia = audioMedia.lastAt(cutOff),
            droppedFrames = drops.terminal(cutOff, current.engine.phase == EnginePhase.ENDED)))
        videoHistory.clear()
        videoRangeHistory.clear()
        audioHistory.clear()
        videoMedia.retire()
        audioMedia.retire()
        drops.retire()
        val release = try {
            retired?.release()
            if (admissionFailed) PlayerRelease.FAILED else PlayerRelease.RETURNED
        } catch (failure: RuntimeException) {
            PlayerRelease.FAILED
        }
        publish(current.copy(release = release))
    }
}

private fun PlaybackEvent.atCutOff(cutOffMs: Long): PlaybackEvent? {
    if (occurrence.latestPossibleMs <= cutOffMs) return this
    val stall = occurrence as? PlaybackEvent.Occurrence.Rebuffering ?: return null
    val closure = detail as? PlaybackEvent.Detail.Rebuffered ?: return null
    if (stall.startedAtMs > cutOffMs) return null
    return copy(occurrence = stall.copy(latestPossibleMs = cutOffMs),
        detail = closure.copy(lowerBoundMs = minOf(closure.lowerBoundMs, cutOffMs - stall.startedAtMs),
            interrupted = true, ongoing = false))
}

private fun EngineState.withoutBuffer() = copy(bufferedPositionMs = null, totalBufferedDurationMs = null)
