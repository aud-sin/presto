package io.github.aud_sin.presto.tv.playback

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.TrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import io.github.aud_sin.presto.tv.BuildConfig
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence
import io.github.aud_sin.presto.tv.playback.setup.ExactMediaSelection
import io.github.aud_sin.presto.tv.playback.setup.PlaybackMediaPolicy
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class PlaybackPresentation internal constructor(
    val player: StateFlow<Player?>,
)

internal interface NativePlaybackObservation {
    fun trackSelector(context: Context): TrackSelector? = null
    val memberPeriods: NativeHlsPeriodObservation? get() = null
    fun constructed(player: ExoPlayer, presentation: Player, builderMeter: DefaultBandwidthMeter,
        transport: PlaybackSessionTransport)
    fun releasing()
    fun released(released: Boolean, presentationDetached: Boolean)
}

/** Created for a confirmed attempt with an explicitly supplied HLS source. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class NativePlaybackAttempt private constructor(
    val attempt: PlaybackAttempt,
    val presentation: PlaybackPresentation,
    private val transport: PlaybackSessionTransport,
    val playbackWorker: Thread?,
    private val nativeMembers: NativeHlsMemberSource?,
    private val exact: NativeExactSelection?,
    private val requestReselection: (() -> Unit)?,
    val subtitles: NativeSubtitles?,
    private val nativeChoices: NativeTrackChoices?,
) {
    val networkEvidence get() = transport.evidence
    val exactSelection get() = exact?.state
    val runtimeSelection get() = exact?.selection ?: nativeChoices?.selection

    fun selectionVideoOption(policy: PlaybackMediaPolicy) = nativeChoices?.videoOption(policy)
        ?: exact?.options(policy)?.video?.firstOrNull { it.request == policy.video }

    fun selectionAutomaticVideo(policy: PlaybackMediaPolicy) = exact?.options(policy)?.automatic
        ?: checkNotNull(nativeChoices).automaticVideo

    fun selectionVideoOptions(policy: PlaybackMediaPolicy) = exact?.options(policy)?.video
        ?: checkNotNull(nativeChoices).videoOptions(policy)

    fun selectionAudioOptions(policy: PlaybackMediaPolicy) = exact?.options(policy)?.audio
        ?: checkNotNull(nativeChoices).audioOptions(policy)
    fun selectionId(policy: PlaybackMediaPolicy): Int = exact?.id(policy) ?: checkNotNull(nativeChoices).id(policy)

    fun confirmSelection(policy: PlaybackMediaPolicy, revision: Long): Boolean {
        checkMainLooper()
        if (attempt.state.value.let { it.terminal != null || it.failure != null || it.firstFrame == null }) return false
        nativeChoices?.let { return it.confirm(policy, revision) }
        if (exact?.confirm(policy, revision) != true) return false
        requestReselection?.invoke()
        return true
    }

    fun downloadSpeed(): PlaybackDownloadSpeed = transport.downloadSpeed().also { window ->
        if (BuildConfig.DEBUG && exactSelection != null && window is PlaybackDownloadSpeed.Measured && window.mbps > 0) {
            Log.i("PrestoFormal", "mediaDownloadMbps=${window.mbps} startNanos=${window.startNanos} endNanos=${window.endNanos}")
        }
    }

    /** Playback-thread provenance. The selection owner supplies current request and compatibility evidence separately. */
    fun receiveNativeMember(group: TrackGroup, index: Int): NativeHlsMemberAssociation =
        nativeMembers?.receive(group, index) ?: NativeHlsMemberAssociation.Unresolved

    companion object {
        fun create(context: Context, transport: PlaybackSessionTransport, manifest: Uri, meter: DefaultBandwidthMeter,
            initiallyPlaying: Boolean,
            observeRetirement: Boolean = false, preparedMaterial: SetupMaterialEvidence? = null,
            playConfirmedAtMs: Long? = null, observation: NativePlaybackObservation? = null,
            selection: ExactMediaSelection? = null, formalAttempt: PlaybackAttempt? = null,
            logEvidence: ((String) -> Unit)? = null, subtitlePreference: SubtitlePreference = SubtitlePreference.Automatic,
            saveSubtitles: (SubtitlePreference) -> Unit = {}, nativePolicy: PlaybackMediaPolicy? = null): NativePlaybackAttempt {
            checkMainLooper()
            var created: ExoPlayer? = null
            try {
                require(selection == null || (selection.material === preparedMaterial && observation == null))
                val formalStalls = formalAttempt?.let {
                    if (nativePolicy == null) NativePlaybackStalls() else {
                        // Leave room for the HLS declarations, network buffers, Artwork and UI on smaller TV heaps.
                        val ceiling = (Runtime.getRuntime().maxMemory() / 4).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        logEvidence?.invoke("nativeSampleBufferCeilingBytes=$ceiling")
                        NativePlaybackStalls(ceiling)
                    }
                }
                val exact = selection?.let {
                    NativeExactSelection(it, transport::isCurrent, transport::mediaOpenCount, formalStalls, logEvidence)
                }
                val main = Handler(Looper.getMainLooper())
                var receiver: NativeAttemptPlayer? = null
                val receiveSegment: ((NativeHlsSegmentEvidence) -> Unit)? = if (formalAttempt != null) {
                    { segment -> main.post { receiver?.receiveSegment(segment) } }
                } else null
                val consumption = nativePolicy?.let {
                    NativeMediaConsumption(checkNotNull(formalStalls)) { video, epoch, member ->
                        main.post { receiver?.receiveMember(video, epoch, member) }
                    }
                }
                val source = transport.createSource(manifest, preparedMaterial, observation?.memberPeriods, exact,
                    selection?.technical.orEmpty(), receiveSegment, logEvidence, consumption)
                val builder = ExoPlayer.Builder(context.applicationContext)
                    .setLooper(Looper.getMainLooper())
                    .setBandwidthMeter(meter)
                    .setWakeMode(C.WAKE_MODE_NONE)
                    .setUsePlatformDiagnostics(false)
                formalStalls?.let(builder::setLoadControl)
                val selector = exact?.let {
                    val memberSource = source as NativeHlsMemberSource
                    it.Selector(context.applicationContext, memberSource, meter).also { selector ->
                        memberSource.associationChanged = selector::revalidateAssociation
                    }
                }
                if (selector != null) builder.setTrackSelector(selector)
                else observation?.trackSelector(context.applicationContext)?.let(builder::setTrackSelector)
                val player = builder.build().also { created = it }
                check(player.applicationLooper === Looper.getMainLooper())
                val subtitles = if (formalAttempt != null) NativeSubtitles(player, subtitlePreference, saveSubtitles) else null
                val nativeChoices = nativePolicy?.let {
                    NativeTrackChoices(player, source as NativeHlsMemberSource, checkNotNull(preparedMaterial), it, logEvidence)
                }
                val native = NativeAttemptPlayer(player, source, transport, observation, formalStalls, logEvidence, subtitles,
                    nativeChoices)
                    .also { receiver = it }
                if (formalAttempt != null) exact?.receiveMember = { video, epoch, member ->
                    main.post { native.receiveMember(video, epoch, member) }
                }
                observation?.constructed(player, checkNotNull(native.presentation.value), meter, transport)
                val attempt = formalAttempt ?: PlaybackAttempt(native, ::checkMainLooper, SystemClock::elapsedRealtime,
                    initiallyPlaying, playConfirmedAtMs)
                return NativePlaybackAttempt(attempt, PlaybackPresentation(native.presentation), transport,
                    if (observeRetirement) player.playbackLooper.thread else null, source as? NativeHlsMemberSource,
                    exact, selector?.let { it::submitConfirmation }, subtitles, nativeChoices).also { formalAttempt?.receivePlayer(native) }
            } catch (failure: Exception) {
                if (formalAttempt == null) transport.close()
                try {
                    created?.let { player ->
                        player.release()
                        check(player.isReleased)
                    }
                } catch (releaseFailure: RuntimeException) {
                    if (formalAttempt != null) throw UnconfirmedPlayerRetirement()
                    throw releaseFailure
                }
                throw failure
            }
        }
    }
}

