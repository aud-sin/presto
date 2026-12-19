package io.github.aud_sin.presto.tv.playback

import androidx.media3.common.C
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.ui.playbackReportNumber
import java.util.Locale
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.network.LocalLinkDetails
import io.github.aud_sin.presto.tv.network.LocalPrivateDns
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportJson
import io.github.aud_sin.presto.tv.playback.history.ReportContent
import io.github.aud_sin.presto.tv.playback.history.ReportEventKind
import io.github.aud_sin.presto.tv.playback.history.ReportField
import io.github.aud_sin.presto.tv.playback.history.ReportState
import io.github.aud_sin.presto.tv.playback.history.ReportValue
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackDirection03Test {
    @Test fun audioTrackTransitionsAreIndependentOfInputFormatAndKeepTheirNativeEpoch() {
        val runtime = Runtime()
        val a = audio(1, 1, 120)
        val b = audio(1, 2, 140)
        runtime.member(a)
        runtime.member(a.copy())
        runtime.member(b)
        runtime.member(a.copy(atMs = 160, detailsAtMs = 160))
        runtime.member(b.copy(atMs = 130, detailsAtMs = 130))
        val changes = runtime.state.events.mapNotNull { it.detail as? PlaybackEvent.Detail.AudioTrackChanged }.asReversed()
        assertEquals(listOf(1L to 2L, 2L to 1L), changes.map { it.previous.rendition to it.current.rendition })
        assertNull(runtime.state.audioInput)
        runtime.emit(PlaybackObservation.Member(false, runtime.media, 2, null))
        runtime.member(b.copy(atMs = 180))
        assertNull(runtime.state.audioMedia.member)
        runtime.member(b.copy(epoch = 3, atMs = 190))
        assertEquals(2L, runtime.state.audioMedia.member?.rendition)
        assertEquals(2, runtime.state.events.count { it.detail is PlaybackEvent.Detail.AudioTrackChanged })
    }

    @Test fun nativeRolesAndBitrateRemainSeparateAcrossAChangeAndUnknownLiveMember() {
        val runtime = Runtime()
        val a = audio(1, 1, 120)
        runtime.member(a)
        runtime.segment(a, 1, 1, 1_000, 1_000_000)
        runtime.segment(a, 2, 1, 1_000, 1_000_000)
        runtime.segment(a.copy(rendition = 2), 3, 3, 2_000, 1_000_000)
        assertNull(runtime.state.audioMedia.bitrateMbps)
        runtime.segment(a, 4, 2, 2_000, 2_000_000)
        runtime.segment(a, 5, 3, 3_000, 1_000_000)
        assertEquals(0.012, checkNotNull(runtime.state.audioMedia.bitrateMbps), 1e-12)
        assertNull(runtime.state.videoMedia.bitrateMbps)
        val video = EffectiveMediaMember(true, 3, 3, 3, 120, 4, null, null, null, null)
        runtime.member(video)
        runtime.segment(video, 6, 1, 1_000, 1_000_000)
        runtime.segment(video, 7, 2, 1_000, 1_000_000)
        runtime.segment(video, 8, 3, 1_000, 1_000_000)
        assertEquals(0.008, checkNotNull(runtime.state.videoMedia.bitrateMbps), 1e-12)
        runtime.emit(PlaybackObservation.Member(false, runtime.media, 2, null))
        assertNull(runtime.state.audioMedia.bitrateMbps)
        runtime.attempt.stop()
        assertEquals(a, runtime.state.audioMedia.member)
        assertEquals(0.012, checkNotNull(runtime.state.audioMedia.bitrateMbps), 1e-12)
    }

    @Test fun qualifiedNativeCompositionsReachLiveAndHistoricalPresentation() {
        val videoTrack = C.TRACK_TYPE_VIDEO
        val audioTrack = C.TRACK_TYPE_AUDIO
        val textTrack = C.TRACK_TYPE_TEXT
        val cases = mapOf(
            setOf(videoTrack) to MediaTrackComposition.VIDEO,
            setOf(videoTrack, textTrack) to MediaTrackComposition.VIDEO_TEXT,
            setOf(videoTrack, audioTrack) to MediaTrackComposition.VIDEO_AUDIO,
            setOf(videoTrack, audioTrack, textTrack) to MediaTrackComposition.VIDEO_AUDIO_TEXT,
        )
        for ((tracks, expected) in cases) {
            val composition = checkNotNull(extractedMediaComposition(tracks))
            assertEquals(expected, composition)
            val combined = audioTrack in tracks
            val field = if (combined) ReportField.VIDEO_AUDIO_BITRATE_BPS else ReportField.VIDEO_BITRATE_BPS
            val label = if (combined) R.string.player_video_audio_bitrate else R.string.player_video_bitrate
            val runtime = Runtime(earlierCutOff = 160)
            val video = EffectiveMediaMember(true, 1, 1, 1, 120, 4, null, null, null, null)
            runtime.member(video)
            runtime.segment(video, 1, 1, 1_000_000, 1_000_000, composition)
            runtime.segment(video, 2, 2, 3_000_000, 2_000_000, composition)
            assertNull(runtime.state.videoMedia.bitrate)
            runtime.segment(video, 3, 3, 2_000_000, 3_000_000, composition)
            assertEquals(8.0, runtime.state.videoMedia.bitrateMbps)
            assertEquals(label, videoBitrateLabel(runtime.state.videoMedia.bitrate?.basis))
            val other = if (combined) MediaTrackComposition.VIDEO else MediaTrackComposition.VIDEO_AUDIO
            runtime.segment(video, 4, 4, 1_000_000, 1_000_000, other)
            assertNull(runtime.state.videoMedia.bitrate)
            assertEquals(R.string.player_video_bitrate, videoBitrateLabel(runtime.state.videoMedia.bitrate?.basis))
            runtime.attempt.stop()
            runtime.segment(video, 5, 5, 1_000_000, 1_000_000, other)
            val binding = PlaybackNetworkBinding(Any(), LocalLinkDetails(null, emptyList(), emptyList(),
                LocalPrivateDns(null), emptyList()), CurrentNetworkDns)
            val report = sealFormalReport(UUID.randomUUID(), 100, ReportContent("Programme", "Preview", null, null),
                runtime.state, null, binding)
            val encoded = PlaybackReportJson.encode(report)
            assertEquals(2, JSONObject(encoded).getInt("schema"))
            val historical = PlaybackReportJson.decode(encoded)
            for (view in listOf(report, historical)) {
                assertEquals(field, view.videoBitrateField)
                assertEquals(setOf(composition), view.videoBitrateTracks)
                val value = checkNotNull(view.facts.getValue(field).value)
                assertEquals(ReportValue.Decimal(8_000_000.0), value)
                assertEquals("8.0", playbackReportNumber(field, value, Locale.UK))
            }
        }
        for (tracks in listOf(emptySet(), setOf(textTrack), setOf(videoTrack, C.TRACK_TYPE_UNKNOWN),
            setOf(videoTrack, textTrack, C.TRACK_TYPE_METADATA), setOf(audioTrack, textTrack))) {
            assertNull(extractedMediaComposition(tracks))
        }
        assertEquals(MediaTrackComposition.AUDIO, extractedMediaComposition(setOf(audioTrack)))
    }

    @Test fun identifiedWaitingIsCountedOnceAndDurationKeepsItsIndependentLowerBound() {
        val runtime = Runtime()
        runtime.frame()
        runtime.now = 200
        runtime.engine(EnginePhase.BUFFERING)
        assertEquals(ReportState.UNKNOWN, runtime.state.rebufferingCount.state)
        runtime.emit(PlaybackObservation.Stall(PlaybackStall(190, 190, runtime.media)))
        val card = runtime.state.events.first().id
        assertEquals(PlaybackEvent.Detail.Rebuffered(0, false, ongoing = true), runtime.state.events.first().detail)
        assertEquals(ReportValue.Whole(1), runtime.state.rebufferingCount.value)
        assertEquals(ReportState.UNKNOWN, runtime.state.rebufferingDuration.state)
        runtime.now = 220
        runtime.emit(PlaybackObservation.Stall(PlaybackStall(190, 215, runtime.media)))
        runtime.emit(PlaybackObservation.Stall(PlaybackStall(190, 215, runtime.media)))
        assertEquals(ReportValue.Whole(25_000), runtime.state.rebufferingDuration.value)
        runtime.now = 230
        runtime.engine(EnginePhase.READY)
        assertEquals(card, runtime.state.events.first().id)
        assertEquals(PlaybackEvent.Detail.Rebuffered(25, false), runtime.state.events.first().detail)
        runtime.now = 240
        runtime.engine(EnginePhase.BUFFERING)
        runtime.emit(PlaybackObservation.Stall(PlaybackStall(235, 237, runtime.media)))
        runtime.attempt.invalidateContext()
        assertEquals(PlaybackEvent.Detail.Rebuffered(2, true), runtime.state.events.first().detail)
        assertEquals(ReportValue.Whole(2), runtime.state.rebufferingCount.value)
        assertEquals(ReportValue.Whole(27_000), runtime.state.rebufferingDuration.value)
    }

    @Test fun uncertainResetWaitingDoesNotEraseAnIndependentQualifiedStall() {
        val runtime = Runtime(typedMedia = true)
        runtime.frame()
        runtime.now = 200
        runtime.engine(EnginePhase.BUFFERING)
        runtime.emit(PlaybackObservation.Stall(PlaybackStall(190, 200, runtime.media, uncertainSelectionCause = true)))
        assertEquals(PlaybackWaiting.UNKNOWN_CAUSE, runtime.state.waiting)
        assertEquals(ReportState.UNKNOWN, runtime.state.rebufferingCount.state)
        runtime.now = 210
        runtime.engine(EnginePhase.READY)
        runtime.now = 240
        runtime.engine(EnginePhase.BUFFERING)
        runtime.emit(PlaybackObservation.Stall(PlaybackStall(220, 240, runtime.media)))
        runtime.emit(PlaybackObservation.Discontinuity(runtime.media, 50, 5, false))
        runtime.now = 250
        runtime.emit(PlaybackObservation.Stall(PlaybackStall(220, 250, runtime.media)))
        assertEquals(PlaybackWaiting.PLAYBACK, runtime.state.waiting)
        runtime.attempt.stop()
        assertEquals(ReportValue.Whole(1), runtime.state.rebufferingCount.value)
        assertEquals(ReportValue.Whole(30_000), runtime.state.rebufferingDuration.value)
    }

    @Test fun formalMediaChangesRequireSamplesAcrossTheNativeSwitch() {
        val runtime = Runtime(typedMedia = true)
        val period = Any()
        fun input(width: Int, height: Int, atMs: Long) = runtime.emit(PlaybackObservation.Input(true,
            RendererInput("video/avc", null, width, height, null), RendererEvidence(runtime.media, period, atMs)))
        val initial = EffectiveMediaMember(true, 1, 1, 1, 120, null, null, null, null, null,
            nativeVideoQuality = VideoQuality(854, 480))
        runtime.member(initial)
        input(854, 480, 121)
        runtime.member(audio(2, 1, 130))
        runtime.emit(PlaybackObservation.Member(true, runtime.media, 3, null))
        runtime.emit(PlaybackObservation.Member(false, runtime.media, 4, null))
        input(1920, 1080, 140)
        assertEquals(emptyList<PlaybackEvent>(), runtime.state.events)
        runtime.member(initial.copy(epoch = 5, rendition = 2, atMs = 150, detailsAtMs = 150,
            nativeVideoQuality = VideoQuality(1920, 1080)))
        runtime.member(audio(6, 2, 151).copy(previousRendition = 1))
        runtime.member(audio(2, 1, 152))
        assertEquals(1, runtime.state.events.count { it.detail is PlaybackEvent.Detail.QualityChanged })
        assertEquals(1, runtime.state.events.count { it.detail is PlaybackEvent.Detail.AudioTrackChanged })
        assertEquals(2L, runtime.state.audioMedia.member?.rendition)
    }

    @Test fun decoderLifetimesKeepNonOverlappingContributionsAndRejectResetsAndLateReceipts() {
        val counter = PlaybackRendererDrops()
        val first = Any()
        val next = Any()
        counter.receive(first, RendererCounterPhase.ENABLED, 10, null)
        assertEquals(ReportState.UNKNOWN, counter.live(10).state)
        counter.receive(first, RendererCounterPhase.SAMPLE, 20, 4)
        counter.receive(first, RendererCounterPhase.SAMPLE, 22, 4)
        assertEquals(ReportState.EXACT, counter.live(22).state)
        assertEquals(ReportState.LOWER_BOUND, counter.terminal(22, false).state)
        counter.receive(first, RendererCounterPhase.DISABLED, 30, 6)
        assertEquals(ReportState.EXACT, counter.terminal(30, true).state)
        counter.receive(next, RendererCounterPhase.ENABLED, 35, null)
        counter.receive(first, RendererCounterPhase.DISABLED, 40, 12)
        counter.receive(next, RendererCounterPhase.SAMPLE, 45, 3)
        counter.receive(next, RendererCounterPhase.SAMPLE, 50, 1)
        counter.receive(next, RendererCounterPhase.DISABLED, 60, 12)
        assertEquals(ReportValue.Whole(9), counter.terminal(60, true).value)
        assertEquals(ReportState.LOWER_BOUND, counter.terminal(60, true).state)
        assertEquals(ReportValue.Whole(6), counter.live(40).value)
    }

    @Test fun terminalReportReceivesDetachedHistoricalFactsAndPreservesSchemaOne() {
        val runtime = Runtime(earlierCutOff = 185)
        runtime.frame()
        val video = EffectiveMediaMember(true, 1, 1, 2, 120, 4, 600_000, 800_000, null, null)
        runtime.member(video)
        runtime.member(audio(2, 1, 130))
        runtime.member(audio(2, 2, 170))
        runtime.emit(PlaybackObservation.Member(true, runtime.media, 3, null))
        runtime.member(video.copy(epoch = 4, atMs = 190, detailsAtMs = 190, declaration = 9, averageBps = 700_000))
        runtime.emit(PlaybackObservation.Input(true, RendererInput("video/avc", null, 854, 480, null),
            RendererEvidence(runtime.media, Any(), 180)))
        runtime.emit(PlaybackObservation.VideoContinuityLost)
        runtime.now = 200
        runtime.attempt.stop()
        val binding = PlaybackNetworkBinding(Any(), LocalLinkDetails(null, emptyList(), emptyList(),
            LocalPrivateDns(null), emptyList()), CurrentNetworkDns)
        val sealed = sealFormalReport(UUID.randomUUID(), 100, ReportContent("Programme", "Preview", null, null),
            runtime.state, null, binding)
        val encoded = PlaybackReportJson.encode(sealed)
        runtime.member(video.copy(epoch = 6, atMs = 210, declaration = 12))
        runtime.attempt.invalidateContext()
        assertEquals(encoded, PlaybackReportJson.encode(sealed))
        assertEquals(ReportValue.Whole(600_000), sealed.facts.getValue(ReportField.VARIANT_AVERAGE_BPS).value)
        assertEquals(ReportValue.Whole(854), sealed.facts.getValue(ReportField.VIDEO_WIDTH).value)
        assertEquals(ReportValue.Text("English #2"), sealed.facts.getValue(ReportField.AUDIO_TRACK).value)
        assertEquals(listOf(ReportEventKind.STARTED, ReportEventKind.AUDIO_TRACK_CHANGED), sealed.events.map { it.kind })
        assertNull(sealed.events.last().positionUs)
        assertNull(sealed.events.last().elapsedUs)
        assertEquals(1, JSONObject(encoded).getInt("schema"))
        val decoded = PlaybackReportJson.decode(encoded)
        assertEquals(sealed.facts, decoded.facts)
        assertEquals(sealed.events, decoded.events)
    }

    private fun audio(epoch: Long, rendition: Long, atMs: Long) = EffectiveMediaMember(false, epoch, rendition,
        rendition.toInt(), atMs, rendition.toInt(), null, null, "English", "en")

    private class Runtime(earlierCutOff: Long? = null, typedMedia: Boolean = false) {
        val media = Any()
        private val scope = PlaybackEvidenceScope(2, null)
        var now = 110L
        private lateinit var observe: (PlaybackObservation) -> Unit
        private val player = object : AttemptPlayer {
            override fun prepare(playing: Boolean, observe: (PlaybackObservation) -> Unit) { this@Runtime.observe = observe }
            override fun playWhenReady(playing: Boolean) = Unit
            override fun seek(positionMs: Long) = Unit
            override fun release() = Unit
            override fun closeAdmission(cutOffMs: Long) = earlierCutOff
        }
        val attempt = PlaybackAttempt(player, {}, { now }, true, 100, typedMedia = typedMedia)
        val state get() = attempt.state.value

        init {
            attempt.prepare()
            engine(EnginePhase.READY)
        }

        fun emit(value: PlaybackObservation) = observe(value)
        fun member(member: EffectiveMediaMember) = emit(PlaybackObservation.Member(member.video, media, member.epoch, member))
        fun frame() = emit(PlaybackObservation.Frame(105, RendererEvidence(media, Any(), 110)))
        fun engine(phase: EnginePhase) = emit(PlaybackObservation.State(EngineState(phase, phase == EnginePhase.READY,
            playWhenReady = true, canPlayPause = true, positionMs = 50, durationMs = 1_000, media = media)))

        fun segment(member: EffectiveMediaMember, load: Long, sequence: Long, bytes: Long, durationUs: Long,
            composition: MediaTrackComposition = if (member.video) MediaTrackComposition.VIDEO else MediaTrackComposition.AUDIO) {
            now = 130 + load * 10
            val range = 0L until bytes
            val role = if (member.video) PlaybackLoadRole.VIDEO else PlaybackLoadRole.AUDIO
            val segment = AssociatedOrdinaryMediaSegment(scope, load, member.rendition, LogicalMediaSegment(1, sequence, 0),
                range, durationUs, composition)
            val transfer = PlaybackTransferObservation(load, role, load, bytes, PlaybackLoadPhase.COMPLETED, load,
                now - 2, null, range, range, now - 1)
            emit(PlaybackObservation.Segment(member, segment, transfer, now))
        }
    }
}
