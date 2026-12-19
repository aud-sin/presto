package io.github.aud_sin.presto.tv.playback

import androidx.media3.common.C
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.ui.playbackReportNumber
import java.util.Locale
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.parseHlsManifest
import okhttp3.HttpUrl.Companion.toHttpUrl
import io.github.aud_sin.presto.tv.network.LocalLinkDetails
import io.github.aud_sin.presto.tv.network.LocalPrivateDns
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportJson
import io.github.aud_sin.presto.tv.playback.history.ReportContent
import io.github.aud_sin.presto.tv.playback.history.ReportEventKind
import io.github.aud_sin.presto.tv.playback.history.ReportField
import io.github.aud_sin.presto.tv.playback.history.ReportSource
import io.github.aud_sin.presto.tv.playback.history.ReportState
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange
import io.github.aud_sin.presto.tv.playback.history.ReportValue
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test fun rangeFollowsConsumedIdentityEvenWhenResolutionAndRendererCallbacksLag() {
        val runtime = Runtime(earlierCutOff = 185, typedMedia = true)
        val period = Any()
        fun renderer(at: Long, mime: String, codecs: String? = null) = runtime.emit(PlaybackObservation.Input(true,
            RendererInput(mime, codecs, 3840, 2160, null), RendererEvidence(runtime.media, period, at)))
        renderer(115, "video/dolby-vision", "dvh1.08.06")
        assertEquals(SetupVideoRange.DOLBY_VISION, runtime.state.videoRange?.classification?.range)
        val dv = EffectiveMediaMember(true, 1, 1, 1, 120, 4, null, null, null, null,
            nativeVideoQuality = VideoQuality(3840, 2160),
            videoDeclaration = VideoRangeDeclaration(supplementalCodecs = listOf("dvh1.08.06/db4h"), videoRange = "PQ"))
        runtime.member(dv)
        assertEquals(8, runtime.state.videoRange?.classification?.profile)
        val plus = dv.copy(rendition = 2, origin = 2, atMs = 140, detailsAtMs = 140, declaration = 5,
            videoDeclaration = VideoRangeDeclaration(supplementalCodecs = listOf("hvc1.2.4.L153.B0/cdm4"), videoRange = "PQ"))
        runtime.member(plus)
        renderer(145, "video/dolby-vision", "dvh1.08.06")
        assertEquals(SetupVideoRange.HDR10_PLUS, runtime.state.videoRange?.classification?.range)
        runtime.now = 150
        runtime.emit(PlaybackObservation.State(runtime.state.engine.copy(canSeek = true)))
        assertTrue(runtime.attempt.commitSeek(500))
        assertNull(runtime.state.videoRange)
        runtime.emit(PlaybackObservation.Member(true, runtime.media, 2, null))
        runtime.member(plus)
        assertNull(runtime.state.videoRange)
        val sdr = plus.copy(epoch = 3, rendition = 3, atMs = 170, detailsAtMs = 170, declaration = 6,
            videoDeclaration = VideoRangeDeclaration(videoRange = "SDR"))
        runtime.member(sdr)
        assertEquals(SetupVideoRange.SDR, runtime.state.videoRange?.classification?.range)
        renderer(175, "video/hevc")
        assertEquals(SetupVideoRange.SDR, runtime.state.videoRange?.classification?.range)
        runtime.member(dv.copy(epoch = 4, atMs = 190, detailsAtMs = 190))
        runtime.now = 200
        runtime.attempt.stop()
        val binding = PlaybackNetworkBinding(Any(), LocalLinkDetails(null, emptyList(), emptyList(),
            LocalPrivateDns(null), emptyList()), CurrentNetworkDns)
        val report = sealFormalReport(UUID.randomUUID(), 100, ReportContent("Programme", "Preview", null, null),
            runtime.state, null, binding)
        val range = report.facts.getValue(ReportField.VIDEO_DYNAMIC_RANGE)
        assertEquals(ReportValue.Text("SDR"), range.value)
        assertEquals(ReportSource.ORIGINAL_DECLARATION, range.source)
        assertEquals(3L, range.association)
        assertEquals(ReportState.UNKNOWN, report.facts.getValue(ReportField.VIDEO_PROFILE).state)
        val transitions = report.events.filter { it.kind == ReportEventKind.VIDEO_QUALITY_CHANGED }
        assertEquals(listOf("3840×2160 · Dolby Vision", "3840×2160 · HDR10+"), transitions.map { it.previous })
        assertEquals(listOf("3840×2160 · HDR10+", "3840×2160 · SDR"), transitions.map { it.current })
        assertTrue(transitions.all { it.source == ReportSource.LOGICAL_MEDIA })
        assertEquals(report.facts, PlaybackReportJson.decode(PlaybackReportJson.encode(report)).facts)
    }

    @Test fun changedAudioQualifiesTheUniqueOriginalVideoDeclarationWithoutResettingItsWindow() {
        val manifest = parseHlsManifest("""
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="English",URI="audio-aac.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="dolby",NAME="English",URI="audio-dolby.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="other",NAME="English",URI="audio-other.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=900000,AVERAGE-BANDWIDTH=700000,RESOLUTION=1920x1080,CODECS="hvc1.2.4.L153.B0,mp4a.40.2",VIDEO-RANGE=PQ,AUDIO="aac"
            video.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,AVERAGE-BANDWIDTH=1000000,RESOLUTION=1920x1080,CODECS="hvc1.2.4.L153.B0,ec-3",VIDEO-RANGE=PQ,AUDIO="dolby"
            video.m3u8
        """.trimIndent(), "https://fixture.apple.com/master.m3u8".toHttpUrl())
        val rows = manifest.variants
        val member = EffectiveMediaMember(true, 1, 1, 1, 120, null, null, null, null, null)
        val initially = member.withVideoDeclaration(manifest, rows, null, 120)
        assertNull(initially.averageBps)
        val aac = initially.withVideoDeclaration(manifest, rows, manifest.audio.first().ordinal, 130)
        assertEquals(700_000L, aac.averageBps)
        assertEquals(900_000L, aac.peakBps)
        assertEquals(rows.first().ordinal, aac.declaration)
        val dolby = aac.withVideoDeclaration(manifest, rows, manifest.audio[1].ordinal, 140)
        assertEquals(1_000_000L, dolby.averageBps)
        assertEquals(1_200_000L, dolby.peakBps)
        assertEquals(rows[1].ordinal, dolby.declaration)
        assertTrue(aac.sameWindow(dolby))
        val unknown = dolby.withVideoDeclaration(manifest, rows, manifest.audio[2].ordinal, 150)
        assertNull(unknown.averageBps)
        assertNull(unknown.peakBps)
        assertNull(unknown.declaration)
        assertEquals(SetupVideoRange.PQ, classifyVideoRange(requireNotNull(dolby.videoDeclaration)).range)
        val runtime = Runtime(typedMedia = true)
        runtime.member(initially)
        runtime.member(aac)
        runtime.member(dolby)
        runtime.member(unknown)
        assertNull(runtime.state.videoMedia.member?.averageBps)
        runtime.now = 160
        runtime.attempt.stop()
        assertEquals(1_000_000L, runtime.state.videoMedia.member?.averageBps)
    }

    @Test fun oneEventCombinesResolutionAndRangeAndIgnoresSameMemberEvidenceRefinement() {
        val runtime = Runtime(typedMedia = true)
        val period = Any()
        fun renderer(width: Int, height: Int, at: Long) = runtime.emit(PlaybackObservation.Input(true,
            RendererInput("video/hevc", null, width, height, null), RendererEvidence(runtime.media, period, at)))
        val original = EffectiveMediaMember(true, 1, 1, 1, 120, 4, null, null, null, null,
            nativeVideoQuality = VideoQuality(3840, 2160), videoDeclaration = VideoRangeDeclaration(videoRange = "PQ"))
        runtime.member(original)
        renderer(3840, 2160, 121)
        runtime.member(original.copy(detailsAtMs = 130, consumedVideoColour = VideoColourEvidence(
            bt2020 = true, transfer = VideoTransfer.PQ, lumaBitDepth = 10, staticHdrMetadata = true)))
        assertTrue(runtime.state.events.isEmpty())
        runtime.member(original.copy(epoch = 2, rendition = 2, nativeVideoQuality = VideoQuality(1920, 1080),
            atMs = 140, detailsAtMs = 140, videoDeclaration = VideoRangeDeclaration(videoRange = "SDR")))
        assertTrue(runtime.state.events.isEmpty())
        renderer(1920, 1080, 150)
        val event = runtime.state.events.single()
        val detail = event.detail as PlaybackEvent.Detail.QualityChanged
        assertEquals(SetupVideoRange.HDR10, detail.previousRange)
        assertEquals(SetupVideoRange.SDR, detail.currentRange)
        assertEquals(3840, detail.previous.width)
        assertEquals(1920, detail.current.width)
        assertEquals(PlaybackEvent.Occurrence.SampleRead(150), event.occurrence)
    }

    @Test fun reportPreservesDolbyProfileAndItsDeclarationAssociationAfterInvalidation() {
        val runtime = Runtime(typedMedia = true)
        val member = EffectiveMediaMember(true, 1, 9, 2, 120, 4, null, null, null, null,
            videoDeclaration = VideoRangeDeclaration(supplementalCodecs = listOf("dav1.10.08"), videoRange = "PQ"),
            consumedVideoColour = VideoColourEvidence(transfer = VideoTransfer.PQ))
        runtime.member(member)
        runtime.emit(PlaybackObservation.Member(true, runtime.media, 2, null))
        assertNull(runtime.state.videoRange)
        runtime.now = 150
        runtime.attempt.stop()
        val binding = PlaybackNetworkBinding(Any(), LocalLinkDetails(null, emptyList(), emptyList(),
            LocalPrivateDns(null), emptyList()), CurrentNetworkDns)
        val report = sealFormalReport(UUID.randomUUID(), 100, ReportContent("Programme", "Preview", null, null),
            runtime.state, null, binding)
        val profile = report.facts.getValue(ReportField.VIDEO_PROFILE)
        assertEquals(ReportValue.Text("Profile 10"), profile.value)
        assertEquals(ReportSource.ORIGINAL_DECLARATION, profile.source)
        assertEquals(9L, profile.association)
        assertEquals(ReportValue.Text("Dolby Vision"), report.facts.getValue(ReportField.VIDEO_DYNAMIC_RANGE).value)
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