internal class UnconfirmedPlayerRetirement : IllegalStateException("Playback Player retirement could not be confirmed.")

internal fun checkMainLooper() {
    check(Looper.myLooper() === Looper.getMainLooper()) { "Playback operations require the main looper." }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class NativeAttemptPlayer(private val player: ExoPlayer, private val source: MediaSource,
    private val transport: PlaybackSessionTransport, private val observation: NativePlaybackObservation?,
    private val formalStalls: NativePlaybackStalls?, private val logEvidence: ((String) -> Unit)?,
    private val subtitles: NativeSubtitles?, private val nativeChoices: NativeTrackChoices?) : AttemptPlayer {
    private val picture = PictureBinding(player)
    private val borrowedPlayer = MutableStateFlow<Player?>(picture)
    val presentation = borrowedPlayer.asStateFlow()
    private val window = Timeline.Window()
    private var startedAtMs = 0L
    private var observe: ((PlaybackObservation) -> Unit)? = null
    private val pendingSegments = linkedMapOf<Long, NativeHlsSegmentEvidence>()
    private val pendingCounter = AtomicBoolean()
    private var lastCounterRequestedMs: Long? = null
    private var videoCounters: DecoderCounters? = null
    private var audioCounters: DecoderCounters? = null
    private val main = Handler(Looper.getMainLooper())
    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            receiveStall()
            emit(PlaybackObservation.State(snapshot()))
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            emit(PlaybackObservation.EngineIntent(playWhenReady, reason))
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            val adjusted = reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
            emit(PlaybackObservation.Discontinuity(newPosition.windowUid, newPosition.positionMs, reason,
                reason == Player.DISCONTINUITY_REASON_SEEK || adjusted, seekAdjustment = adjusted))
        }

        override fun onPlayerErrorChanged(error: PlaybackException?) {
            emit(if (error == null) PlaybackObservation.FailureCleared else PlaybackObservation.Failure(error.errorCode))
        }
    }

    private val analytics = object : AnalyticsListener {
        override fun onBandwidthEstimate(eventTime: AnalyticsListener.EventTime, totalLoadTimeMs: Int,
            totalBytesLoaded: Long, bitrateEstimate: Long) {
            if (logEvidence != null && observe != null && isCurrent(eventTime) && totalLoadTimeMs > 0 && totalBytesLoaded > 0) {
                logEvidence.invoke("meterNativeSampleBps=$bitrateEstimate sampleAtMs=${eventTime.realtimeMs} " +
                    "sampleMs=$totalLoadTimeMs nativeSampleBytes=$totalBytesLoaded")
            }
        }

        override fun onLoadStarted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData, retryCount: Int) = load(loadEventInfo, mediaLoadData, PlaybackLoadPhase.STARTED)

        override fun onLoadCompleted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData) = load(loadEventInfo, mediaLoadData, PlaybackLoadPhase.COMPLETED)

        override fun onLoadCanceled(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData) = load(loadEventInfo, mediaLoadData, PlaybackLoadPhase.CANCELLED)

        override fun onLoadError(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo,
            mediaLoadData: MediaLoadData, error: IOException, wasCanceled: Boolean) =
            load(loadEventInfo, mediaLoadData, if (wasCanceled) PlaybackLoadPhase.CANCELLED else PlaybackLoadPhase.FAILED)

        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
            if (!isCurrent(eventTime) || !picture.isCurrentOutput(output)) return
            if (renderTimeMs > 0 && renderTimeMs < picture.boundAtMs) return
            val time = renderTimeMs.takeIf { it in startedAtMs..SystemClock.elapsedRealtime() }
            emit(PlaybackObservation.Frame(time, rendererEvidence(eventTime)))
        }

        override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?) {
            if (!isCurrent(eventTime)) return
            val receipt = rendererEvidence(eventTime)
            if (receipt != null) emit(PlaybackObservation.Input(true, format.rendererInput(video = true), receipt))
            else emit(PlaybackObservation.VideoContinuityLost)
        }

        override fun onAudioInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?) {
            if (!isCurrent(eventTime)) return
            val receipt = rendererEvidence(eventTime)
            if (receipt != null) emit(PlaybackObservation.Input(false, format.rendererInput(video = false), receipt))
            else emit(PlaybackObservation.AudioContinuityLost)
        }

        override fun onVideoEnabled(eventTime: AnalyticsListener.EventTime, counters: DecoderCounters) {
            videoCounters = counters
            if (formalStalls != null) emit(PlaybackObservation.Counter(counters, RendererCounterPhase.ENABLED,
                SystemClock.elapsedRealtime(), null))
        }

        override fun onAudioEnabled(eventTime: AnalyticsListener.EventTime, counters: DecoderCounters) {
            audioCounters = counters
        }

        override fun onVideoDisabled(eventTime: AnalyticsListener.EventTime, counters: DecoderCounters) {
            if (counters !== videoCounters) return
            videoCounters = null
            if (formalStalls != null) {
                counters.ensureUpdated()
                emit(PlaybackObservation.Counter(counters, RendererCounterPhase.DISABLED,
                    SystemClock.elapsedRealtime(), counters.nativeDrops()))
            }
            emit(PlaybackObservation.Input(true, null))
        }

        override fun onAudioDisabled(eventTime: AnalyticsListener.EventTime, counters: DecoderCounters) {
            if (counters !== audioCounters) return
            audioCounters = null
            emit(PlaybackObservation.Input(false, null))
        }
    }

    override fun prepare(playing: Boolean, observe: (PlaybackObservation) -> Unit) {
        checkMainLooper()
        this.observe = observe
        startedAtMs = SystemClock.elapsedRealtime()
        player.addListener(listener)
        player.addAnalyticsListener(analytics)
        player.playWhenReady = playing
        player.setMediaSource(source)
        player.prepare()
    }

    override fun playWhenReady(playing: Boolean) {
        checkMainLooper()
        player.playWhenReady = playing
    }

    override fun seek(positionMs: Long) {
        checkMainLooper()
        player.seekTo(positionMs)
    }

    override fun refreshPosition() {
        checkMainLooper()
        val receive = observe ?: return
        receiveStall()
        receive(PlaybackObservation.State(snapshot()))
        if (formalStalls != null) requestCounter()
    }

    override fun terminalPositionMs(): Long? {
        if (formalStalls == null) return null
        checkMainLooper()
        return snapshot().positionMs
    }

    override fun closeAdmission(cutOffMs: Long) = transport.seal(cutOffMs) ?: transport.evidence.sealedCutOffMs

    override fun release() {
        checkMainLooper()
        subtitles?.close()
        nativeChoices?.close()
        observe = null
        pendingSegments.clear()
        videoCounters = null
        audioCounters = null
        borrowedPlayer.value = null
        try {
            observation?.releasing()
        } finally {
            var detached = false
            try {
                picture.detach()
                detached = true
            } finally {
                try {
                    player.removeListener(listener)
                } finally {
                    try {
                        player.removeAnalyticsListener(analytics)
                    } finally {
                        player.release()
                        if (observation == null) check(player.isReleased)
                        observation?.released(player.isReleased, detached)
                    }
                }
            }
        }
    }

    private fun emit(observation: PlaybackObservation) {
        checkMainLooper()
        observe?.invoke(observation)
    }

    private fun load(info: LoadEventInfo, data: MediaLoadData, phase: PlaybackLoadPhase) {
        transport.evidence.receiveLoad(info, data, phase)
        if (phase == PlaybackLoadPhase.COMPLETED) pendingSegments[info.loadTaskId]?.let(::receiveSegment)
    }

    fun receiveMember(video: Boolean, epoch: Long, member: EffectiveMediaMember?) {
        if (observe == null) return
        val timeline = player.currentTimeline
        // The Stage 6R receiver verifies the bound child Period. The outer timeline namespaces its UID.
        if (timeline.periodCount != 1 || timeline.windowCount != 1) return
        val media = mediaIdentity(timeline, player.currentMediaItemIndex) ?: return
        pendingSegments.values.removeAll { it.member.video == video && !it.member.sameWindow(member) }
        emit(PlaybackObservation.Member(video, media, epoch, member))
    }

    fun receiveSegment(native: NativeHlsSegmentEvidence) {
        if (observe == null) return
        val (scope, transfer) = transport.evidence.ordinarySegment(native.spec, native.loadId, native.composition.role) ?: run {
            if (BuildConfig.DEBUG && native.loadId !in pendingSegments) Log.i("PrestoFormal",
                "segmentUnqualified=original-read-unjoined expectedRole=${native.composition.role} sequence=${native.sequence}")
            if (pendingSegments.size == 64) pendingSegments.remove(pendingSegments.keys.first())
            pendingSegments[native.loadId] = native
            return
        }
        pendingSegments.remove(native.loadId)
        val complete = transfer.completeRange ?: return
        val spec = native.spec
        val extent = when {
            spec.length > 0 && spec.position <= Long.MAX_VALUE - spec.length -> spec.position until spec.position + spec.length
            spec.length == C.LENGTH_UNSET.toLong() && spec.position == 0L -> complete
            else -> return
        }
        val identity = LogicalMediaSegment(native.member.origin.toLong(), native.sequence, native.discontinuity)
        val sample = AssociatedOrdinaryMediaSegment(scope, native.loadId, native.member.rendition, identity,
            extent, native.durationUs, native.composition)
        if (BuildConfig.DEBUG) Log.i("PrestoFormal", "segmentRole=${native.composition.role} sequence=${native.sequence} " +
            "composition=${native.composition} discontinuity=${native.discontinuity} bytes=${transfer.effectiveBytes} durationUs=${native.durationUs} " +
            "completedAtMs=${transfer.completedAtMs} effectiveSinceMs=${native.member.atMs}")
        emit(PlaybackObservation.Segment(native.member, sample, transfer, SystemClock.elapsedRealtime()))
    }

    private fun receiveStall() {
        val witness = formalStalls?.take() ?: return
        val media = currentMedia(witness.period.periodUid) ?: return
        emit(PlaybackObservation.Stall(PlaybackStall(witness.startedAtMs, witness.confirmedThroughMs, media,
            witness.uncertainSelectionCause)))
    }

    private fun requestCounter() {
        val counter = videoCounters?.takeIf { it === player.videoDecoderCounters } ?: return
        val now = SystemClock.elapsedRealtime()
        if (lastCounterRequestedMs?.let { now - it < 1_000L } == true || !pendingCounter.compareAndSet(false, true)) return
        lastCounterRequestedMs = now
        if (!Handler(player.playbackLooper).post {
                val count = counter.nativeDrops()
                val atMs = SystemClock.elapsedRealtime()
                main.post {
                    pendingCounter.set(false)
                    if (counter === videoCounters) emit(PlaybackObservation.Counter(counter, RendererCounterPhase.SAMPLE, atMs, count))
                }
            }) pendingCounter.set(false)
    }

    private fun currentMedia(period: Any): Any? {
        val timeline = player.currentTimeline
        val index = player.currentPeriodIndex
        if (index !in 0 until timeline.periodCount || timeline.getUidOfPeriod(index) != period) return null
        return mediaIdentity(timeline, player.currentMediaItemIndex)
    }

    private fun isCurrent(eventTime: AnalyticsListener.EventTime): Boolean {
        val expected = mediaIdentity(player.currentTimeline, player.currentMediaItemIndex) ?: return false
        return mediaIdentity(eventTime.timeline, eventTime.windowIndex) == expected
    }

    private fun rendererEvidence(eventTime: AnalyticsListener.EventTime): RendererEvidence? {
        val media = mediaIdentity(eventTime.timeline, eventTime.windowIndex) ?: return null
        val period = eventTime.mediaPeriodId ?: return null
        if (period != eventTime.currentMediaPeriodId) return null
        // The collector constructs EventTime on delivery. Its times cannot timestamp the format change.
        return RendererEvidence(media, period, SystemClock.elapsedRealtime())
    }

    private fun mediaIdentity(timeline: Timeline, index: Int): Any? =
        if (index in 0 until timeline.windowCount) timeline.getWindow(index, window).uid else null

    private fun snapshot(): EngineState {
        val phase = when (player.playbackState) {
            Player.STATE_BUFFERING -> EnginePhase.BUFFERING
            Player.STATE_READY -> EnginePhase.READY
            Player.STATE_ENDED -> EnginePhase.ENDED
            else -> EnginePhase.IDLE
        }
        val media = mediaIdentity(player.currentTimeline, player.currentMediaItemIndex)
        return EngineState(
            phase = phase,
            playing = player.isPlaying,
            playWhenReady = player.playWhenReady,
            suppression = player.playbackSuppressionReason,
            loading = player.isLoading,
            canPlayPause = player.isCommandAvailable(Player.COMMAND_PLAY_PAUSE),
            canSeek = player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) &&
                player.isCurrentMediaItemSeekable && !player.isCurrentMediaItemDynamic,
            positionMs = player.currentPosition.takeIf { media != null && it >= 0 },
            durationMs = player.duration.takeIf { media != null && it >= 0 },
            bufferedPositionMs = player.bufferedPosition.takeIf { media != null && it >= 0 },
            media = media,
            totalBufferedDurationMs = player.totalBufferedDuration.takeIf { media != null && it >= 0 },
        )
    }
}

