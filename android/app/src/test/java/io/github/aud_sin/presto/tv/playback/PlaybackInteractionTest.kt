package io.github.aud_sin.presto.tv.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import io.github.aud_sin.presto.tv.measurement.HlsResolution
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.playback.setup.ExactSetupAudio
import io.github.aud_sin.presto.tv.playback.setup.FixedSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.PlaybackMediaPolicy
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoOption
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoRange
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackInteractionTest {
    @Test fun touchControlsReusePlaySeekAndBackContracts() {
        val run = Playing()
        run.ui.systemBack()
        assertEquals(PlaybackRegion.PICTURE, run.overlay.region)
        run.ui.showTouchControls()
        assertEquals(PlaybackRegion.TIMELINE, run.overlay.region)
        run.ui.activateTimeline()
        assertFalse(run.runtime.intentPlaying)
        run.ui.activateTimeline()
        assertTrue(run.runtime.intentPlaying)
        run.ui.touchSeek(0.5f)
        assertEquals(listOf("play:false", "play:true", "seek:60000"), run.player.commands)
        run.ui.systemBack()
        run.ui.systemBack()
        assertEquals(PlaybackOutcome.STOPPED, run.runtime.terminal?.outcome)
    }

    @Test fun touchStopUsesTheExistingTerminalPath() {
        val run = Playing()
        run.ui.systemBack()
        run.ui.touchStop()
        assertNull(run.runtime.terminal)
        run.ui.showTouchControls()
        run.ui.touchStop()
        assertEquals(PlaybackOutcome.STOPPED, run.runtime.terminal?.outcome)
    }

    @Test fun mobileDiagnosticTransportKeepsTheSelectedPageAndHudSetting() {
        val run = Playing()
        run.ui.activateHud()
        run.ui.activateEntry(PlaybackPage.VIDEO)
        run.ui.touchDiagnosticPage(PlaybackPage.NETWORK)

        run.ui.touchPlayPause()
        run.ui.touchSkip(-10)
        run.ui.touchSeek(.5f)
        run.ui.hideTouchControls()

        assertEquals(listOf("play:false", "seek:35000", "seek:60000"), run.player.commands)
        assertEquals(PlaybackRegion.DIAGNOSTICS, run.overlay.region)
        assertEquals(PlaybackPage.NETWORK, run.overlay.page)
        assertTrue(run.overlay.hud)
        assertFalse(run.runtime.intentPlaying)

        run.ui.touchBack()
        assertEquals(PlaybackRegion.ENTRIES, run.overlay.region)
        assertTrue(run.overlay.hud)
        assertNull(run.runtime.terminal)
        assertEquals(0, run.player.releases)
    }

    @Test fun mobileBackDismissesTrackSelectionBeforeEndingAnOpeningAttempt() {
        val run = Playing(firstFrame = false)
        val track = SubtitleChoice.Track(TrackGroup("English",
            Format.Builder().setSampleMimeType(MimeTypes.TEXT_VTT).setLanguage("en").build()), 0)
        run.subtitles = PlaybackSubtitles(listOf(track))
        run.ui.activateCircle(PlaybackCircleIcon.SUBTITLES)
        assertEquals(PlaybackRegion.SELECTOR, run.overlay.region)

        run.ui.touchBack()
        assertEquals(PlaybackRegion.CIRCLES, run.overlay.region)
        assertEquals(PlaybackCircleIcon.SUBTITLES, run.overlay.circle)
        assertNull(run.runtime.terminal)
        assertTrue(run.player.commands.isEmpty())
        assertTrue(run.subtitleCommands.isEmpty())

        run.ui.touchBack()
        assertEquals(PlaybackOutcome.STOPPED, run.runtime.terminal?.outcome)
    }

    @Test fun mobileAutoHideProtectsPauseAndTheVideoTapTogglesControlsWithoutCommands() {
        val run = Playing()
        run.ui.touchPlayPause()
        run.ui.hideTouchControls()
        assertEquals(PlaybackRegion.TIMELINE, run.overlay.region)
        run.ui.touchPicture()
        assertEquals(PlaybackRegion.PICTURE, run.overlay.region)
        run.ui.touchPicture()
        assertEquals(PlaybackRegion.TIMELINE, run.overlay.region)
        assertEquals(listOf("play:false"), run.player.commands)

        run.ui.touchPlayPause()
        run.receive()
        run.ui.hideTouchControls()
        assertEquals(PlaybackRegion.PICTURE, run.overlay.region)
        assertEquals(listOf("play:false", "play:true"), run.player.commands)
    }

    @Test fun mobileStopFromDiagnosticsUsesTheExistingTerminalPath() {
        val run = Playing()
        run.ui.activateEntry(PlaybackPage.EVENTS)
        run.ui.touchStop()
        assertEquals(PlaybackOutcome.STOPPED, run.runtime.terminal?.outcome)
        assertEquals(1, run.player.releases)
    }

    @Test fun videoChoiceOrderIsSharedAcrossPositionAndFocusUpdatesAndRefreshesWithTrackOptions() {
        val automatic = PlaybackMediaPolicy.NativeDefault
        val fixed = List(156) { automatic.copy(video = FixedSetupVideo(HlsLogicalIdentity())) }
        val formats = fixed.mapIndexed { index, policy ->
            policy to SetupVideoOption(policy.video as FixedSetupVideo, HlsResolution(1920, 1080),
                SetupVideoRange.SDR, (index + 1).toULong(), null, null, null)
        }.toMap()
        var lookups = 0
        val run = Playing(selection = RuntimeSelection(automatic, available = (listOf(automatic) + fixed).toSet(), applied = automatic),
            videoOption = { lookups++; formats[it] })

        val choices = run.ui.selectionChoices(run.selection!!, PlaybackCircleIcon.VIDEO)
        assertEquals(listOf(automatic) + fixed.reversed(), choices)
        assertEquals(fixed.size, lookups)
        run.tap(PlaybackKey.UP)
        run.tap(PlaybackKey.LEFT)
        run.tap(PlaybackKey.OK)
        repeat(8) { index ->
            run.receive(position = 1_000L + 200L * index)
            run.tap(PlaybackKey.DOWN)
            assertSame(choices, run.ui.selectionChoices(run.selection!!, PlaybackCircleIcon.VIDEO))
        }
        assertEquals(fixed.reversed()[7], run.overlay.selectionVisit?.focused)
        assertEquals(fixed.size, lookups)

        run.selection = run.selection!!.copy(optionsRevision = 1, applied = null)
        run.ui.observe()
        assertEquals(choices, run.ui.selectionChoices(run.selection!!, PlaybackCircleIcon.VIDEO))
        assertEquals(fixed.size * 2, lookups)
    }

    @Test fun backCancelsNativePreparationWhileTheInitialTimelineIsVisible() {
        val run = Playing(firstFrame = false)
        run.receive(phase = EnginePhase.BUFFERING, position = 0, loading = true)
        assertEquals(PlaybackRegion.TIMELINE, run.overlay.region)
        run.up(run.down(PlaybackKey.BACK), cancelled = true)
        assertNull(run.runtime.terminal)
        run.tap(PlaybackKey.BACK)
        assertEquals(PlaybackOutcome.STOPPED, run.runtime.terminal?.outcome)
        assertNull(run.runtime.firstFrame)
        assertEquals(1, run.player.releases)
    }

    @Test fun subtitleMenuUsesCurrentTracksAndRestoresTheCallingControlWithoutChangingPlayback() {
        val audio = ExactSetupAudio(HlsLogicalIdentity())
        val video = FixedSetupVideo(HlsLogicalIdentity())
        val policy = PlaybackMediaPolicy(video, audio)
        val run = Playing(selection = RuntimeSelection(policy, available = setOf(policy), applied = policy))
        run.tap(PlaybackKey.UP)
        run.tap(PlaybackKey.LEFT)
        assertEquals(PlaybackCircleIcon.HUD, run.overlay.circle)

        val track = SubtitleChoice.Track(TrackGroup("French", Format.Builder().setSampleMimeType(MimeTypes.TEXT_VTT)
            .setLanguage("fr-CA").build()), 0)
        run.subtitles = PlaybackSubtitles(listOf(track))
        run.tap(PlaybackKey.LEFT)
        assertEquals(PlaybackCircleIcon.SUBTITLES, run.overlay.circle)
        run.tap(PlaybackKey.OK)
        assertEquals(SubtitleChoice.Automatic, run.overlay.subtitleVisit?.focused)
        run.tap(PlaybackKey.DOWN)
        run.tap(PlaybackKey.DOWN)
        assertEquals(track, run.overlay.subtitleVisit?.focused)
        assertTrue(run.subtitleCommands.isEmpty())
        val abandoned = requireNotNull(run.overlay.subtitleVisit)
        run.tap(PlaybackKey.BACK)
        assertEquals(PlaybackCircleIcon.SUBTITLES, run.overlay.circle)

        run.tap(PlaybackKey.OK)
        run.ui.confirmSubtitle(track, abandoned)
        assertTrue(run.subtitleCommands.isEmpty())
        run.tap(PlaybackKey.DOWN)
        run.tap(PlaybackKey.OK)
        assertEquals(listOf(SubtitleChoice.Off), run.subtitleCommands)
        run.tap(PlaybackKey.OK)
        assertEquals(SubtitleChoice.Off, run.overlay.subtitleVisit?.focused)
        run.tap(PlaybackKey.DOWN)
        val stale = requireNotNull(run.overlay.subtitleVisit)
        val newer = SubtitleChoice.Track(TrackGroup("English", Format.Builder().setSampleMimeType(MimeTypes.TEXT_VTT)
            .setLanguage("en").build()), 0)
        run.subtitles = PlaybackSubtitles(listOf(newer), SubtitleChoice.Off)
        run.ui.confirmSubtitle(track, stale)
        run.ui.observe()
        assertEquals(SubtitleChoice.Off, run.overlay.subtitleVisit?.focused)
        run.tap(PlaybackKey.DOWN)
        run.tap(PlaybackKey.OK)
        assertEquals(listOf(SubtitleChoice.Off, newer), run.subtitleCommands)
        assertEquals(PlaybackRegion.CIRCLES, run.overlay.region)
        assertEquals(PlaybackCircleIcon.SUBTITLES, run.overlay.circle)
        assertEquals(policy, run.selection?.requested)
        assertTrue(run.player.commands.isEmpty())
        assertEquals(0, run.player.releases)
    }

    @Test fun nativeSubtitleParametersChangeOnlyTextAndAcceptOneSupportedTrack() {
        val audio = TrackGroup("audio", Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build())
        val track = TrackGroup("text", Format.Builder().setSampleMimeType(MimeTypes.TEXT_VTT).setLanguage("en-GB").build())
        val unsupported = TrackGroup("unsupported", Format.Builder().setSampleMimeType(MimeTypes.TEXT_VTT).build())
        val tracks = Tracks(listOf(
            Tracks.Group(audio, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true)),
            Tracks.Group(track, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(false)),
            Tracks.Group(unsupported, false, intArrayOf(C.FORMAT_UNSUPPORTED_TYPE), booleanArrayOf(false)),
        ))
        val choice = tracks.availableSubtitles().single()
        assertEquals(SubtitleChoice.Track(track, 0), choice)
        val audioOverride = TrackSelectionOverride(audio, 0)
        val base = TrackSelectionParameters.Builder().setOverrideForType(audioOverride)
            .setMaxVideoBitrate(4_000_000).setPreferredTextLanguages("fr").setSelectTextByDefault(true).build()
        val explicit = subtitleParameters(base, choice)
        assertEquals(listOf(0), explicit.overrides[track]?.trackIndices)
        val off = subtitleParameters(explicit, SubtitleChoice.Off)
        assertTrue(C.TRACK_TYPE_TEXT in off.disabledTrackTypes)
        assertNull(off.overrides[track])
        val automatic = subtitleParameters(off, SubtitleChoice.Automatic)
        assertFalse(C.TRACK_TYPE_TEXT in automatic.disabledTrackTypes)
        assertFalse(automatic.selectTextByDefault)
        assertTrue(automatic.preferredTextLanguages.isEmpty())
        assertEquals(0, automatic.preferredTextRoleFlags)
        assertEquals(C.SELECTION_FLAG_DEFAULT, automatic.ignoredTextSelectionFlags)
        for (parameters in listOf(explicit, off, automatic)) {
            assertEquals(audioOverride, parameters.overrides[audio])
            assertEquals(base.maxVideoBitrate, parameters.maxVideoBitrate)
        }
    }

    @Test fun selectionFocusAndBackLeaveTheConfirmedPolicyUntouched() {
        val audio = ExactSetupAudio(HlsLogicalIdentity())
        val first = PlaybackMediaPolicy(FixedSetupVideo(HlsLogicalIdentity()), audio)
        val second = PlaybackMediaPolicy(FixedSetupVideo(HlsLogicalIdentity()), audio)
        val run = Playing(selection = RuntimeSelection(first, available = setOf(first, second), applied = first))
        run.tap(PlaybackKey.UP)
        run.tap(PlaybackKey.LEFT)
        run.tap(PlaybackKey.OK)
        run.tap(PlaybackKey.DOWN)
        assertEquals(second, run.overlay.selectionVisit?.focused)
        assertEquals(first, run.selection?.requested)
        val retiredVisit = requireNotNull(run.overlay.selectionVisit)
        run.tap(PlaybackKey.BACK)
        assertEquals(PlaybackCircleIcon.VIDEO, run.overlay.circle)
        assertEquals(first, run.selection?.requested)
        run.tap(PlaybackKey.OK)
        run.tap(PlaybackKey.DOWN)
        run.ui.confirmCandidate(second, retiredVisit)
        assertEquals(first, run.selection?.requested)
        run.tap(PlaybackKey.OK)
        assertEquals(second, run.selection?.requested)
        assertEquals(first, run.selection?.applied)
        assertEquals(1L, run.selection?.revision)
        assertEquals(PlaybackRegion.CIRCLES, run.overlay.region)
        assertTrue(run.player.commands.isEmpty())
    }

    @Test fun recoveryBackOnlyRestoresAnActionablePreviousRequest() {
        val audio = ExactSetupAudio(HlsLogicalIdentity())
        val first = PlaybackMediaPolicy(FixedSetupVideo(HlsLogicalIdentity()), audio)
        val lost = PlaybackMediaPolicy(FixedSetupVideo(HlsLogicalIdentity()), audio)
        val other = PlaybackMediaPolicy(FixedSetupVideo(HlsLogicalIdentity()), audio)
        val run = Playing(selection = RuntimeSelection(lost, previous = first, available = setOf(other), recovery = true))
        run.tap(PlaybackKey.BACK)
        assertEquals(lost, run.selection?.requested)
        assertEquals(PlaybackRegion.RECOVERY, run.overlay.region)
        run.tap(PlaybackKey.OK)
        assertEquals(other, run.overlay.selectionVisit?.focused)
        assertEquals(lost, run.selection?.requested)
        run.tap(PlaybackKey.BACK)
        run.selection = run.selection?.copy(available = setOf(first, other))
        run.tap(PlaybackKey.BACK)
        assertEquals(first, run.selection?.requested)
        assertEquals(PlaybackRegion.CIRCLES, run.overlay.region)
        assertTrue(run.player.commands.isEmpty())
    }

    @Test fun controlsUseTheExistingAttemptAndOnlyOneKeyOwnsANavigationTransition() {
        val run = Playing()
        val down = run.down(PlaybackKey.DOWN)
        run.ui.repeat(down, longPress = true)
        run.up(down)
        assertEquals(PlaybackRegion.ENTRIES, run.overlay.region)
        run.tap(PlaybackKey.DOWN)
        assertEquals(PlaybackRegion.DIAGNOSTICS, run.overlay.region)
        assertEquals(PlaybackPage.OVERVIEW, run.overlay.page)
        run.tap(PlaybackKey.RIGHT)
        run.tap(PlaybackKey.OK)
        assertTrue(run.player.commands.isEmpty())
        assertEquals(PlaybackPage.VIDEO, run.overlay.page)
        run.tap(PlaybackKey.UP)
        assertEquals(PlaybackRegion.ENTRIES, run.overlay.region)
        assertEquals(PlaybackPage.VIDEO, run.overlay.page)
        run.tap(PlaybackKey.OK)
        assertEquals(PlaybackPage.VIDEO, run.overlay.page)
        run.tap(PlaybackKey.BACK)
        assertEquals(PlaybackRegion.ENTRIES, run.overlay.region)
        assertEquals(PlaybackPage.VIDEO, run.overlay.page)
        run.tap(PlaybackKey.UP)
        run.tap(PlaybackKey.OK)
        run.tap(PlaybackKey.OK)
        assertEquals(listOf("play:false", "play:true"), run.player.commands)
        assertEquals(0, run.player.releases)
    }

    @Test fun hudRemainsIndependentAndEachBackMovesOneLayer() {
        val run = Playing()
        run.tap(PlaybackKey.UP)
        assertEquals(PlaybackRegion.CIRCLES, run.overlay.region)
        run.tap(PlaybackKey.OK)
        assertTrue(run.overlay.hud)
        val back = run.down(PlaybackKey.BACK)
        run.ui.repeat(back, true)
        run.up(back)
        assertEquals(PlaybackRegion.PICTURE, run.overlay.region)
        assertTrue(run.overlay.hud)
        assertEquals(0, run.player.releases)
        run.tap(PlaybackKey.DOWN)
        assertEquals(PlaybackRegion.DIAGNOSTICS, run.overlay.region)
        run.tap(PlaybackKey.BACK)
        run.tap(PlaybackKey.BACK)
        run.tap(PlaybackKey.BACK)
        assertEquals(PlaybackOutcome.STOPPED, run.runtime.terminal?.outcome)
        assertEquals(1, run.player.releases)
    }

    @Test fun firstNormalPlaybackWaitsExactlyTwoSecondsAndPassiveUpdatesDoNotExtendIt() {
        val run = Playing()
        assertEquals(2_100L, run.overlay.hideAtMs)
        run.at = 1_999
        run.receive(loading = true)
        assertEquals(2_100L, run.overlay.hideAtMs)
        run.ui.expire(2_100)
        assertEquals(PlaybackRegion.TIMELINE, run.overlay.region)
        run.at = 2_100
        run.ui.expire(2_100)
        assertEquals(PlaybackRegion.PICTURE, run.overlay.region)
        run.tap(PlaybackKey.OK)
        assertFalse(run.runtime.intentPlaying)
        assertEquals(12_100L, run.overlay.hideAtMs)
        run.at = 12_100
        run.ui.expire(12_100)
        assertEquals(PlaybackRegion.PICTURE, run.overlay.region)
        assertFalse(run.runtime.intentPlaying)
    }

    @Test fun genuineWaitingProtectsTheCurrentLayerAndOnlyANewEpisodeRevealsControls() {
        val run = Playing()
        run.receive(phase = EnginePhase.BUFFERING)
        assertNull(run.overlay.hideAtMs)
        run.tap(PlaybackKey.BACK)
        run.receive(phase = EnginePhase.BUFFERING)
        assertEquals(PlaybackRegion.PICTURE, run.overlay.region)
        run.receive()
        assertEquals(PlaybackRegion.PICTURE, run.overlay.region)
        run.receive(phase = EnginePhase.BUFFERING)
        assertEquals(PlaybackRegion.TIMELINE, run.overlay.region)
        run.tap(PlaybackKey.DOWN)
        run.tap(PlaybackKey.DOWN)
        run.receive(phase = EnginePhase.BUFFERING)
        assertEquals(PlaybackRegion.DIAGNOSTICS, run.overlay.region)
        assertNull(run.overlay.hideAtMs)
        run.at = 6_000
        run.receive()
        assertEquals(16_000L, run.overlay.hideAtMs)
    }

    @Test fun validHoldPreventsAutoHidingAndAnOldDeadlineCannotHideTheNewOwner() {
        val run = Playing()
        val key = run.down(PlaybackKey.RIGHT)
        val initial = run.overlay.hideAtMs
        assertNull(initial)
        run.at = 2_500
        run.ui.expire(2_100)
        assertEquals(PlaybackRegion.TIMELINE, run.overlay.region)
        run.up(key, cancelled = true)
        assertEquals(12_500L, run.overlay.hideAtMs)
        assertTrue(run.player.commands.isEmpty())
    }

    @Test fun shortSeeksUseTenSecondsAndAccumulateAcrossPendingSnapshots() {
        val run = Playing()
        run.tap(PlaybackKey.BACK)
        val right = run.down(PlaybackKey.RIGHT)
        run.ui.repeat(right, longPress = false)
        assertTrue(run.player.commands.isEmpty())
        run.up(right)
        run.tap(PlaybackKey.RIGHT)
        run.tap(PlaybackKey.LEFT)
        assertEquals(listOf("seek:55000", "seek:65000", "seek:55000"), run.player.commands)
        assertEquals(45_000L, run.runtime.engine.positionMs)
        assertTrue(run.runtime.intentPlaying)
    }

    @Test fun unavailableDurationStillAllowsIntentAndNeverInventsASeek() {
        val run = Playing()
        run.receive(duration = null)
        run.tap(PlaybackKey.RIGHT)
        val left = run.down(PlaybackKey.LEFT)
        run.ui.repeat(left, true)
        run.up(left, longPress = true)
        assertTrue(run.player.commands.isEmpty())
        assertEquals(PlaybackRegion.TIMELINE, run.overlay.region)
        run.tap(PlaybackKey.OK)
        assertEquals(listOf("play:false"), run.player.commands)
    }

    @Test fun longPressFreezesPictureAndOnlyConfirmationDoesARealSeek() {
        val run = Playing()
        val left = run.down(PlaybackKey.LEFT)
        run.ui.repeat(left, true)
        run.ui.repeat(left, true)
        run.up(left, longPress = true)
        assertEquals(-1, run.overlay.previewLevel)
        assertEquals(45_000L, run.runtime.previewOriginMs)
        assertEquals(listOf("play:false"), run.player.commands)
        run.at = 600
        run.ui.advancePreview()
        assertEquals(40_000L, run.runtime.previewPositionMs)
        assertEquals(45_000L, run.runtime.timelineValues().playedMs)
        assertNull(run.runtime.timelineValues().bufferedThroughMs)
        run.tap(PlaybackKey.RIGHT)
        assertEquals(1, run.overlay.previewLevel)
        repeat(4) { run.tap(PlaybackKey.RIGHT) }
        assertEquals(4, run.overlay.previewLevel)
        val ok = run.down(PlaybackKey.OK)
        run.ui.repeat(ok, true)
        run.up(ok)
        assertEquals(PlaybackRegion.TIMELINE, run.overlay.region)
        assertEquals(listOf("play:false", "seek:40000", "play:true"), run.player.commands)
    }

    @Test fun backDiscardsTheCandidateAndTheBoundaryCommitsOnceWithThePreviousIntent() {
        val run = Playing()
        run.tap(PlaybackKey.OK)
        run.longPress(PlaybackKey.LEFT)
        run.at = 700
        run.ui.advancePreview()
        run.tap(PlaybackKey.BACK)
        assertNull(run.runtime.previewPositionMs)
        assertEquals(listOf("play:false", "play:false"), run.player.commands)
        assertFalse(run.runtime.intentPlaying)
        run.longPress(PlaybackKey.RIGHT)
        run.at += 10_000
        run.ui.advancePreview()
        run.ui.advancePreview()
        assertEquals(listOf("seek:120000"), run.player.commands.filter { it.startsWith("seek") })
        assertFalse(run.runtime.intentPlaying)
        assertNull(run.runtime.previewPositionMs)
    }

    @Test fun cancellingReturnsToTheOriginalPositionIfTheActualPictureMoved() {
        val run = Playing()
        run.longPress(PlaybackKey.RIGHT)
        run.at = 400
        run.ui.advancePreview()
        run.receive(position = 45_004)
        run.tap(PlaybackKey.BACK)
        assertEquals(listOf("play:false", "seek:45000", "play:true"), run.player.commands)
    }

    @Test fun seekWaitingRetainsPausedIntentAndWithdrawsOldBufferEvidence() {
        val run = Playing()
        val oldBuffer = PlaybackBufferSample(run.runtime.positionRevision, run.runtime.bufferedDurationMs)
        run.tap(PlaybackKey.OK)
        run.tap(PlaybackKey.RIGHT)
        assertNull(run.runtime.bufferedDurationMs)
        assertNull(run.runtime.timelineValues().bufferedThroughMs)
        run.receive(position = 55_000, phase = EnginePhase.BUFFERING)
        assertEquals(PlaybackWaiting.UNKNOWN_CAUSE, run.runtime.waiting)
        assertNull(run.overlay.hideAtMs)
        run.player.emit(PlaybackObservation.Discontinuity(run.media, 55_000, 1, true))
        run.receive(position = 55_000)
        assertEquals(60_000L, run.runtime.timelineValues().bufferedThroughMs)
        assertEquals(15_000L, run.runtime.bufferedDurationMs)
        assertNull(oldBuffer.current(run.runtime))
        assertFalse(run.runtime.intentPlaying)
    }

    @Test fun adjustedSeekUsesTheActualPositionAndRestoresFreshBufferEvidence() {
        val run = Playing()
        run.tap(PlaybackKey.RIGHT)
        run.player.emit(PlaybackObservation.Discontinuity(run.media, 54_800, 1, true, seekAdjustment = true))
        run.receive(position = 54_800)
        assertEquals(54_800L, run.runtime.timelineValues().markerMs)
        assertEquals(60_000L, run.runtime.timelineValues().bufferedThroughMs)
        run.tap(PlaybackKey.RIGHT)
        assertEquals(listOf("seek:55000", "seek:64800"), run.player.commands)
    }

    @Test fun windowInterruptionAndTerminalDecisionDiscardOldKeysAndCandidates() {
        val old = Playing()
        val key = old.down(PlaybackKey.LEFT)
        old.ui.cancelKeys()
        old.up(key)
        assertTrue(old.player.commands.isEmpty())
        old.longPress(PlaybackKey.RIGHT)
        old.attempt.invalidateContext()
        old.current = false
        old.ui.observe()
        old.tap(PlaybackKey.OK)
        old.attempt.stop()
        old.player.emit(PlaybackObservation.Input(true, RendererInput("video/hevc", null, 3840, 1606, null)))
        assertEquals(PlaybackOutcome.INTERRUPTED, old.runtime.terminal?.outcome)
        assertEquals(PlayerRelease.RETURNED, old.runtime.release)
        assertEquals(1, old.player.releases)
        assertNull(old.runtime.previewPositionMs)
        assertNull(old.runtime.videoInput)
        assertEquals(listOf("play:false"), old.player.commands)
        assertTrue(Playing().player.commands.isEmpty())
    }

    @Test fun timelineUsesUnknownAndMeasuredCollisionBounds() {
        val unknown = PlaybackState(intentPlaying = true, engine = EngineState(positionMs = 10))
        assertEquals("--:--", unknown.timelineValues().elapsed())
        assertNull(unknown.timelineValues().markerMs)
        val run = Playing()
        run.receive(position = 3599_000, duration = 3601_000)
        assertEquals("00:59:59", run.runtime.timelineValues().elapsed())
        assertEquals("−00:00:02", run.runtime.timelineValues().remaining())
        assertEquals(PlaybackTimeLayout(21, true), playbackTimeLayout(160, 40f, 28, 5, 20, 36, 16))
        assertEquals(PlaybackTimeLayout(107, false), playbackTimeLayout(160, 160f, 28, 5, 20, 36, 16))
    }

    @Test fun rendererAndDnsReadoutsRequireTheirOwnEvidence() {
        val video = RendererInput("video/hevc", "unverified-alias", 3840, 1606, null)
        assertEquals("HEVC", video.videoCodec())
        assertEquals("4K", video.resolutionClass())
        assertNull(video.copy(mimeType = null).videoCodec())
        assertEquals("E-AC-3 JOC", RendererInput("audio/eac3-joc", null, null, null, 16).audioCodec())
        val profile = ResolverProfile("fixture", "Fixture", InetAddress.getByAddress(byteArrayOf(1, 2, 3, 4)), DnsProtocol.UDP)
        val fallback = PlaybackDeliveryDns(profile.id, DnsStatus.RESOLVED, null, DnsProtocol.TCP, 4, true)
        assertTrue(fallback.appliesTo(profile))
        assertFalse(fallback.copy(verifiedBinding = false).appliesTo(profile))
        assertFalse(fallback.appliesTo(CurrentNetworkDns))
        assertTrue(fallback.copy(profile = CurrentNetworkDns.id, protocol = null, resolverFamily = null,
            verifiedBinding = null).appliesTo(CurrentNetworkDns))
    }

    @Test fun touchDiagnosticsCanSwitchBetweenAllPages() {
        val run = Playing()
        run.ui.activateEntry(PlaybackPage.OVERVIEW)
        for (page in PlaybackPage.entries) {
            run.ui.touchDiagnosticPage(page)
            assertEquals(PlaybackRegion.DIAGNOSTICS, run.overlay.region)
            assertEquals(page, run.overlay.page)
        }
        run.ui.systemBack()
        assertEquals(PlaybackRegion.ENTRIES, run.overlay.region)
        run.ui.touchDiagnosticPage(PlaybackPage.VIDEO)
        assertEquals(PlaybackRegion.ENTRIES, run.overlay.region)
    }

    @Test fun adjacentTabsStopAtBothEndsAndAKeyHoldCannotSwitchTwice() {
        val run = Playing()
        run.ui.activateEntry(PlaybackPage.OVERVIEW)
        run.tap(PlaybackKey.LEFT)
        assertEquals(PlaybackPage.OVERVIEW, run.overlay.page)
        val right = run.down(PlaybackKey.RIGHT)
        run.ui.repeat(right, true)
        assertNull(run.overlay.hideAtMs)
        run.up(right, longPress = true)
        assertEquals(PlaybackPage.VIDEO, run.overlay.page)
        repeat(4) { run.tap(PlaybackKey.RIGHT) }
        assertEquals(PlaybackPage.EVENTS, run.overlay.page)
        assertEquals(PlaybackRegion.DIAGNOSTICS, run.overlay.region)
        assertNull(run.overlay.eventsVisit.card)
        run.tap(PlaybackKey.DOWN)
        run.tap(PlaybackKey.OK)
        assertNull(run.overlay.eventsVisit.card)
        assertTrue(run.runtime.events.isEmpty())
        run.tap(PlaybackKey.UP)
        assertEquals(PlaybackPage.EVENTS, run.overlay.page)
        assertEquals(PlaybackRegion.ENTRIES, run.overlay.region)
        assertTrue(run.player.commands.isEmpty())
    }

    @Test fun horizontalEntryStaysOnTabAndDownRestoresTheRememberedCard() {
        val run = Playing()
        run.videoChanges(6)
        run.ui.activateEntry(PlaybackPage.NETWORK)
        run.tap(PlaybackKey.RIGHT)
        val ids = run.runtime.events.map { it.id }
        assertNull(run.overlay.eventsVisit.card)
        run.tap(PlaybackKey.DOWN)
        assertEquals(ids[0], run.overlay.eventsVisit.card)
        val right = run.down(PlaybackKey.RIGHT)
        repeat(3) { run.ui.repeat(right, true) }
        run.up(right, longPress = true)
        assertEquals(PlaybackPage.EVENTS, run.overlay.page)
        assertEquals(ids[4], run.overlay.eventsVisit.card)
        assertEquals(ids[1], run.overlay.eventsVisit.anchor)
        run.tap(PlaybackKey.UP)
        assertNull(run.overlay.eventsVisit.card)
        assertEquals(ids[1], run.overlay.eventsVisit.anchor)
        run.tap(PlaybackKey.DOWN)
        assertEquals(ids[4], run.overlay.eventsVisit.card)
        repeat(3) { run.tap(PlaybackKey.RIGHT) }
        assertEquals(ids[5], run.overlay.eventsVisit.card)
        run.tap(PlaybackKey.BACK)
        assertEquals(PlaybackPage.EVENTS, run.overlay.page)
        assertEquals(PlaybackRegion.ENTRIES, run.overlay.region)
        run.tap(PlaybackKey.OK)
        assertEquals(ids[0], run.overlay.eventsVisit.card)
        assertEquals(ids[0], run.overlay.eventsVisit.anchor)
        assertTrue(run.player.commands.isEmpty())
    }

    @Test fun leavingEventsForAnotherTabStartsAFreshVisitOnReturn() {
        val run = Playing()
        run.videoChanges(6)
        run.ui.activateEntry(PlaybackPage.EVENTS)
        repeat(5) { run.tap(PlaybackKey.RIGHT) }
        val latest = run.runtime.events.first().id
        run.tap(PlaybackKey.UP)
        run.tap(PlaybackKey.LEFT)
        assertEquals(PlaybackPage.NETWORK, run.overlay.page)
        run.tap(PlaybackKey.RIGHT)
        assertEquals(latest, run.overlay.eventsVisit.anchor)
        assertNull(run.overlay.eventsVisit.card)
        run.tap(PlaybackKey.BACK)
        assertEquals(PlaybackPage.EVENTS, run.overlay.page)
        assertEquals(PlaybackRegion.ENTRIES, run.overlay.region)
    }

    @Test fun eventsKeepHudAndHideDeadlineAndPassiveArrivalsPreserveHistory() {
        val run = Playing()
        run.ui.activateHud()
        run.ui.activateEntry(PlaybackPage.EVENTS)
        val deadline = run.overlay.hideAtMs
        run.videoChanges(6)
        val visit = run.overlay.eventsVisit
        assertEquals(1L, visit.card)
        assertEquals(1L, visit.anchor)
        assertEquals(listOf(4L, 3L, 2L, 1L),
            run.runtime.events.drop(visit.firstIndex(run.runtime.events)).take(VisiblePlaybackEvents).map { it.id })
        assertEquals(deadline, run.overlay.hideAtMs)
        run.tap(PlaybackKey.UP)
        val tab = run.overlay.eventsVisit
        val tabDeadline = run.overlay.hideAtMs
        run.video(640, 266)
        assertEquals(tab, run.overlay.eventsVisit)
        assertEquals(tabDeadline, run.overlay.hideAtMs)
        run.tap(PlaybackKey.DOWN)
        assertEquals(visit.card, run.overlay.eventsVisit.card)
        assertTrue(run.overlay.hud)
        run.at = checkNotNull(run.overlay.hideAtMs)
        run.ui.expire(run.at)
        assertEquals(PlaybackRegion.PICTURE, run.overlay.region)
        assertTrue(run.overlay.hud)
        assertEquals(7, run.runtime.events.size)
    }

    @Test fun aHeldTabKeyCannotBrowseCardsAfterFirstArrivalOrReachTheTimeline() {
        val run = Playing()
        run.ui.activateEntry(PlaybackPage.NETWORK)
        val right = run.down(PlaybackKey.RIGHT)
        run.videoChanges(3)
        val card = run.overlay.eventsVisit.card
        run.ui.repeat(right, true)
        assertEquals(card, run.overlay.eventsVisit.card)
        run.tap(PlaybackKey.UP)
        run.tap(PlaybackKey.UP)
        run.tap(PlaybackKey.UP)
        assertEquals(PlaybackRegion.TIMELINE, run.overlay.region)
        run.ui.repeat(right, true)
        run.up(right, longPress = true)
        assertTrue(run.player.commands.isEmpty())
        assertNull(run.runtime.previewPositionMs)
        assertTrue(run.runtime.intentPlaying)
    }

    @Test fun eventDerivationRetainsEachRealTransitionBeforeAnyPresentationCollects() {
        val run = Playing()
        run.video(556, 232, updateUi = false)
        run.video(556, 232, updateUi = false)
        assertTrue(run.runtime.events.isEmpty())
        run.video(1918, 802, updateUi = false)
        run.video(556, 232, updateUi = false)
        run.video(1918, 802, updateUi = false)
        assertEquals(listOf(3L, 2L, 1L), run.runtime.events.map { it.id })
        val updates = run.runtime.events.map { it.detail as PlaybackEvent.Detail.QualityChanged }
        assertEquals(listOf(VideoQuality(1918, 802), VideoQuality(556, 232), VideoQuality(1918, 802)),
            updates.map { it.current })
        assertTrue(updates.all { it.current.resolutionClass == null })
        assertTrue(run.runtime.events.all { it.positionMs == null && it.occurrence is PlaybackEvent.Occurrence.RendererInput })
    }

    @Test fun anInvalidOrAmbiguousObservationBreaksContinuityButAStaleAttemptCannotOverwriteTheCurrentInput() {
        val run = Playing()
        run.video(556, 232)
        run.video(null, null)
        run.video(556, 232)
        run.player.emit(PlaybackObservation.VideoContinuityLost)
        run.video(1918, 802)
        run.video(3840, 1606, period = Any())
        run.video(1920, 802, media = Any())
        assertEquals(3840, run.runtime.videoInput?.width)
        assertTrue(run.runtime.events.isEmpty())
        run.video(556, 232)
        run.video(3840, 1606)
        assertEquals("4K", (run.runtime.events.single().detail as PlaybackEvent.Detail.QualityChanged).current.resolutionClass)
        run.attempt.stop()
        run.video(1918, 802)
        assertEquals(1, run.runtime.events.size)
        assertTrue(Playing().runtime.events.isEmpty())
    }

    @Test fun orderFollowsRendererOccurrenceAcrossABackwardsSeekAndOrdinaryActionsCreateNoEvents() {
        val run = Playing()
        run.tap(PlaybackKey.BACK)
        run.receive(position = 90_000)
        run.video(556, 232)
        run.at = 300
        run.video(1918, 802)
        run.tap(PlaybackKey.LEFT)
        run.player.emit(PlaybackObservation.Discontinuity(run.media, 80_000, 1, true))
        run.receive(position = 80_000, phase = EnginePhase.BUFFERING)
        run.receive(position = 80_000)
        run.tap(PlaybackKey.OK)
        run.at = 500
        run.video(3840, 1606)
        run.tap(PlaybackKey.OK)
        run.attempt.stop()
        assertEquals(listOf(500L, 300L), run.runtime.events.map { it.occurrence.latestPossibleMs })
        assertEquals(listOf(3840, 1918), run.runtime.events.map { (it.detail as PlaybackEvent.Detail.QualityChanged).current.width })
        assertTrue(run.runtime.events.all { it.positionMs == null })
    }

    @Test fun firstQualifiedFrameUsesPlayConfirmationOrUnknownAndProducesOnlyOneEvent() {
        val run = Playing(firstFrame = false, playConfirmedAt = 20)
        run.at = 400
        run.player.emit(PlaybackObservation.Frame(200, RendererEvidence(Any(), run.period, run.at)))
        assertTrue(run.runtime.events.isEmpty())
        assertTrue(run.attempt.setPlaying(false))
        run.player.emit(PlaybackObservation.Frame(250, RendererEvidence(run.media, run.period, run.at)))
        run.player.emit(PlaybackObservation.Frame(280, RendererEvidence(run.media, run.period, run.at)))
        val start = run.runtime.events.single()
        assertEquals(PlaybackEvent.Detail.Started(230), start.detail)
        assertNull(start.positionMs)
        assertEquals(250L, (start.occurrence as PlaybackEvent.Occurrence.FirstFrame).renderedAtMs)
        assertEquals(250L, start.occurrence.latestPossibleMs)
        val unknown = Playing(firstFrame = false)
        unknown.player.emit(PlaybackObservation.Frame(null, RendererEvidence(unknown.media, unknown.period, unknown.at)))
        val untimed = unknown.runtime.events.single()
        assertEquals(PlaybackEvent.Detail.Started(null), untimed.detail)
        assertNull((untimed.occurrence as PlaybackEvent.Occurrence.FirstFrame).renderedAtMs)
    }

    @Test fun audioFormatEventsRetainActualTransitionsWithoutTrackOrOutputInference() {
        val run = Playing()
        val aac = RendererInput("audio/mp4a-latm", "mp4a.40.2", null, null, 2, sampleRate = 48_000)
        val surround = RendererInput("audio/eac3", null, null, null, 6, sampleRate = 48_000)
        run.audio(aac)
        run.audio(aac.copy(codecs = "mp4a.40.5"))
        run.audio(aac.copy(channels = null))
        run.audio(aac)
        assertTrue(run.runtime.events.isEmpty())

        run.at = 200
        run.audio(surround)
        run.audio(surround)
        run.audio(surround.copy(channels = 8))
        run.at = 300
        run.audio(surround.copy(channels = 8, sampleRate = 44_100))
        run.at = 400
        run.audio(aac)

        val events = run.runtime.events
        assertEquals(listOf(4L, 3L, 2L, 1L), events.map { it.id })
        assertEquals(listOf(400L, 300L, 200L, 200L), events.map { it.occurrence.latestPossibleMs })
        assertTrue(events.all { it.positionMs == null && it.occurrence is PlaybackEvent.Occurrence.RendererInput })
        val formats = events.map { it.detail as PlaybackEvent.Detail.AudioFormatChanged }
        assertEquals(listOf(2, 8, 8, 6), formats.map { it.current.channels })
        assertEquals(listOf(48_000, 44_100, 48_000, 48_000), formats.map { it.current.sampleRate })
        assertEquals(aac.audioInputFormat(), formats.last().previous)
        assertEquals(aac.audioInputFormat(), formats.first().current)
    }

    @Test fun unassociatedAudioAndContinuityBoundariesCannotCreateFormatEvents() {
        val run = Playing()
        val aac = RendererInput("audio/mp4a-latm", null, null, null, 2, sampleRate = 48_000)
        val surround = aac.copy(channels = 6)
        val otherPeriod = Any()
        run.audio(aac)
        run.audio(surround, RendererEvidence(Any(), run.period, run.at))
        run.audio(surround, RendererEvidence(run.media, run.period, run.at - 1))
        assertEquals(aac, run.runtime.audioInput)
        run.audio(surround, evidence = null)
        run.audio(aac)
        run.player.emit(PlaybackObservation.AudioContinuityLost)
        run.audio(surround)
        run.audio(null)
        run.audio(aac)
        run.audio(surround, RendererEvidence(run.media, otherPeriod, run.at))
        run.audio(aac)
        assertTrue(run.attempt.commitSeek(90_000))
        run.audio(surround)
        run.player.emit(PlaybackObservation.Discontinuity(run.media, 90_000, 1, true))
        run.receive(position = 90_000)
        run.audio(aac)
        assertTrue(run.runtime.events.isEmpty())
        run.audio(surround)
        assertEquals(surround.audioInputFormat(),
            (run.runtime.events.single().detail as PlaybackEvent.Detail.AudioFormatChanged).current)
    }

    @Test fun audioEventsUseTheExistingTerminalCutOffAndRetirement() {
        val run = Playing()
        val aac = RendererInput("audio/mp4a-latm", null, null, null, 2, sampleRate = 48_000)
        val surround = aac.copy(channels = 6)
        run.audio(aac)
        run.at = 200
        run.audio(surround)
        run.at = 400
        run.audio(aac)
        run.player.cutOff = 300
        run.attempt.stop()
        run.audio(surround)
        run.attempt.confirmUnrecoverable(PlaybackObservation.Failure(2001))

        assertEquals(PlaybackTerminal(PlaybackOutcome.STOPPED, 300L), run.runtime.terminal)
        assertEquals(1, run.player.releases)
        val event = run.runtime.events.single()
        assertEquals(200L, event.occurrence.latestPossibleMs)
        assertEquals(surround.audioInputFormat(), (event.detail as PlaybackEvent.Detail.AudioFormatChanged).current)
    }

    @Test fun onlyValidatedNaturalEndAndFatalFailureAreTerminalEvents() {
        val completed = Playing()
        completed.receive(phase = EnginePhase.ENDED, position = 120_000)
        assertEquals(PlaybackOutcome.COMPLETED, completed.runtime.terminal?.outcome)
        assertEquals(PlaybackEvent.Detail.Completed, completed.runtime.events.single().detail)
        assertEquals(120_000L, completed.runtime.events.single().positionMs)
        assertEquals(1, completed.player.releases)

        val playerEnded = Playing()
        playerEnded.receive(phase = EnginePhase.ENDED, position = 119_000)
        assertTrue(playerEnded.runtime.events.isEmpty())
        val failed = Playing()
        val error = PlaybackObservation.Failure(2001)
        failed.player.emit(error)
        assertTrue(failed.runtime.events.isEmpty())
        failed.attempt.confirmUnrecoverable(error)
        failed.attempt.confirmUnrecoverable(error)
        assertEquals(PlaybackEvent.Detail.Error(2001), failed.runtime.events.single().detail)
        assertEquals(1, failed.player.releases)
    }

    @Test fun terminalCutOffExcludesLaterEvidenceAndIntentionalEndIsNotCompleted() {
        val alreadySealed = Playing()
        alreadySealed.video(556, 232)
        alreadySealed.at = 500
        alreadySealed.video(1918, 802)
        alreadySealed.player.cutOff = 300
        alreadySealed.receive(phase = EnginePhase.ENDED, position = 120_000)
        assertTrue(alreadySealed.runtime.events.isEmpty())
        assertEquals(300L, alreadySealed.runtime.terminal?.cutOffMs)

        val skipped = Playing()
        skipped.attempt.commitSeek(120_000)
        skipped.player.emit(PlaybackObservation.Discontinuity(skipped.media, 120_000, 1, true))
        skipped.receive(phase = EnginePhase.ENDED, position = 120_000)
        assertEquals(PlaybackOutcome.SKIPPED_TO_END, skipped.runtime.terminal?.outcome)
        assertTrue(skipped.runtime.events.isEmpty())
    }

    private class Playing(firstFrame: Boolean = true, playConfirmedAt: Long? = null, var selection: RuntimeSelection? = null,
        videoOption: (PlaybackMediaPolicy) -> SetupVideoOption? = { null }) {
        var at = 100L
        var current = true
        val media = Any()
        val period = Any()
        val player = Player()
        var subtitles = PlaybackSubtitles()
        val subtitleCommands = mutableListOf<SubtitleChoice>()
        val attempt = PlaybackAttempt(player, {}, { at }, initiallyPlaying = true, playConfirmedAtMs = playConfirmedAt)
        val ui = PlaybackInteraction(attempt, { at }, { current }, attempt::stop, { selection },
            subtitles = { subtitles }, confirmSubtitle = { choice ->
                subtitleCommands += choice
                subtitles = subtitles.copy(selected = choice)
                true
            }, videoOption = videoOption) { policy, revision ->
            val confirmed = selection?.request(policy, revision)
            if (confirmed != null) selection = confirmed
            confirmed != null
        }
        val runtime get() = attempt.state.value
        val overlay get() = ui.overlay.value

        init {
            attempt.prepare()
            if (firstFrame) player.emit(PlaybackObservation.Frame(at))
            receive()
        }

        fun video(width: Int?, height: Int?, period: Any = this.period, media: Any = this.media, updateUi: Boolean = true) {
            player.emit(PlaybackObservation.Input(true, RendererInput("video/hevc", null, width, height, null),
                RendererEvidence(media, period, at)))
            if (updateUi) ui.observe()
        }

        fun audio(format: RendererInput?, evidence: RendererEvidence? = RendererEvidence(media, period, at)) {
            player.emit(PlaybackObservation.Input(false, format, evidence))
        }

        fun videoChanges(count: Int) {
            video(556, 232)
            repeat(count) { video(600 + it, 260) }
        }

        fun receive(phase: EnginePhase = EnginePhase.READY, position: Long = 45_000, duration: Long? = 120_000,
            loading: Boolean = false) {
            player.emit(PlaybackObservation.State(EngineState(phase, phase == EnginePhase.READY && player.playing,
                player.playing, loading = loading, canPlayPause = true, canSeek = true, positionMs = position,
                durationMs = duration, bufferedPositionMs = 60_000, media = media, totalBufferedDurationMs = 15_000)))
            ui.observe()
        }

        fun down(key: PlaybackKey) = Any().also { ui.down(it, key) }
        fun tap(key: PlaybackKey) = up(down(key))
        fun up(token: Any, cancelled: Boolean = false, longPress: Boolean = false) = ui.up(token, cancelled, longPress)
        fun longPress(key: PlaybackKey) {
            val token = down(key)
            ui.repeat(token, true)
            up(token, longPress = true)
        }
    }

    private class Player : AttemptPlayer {
        val commands = mutableListOf<String>()
        var playing = true
        var releases = 0
        var cutOff: Long? = null
        lateinit var emit: (PlaybackObservation) -> Unit
        override fun prepare(playing: Boolean, observe: (PlaybackObservation) -> Unit) { emit = observe }
        override fun playWhenReady(playing: Boolean) {
            this.playing = playing
            commands += "play:$playing"
        }
        override fun seek(positionMs: Long) { commands += "seek:$positionMs" }
        override fun closeAdmission(cutOffMs: Long) = cutOff
        override fun release() { releases++ }
    }
}