// The pinned renderer already includes eligible dropped input in this aggregate. Skips have separate counters.
private fun DecoderCounters.nativeDrops(): Long? = droppedBufferCount.toLong().takeIf { it >= 0 }

/** Uses the format carried by this Load and joins only through its original DataSpec. */
internal fun PlaybackTransportEvidence.receiveLoad(info: LoadEventInfo, data: MediaLoadData, phase: PlaybackLoadPhase) {
    val role = playbackLoadRole(data.dataType, data.trackType, data.trackFormat?.codecs, data.trackFormat?.sampleMimeType)
    val mediaTime = if (data.mediaStartTimeMs >= 0 && data.mediaEndTimeMs > data.mediaStartTimeMs)
        data.mediaStartTimeMs until data.mediaEndTimeMs else null
    load(info.dataSpec, PlaybackLoadResult(info.loadTaskId, role, phase, info.elapsedRealtimeMs, mediaTime))
}

internal fun playbackLoadRole(dataType: Int, trackType: Int, codecs: String?, sampleMimeType: String?): PlaybackLoadRole {
    if (dataType == C.DATA_TYPE_MEDIA_INITIALIZATION) return PlaybackLoadRole.INITIALISATION
    if (dataType == C.DATA_TYPE_MANIFEST) return PlaybackLoadRole.PLAYLIST
    if (dataType != C.DATA_TYPE_MEDIA) return PlaybackLoadRole.OTHER
    val codecTypes = codecs?.split(',')?.mapNotNull(MimeTypes::getMediaMimeType).orEmpty()
    val videoCodec = codecTypes.any(MimeTypes::isVideo)
    val videoSample = MimeTypes.isVideo(sampleMimeType)
    val audioSample = MimeTypes.isAudio(sampleMimeType)
    val audioCodec = codecTypes.any(MimeTypes::isAudio)
    if (trackType == C.TRACK_TYPE_AUDIO) {
        return if (videoCodec || videoSample) PlaybackLoadRole.UNKNOWN else PlaybackLoadRole.AUDIO
    }
    if (trackType == C.TRACK_TYPE_TEXT && !videoCodec && !videoSample && !audioCodec && !audioSample) {
        return PlaybackLoadRole.OTHER
    }
    if (trackType == C.TRACK_TYPE_DEFAULT && audioSample && audioCodec && !videoCodec) return PlaybackLoadRole.AUDIO
    if (trackType != C.TRACK_TYPE_VIDEO && trackType != C.TRACK_TYPE_DEFAULT && trackType != C.TRACK_TYPE_UNKNOWN) {
        return PlaybackLoadRole.UNKNOWN
    }
    return when {
        audioSample || (!videoCodec && !videoSample) -> PlaybackLoadRole.UNKNOWN
        trackType == C.TRACK_TYPE_VIDEO && videoCodec && !audioCodec -> PlaybackLoadRole.VIDEO
        else -> PlaybackLoadRole.VIDEO_CONTAINING
    }
}

private fun Format.rendererInput(video: Boolean) = RendererInput(sampleMimeType, codecs,
    width.takeIf { it > 0 }, height.takeIf { it > 0 }, channelCount.takeIf { it > 0 },
    frameRate.takeIf { it.isFinite() && it > 0 }, sampleRate.takeIf { it > 0 }, if (video) videoColourEvidence() else null)

/** The presentation can attach a view while the attempt is valid. The owner detaches it before release. */
@androidx.annotation.OptIn(UnstableApi::class)
private class PictureBinding(private val player: Player) : ForwardingPlayer(player) {
    private var surfaceView: SurfaceView? = null
    private var detached = false
    var boundAtMs = Long.MAX_VALUE
        private set

    override fun setVideoSurfaceView(surfaceView: SurfaceView?) {
        checkMainLooper()
        if (detached) return
        if (this.surfaceView !== surfaceView) {
            this.surfaceView = surfaceView
            boundAtMs = SystemClock.elapsedRealtime()
        }
        super.setVideoSurfaceView(surfaceView)
    }

    override fun clearVideoSurfaceView(surfaceView: SurfaceView?) {
        checkMainLooper()
        if (!detached && this.surfaceView === surfaceView) {
            this.surfaceView = null
            boundAtMs = Long.MAX_VALUE
            super.clearVideoSurfaceView(surfaceView)
        }
    }

    fun isCurrentOutput(output: Any): Boolean = !detached && output is Surface && output.isValid &&
        output === surfaceView?.holder?.surface

    fun detach() {
        detached = true
        val view = surfaceView
        surfaceView = null
        if (view != null) player.clearVideoSurfaceView(view)
    }
}
