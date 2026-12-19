package io.github.aud_sin.presto.tv.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackAttemptTest {
    @Test fun terminalBeforePlayerReceptionUsesTheSameLatch() {
        val closing = mutableListOf<Long>()
        val attempt = PlaybackAttempt(null, {}, { 42 }, initiallyPlaying = true, playConfirmedAtMs = 30,
            terminalUtcMs = { 123 }, closeOpeningAdmission = { closing.add(it); 40 })

        attempt.terminate(PlaybackOutcome.FAILED)
        attempt.stop()

        assertEquals(listOf(42L), closing)
        assertEquals(PlaybackTerminal(PlaybackOutcome.FAILED, 40, 123), attempt.state.value.terminal)
        assertEquals(PlayerRelease.RETURNED, attempt.state.value.release)
        assertTrue(attempt.state.value.events.isEmpty())
        assertThrows(IllegalStateException::class.java) { attempt.receivePlayer(Runtime().player) }
    }

    @Test fun preparationIsExplicitAndObservationsDoNotRepeatIt() {
        val runtime = Runtime(playing = true)
        assertTrue(runtime.player.calls.isEmpty())
        runtime.attempt.prepare()
        runtime.state(EnginePhase.BUFFERING)
        runtime.state(EnginePhase.READY)
        assertEquals(listOf("observe", "prepare:true"), runtime.player.calls)
        assertThrows(IllegalStateException::class.java) { runtime.attempt.prepare() }
    }

    @Test fun pauseAndSuppressionAreSeparateFromEngineWaitingAndFirstFrame() {
        val runtime = Runtime(playing = true).start()
        runtime.state(EnginePhase.BUFFERING)
        assertEquals(PlaybackWaiting.INITIAL, runtime.view.waiting)
        runtime.state(EnginePhase.BUFFERING, suppression = 3)
        assertNull(runtime.view.waiting)
        assertTrue(runtime.attempt.setPlaying(false))
        runtime.state(EnginePhase.BUFFERING)
        assertNull(runtime.view.waiting)
        val frame = PlaybackObservation.Frame(null)
        runtime.player.emit(frame)
        runtime.player.emit(PlaybackObservation.Frame(123L))
        assertSame(frame, runtime.view.firstFrame)
        assertTrue(runtime.attempt.setPlaying(true))
        assertNull(runtime.view.waiting)
        runtime.state(EnginePhase.BUFFERING)
        assertEquals(PlaybackWaiting.UNKNOWN_CAUSE, runtime.view.waiting)
        assertEquals(listOf("play:false", "play:true"), runtime.player.calls.takeLast(2))
    }

    @Test fun seekPreviewFreezesOnceAndCancellationDoesNotSeek() {
        val runtime = Runtime(playing = true).start()
        runtime.state(EnginePhase.READY, playing = true)
        assertFalse(runtime.attempt.commitSeek(1_001))
        assertTrue(runtime.attempt.previewSeek(600))
        assertTrue(runtime.attempt.previewSeek(700))
        assertTrue(runtime.view.intentPlaying)
        assertEquals(700L, runtime.view.previewPositionMs)
        assertTrue(runtime.attempt.cancelSeekPreview())
        assertEquals(listOf("play:false", "play:true"), runtime.player.calls.takeLast(2))
        assertTrue(runtime.attempt.previewSeek(700))
        assertTrue(runtime.attempt.commitSeek(720))
        assertEquals(listOf("play:false", "seek:720", "play:true"), runtime.player.calls.takeLast(3))
    }

    @Test fun pausedEndNeedsObservedCausationAndCanUseExistingEndedOnResume() {
        val runtime = Runtime().start()
        runtime.state(EnginePhase.READY)
        assertTrue(runtime.attempt.commitSeek(1_000))
        runtime.player.emit(PlaybackObservation.Discontinuity(runtime.media, 1_000, 1, true))
        runtime.state(EnginePhase.ENDED, position = 1_000)
        assertNull(runtime.view.terminal)
        assertTrue(runtime.attempt.setPlaying(true))
        assertEquals(PlaybackTerminal(PlaybackOutcome.SKIPPED_TO_END, 42), runtime.view.terminal)
        assertEquals(listOf("seek:1000", "release"), runtime.player.calls.takeLast(2))
    }

    @Test fun seekBackSupersedesEndpointAndAllowsNaturalEnd() {
        val runtime = Runtime().start()
        runtime.state(EnginePhase.READY)
        runtime.attempt.commitSeek(1_000)
        runtime.player.emit(PlaybackObservation.Discontinuity(runtime.media, 1_000, 1, true))
        runtime.state(EnginePhase.ENDED, position = 1_000)
        runtime.attempt.commitSeek(500)
        runtime.player.emit(PlaybackObservation.Discontinuity(runtime.media, 500, 1, true))
        runtime.attempt.setPlaying(true)
        runtime.state(EnginePhase.READY, playing = true, position = 500)
        assertNull(runtime.view.terminal)
        runtime.state(EnginePhase.ENDED, position = 1_000)
        assertEquals(PlaybackOutcome.COMPLETED, runtime.view.terminal?.outcome)
    }

    @Test fun confirmedEndSeekAcceptsAnEndedPositionBeyondTheDuration() {
        val runtime = Runtime(playing = true).start()
        runtime.state(EnginePhase.READY, playing = true, duration = 125_792)
        assertTrue(runtime.attempt.commitSeek(125_792))
        runtime.player.emit(PlaybackObservation.Discontinuity(runtime.media, 125_792, 1, true))

        runtime.state(EnginePhase.ENDED, position = 125_791, duration = 125_792)
        assertNull(runtime.view.terminal)
        runtime.state(EnginePhase.ENDED, position = 125_856, duration = 125_792)
        runtime.state(EnginePhase.ENDED, position = 125_856, duration = 125_792)

        assertEquals(PlaybackTerminal(PlaybackOutcome.SKIPPED_TO_END, 42), runtime.view.terminal)
        assertEquals(125_856L, runtime.view.engine.positionMs)
        assertTrue(runtime.view.events.isEmpty())
        assertEquals(1, runtime.player.calls.count { it == "release" })
    }

    @Test fun endedAtUnconfirmedSeekCannotProveSkippedOrNaturalCompletion() {
        val runtime = Runtime(playing = true).start()
        runtime.state(EnginePhase.READY, playing = true)
        runtime.attempt.commitSeek(1_000)
        runtime.player.emit(PlaybackObservation.Discontinuity(Any(), 1_000, 1, true))
        runtime.state(EnginePhase.ENDED, position = 1_000)
        assertNull(runtime.view.terminal)
    }

    @Test fun naturalEndCanReportAPositionBeyondTheDuration() {
        val runtime = Runtime(playing = true).start()
        runtime.state(EnginePhase.READY, playing = true, position = 35_619, duration = 36_000)
        runtime.state(EnginePhase.ENDED, position = 36_049, duration = 36_000)

        assertEquals(PlaybackTerminal(PlaybackOutcome.COMPLETED, 42), runtime.view.terminal)
        assertEquals(36_049L, runtime.view.engine.positionMs)
        assertEquals(1, runtime.player.calls.count { it == "release" })
    }

    @Test fun endedBelowTheDurationDoesNotProveNaturalCompletion() {
        val runtime = Runtime(playing = true).start()
        runtime.state(EnginePhase.READY, playing = true, position = 950)
        runtime.state(EnginePhase.ENDED, position = 999)

        assertNull(runtime.view.terminal)
    }

    @Test fun staleFailureAndOldHostCannotTerminateTheAttempt() {
        val runtime = Runtime().start()
        val oldHost = Any()
        val host = Any()
        runtime.attempt.attachHost(oldHost)
        runtime.attempt.attachHost(host)
        runtime.attempt.hostStopped(oldHost, changingConfigurations = false, confirmedDeparture = true)
        runtime.attempt.hostStopped(host, changingConfigurations = true, confirmedDeparture = true)
        runtime.attempt.hostStopped(host, changingConfigurations = false, confirmedDeparture = false)
        val oldFailure = PlaybackObservation.Failure(7000)
        runtime.player.emit(oldFailure)
        runtime.player.emit(PlaybackObservation.FailureCleared)
        runtime.attempt.confirmUnrecoverable(oldFailure)
        assertNull(runtime.view.terminal)
        runtime.attempt.hostStopped(host, changingConfigurations = false, confirmedDeparture = true)
        assertEquals(PlaybackOutcome.INTERRUPTED, runtime.view.terminal?.outcome)
    }

    @Test fun reentrantTerminationAndLateCallbacksDoNotChangeCutOffOrReleaseTwice() {
        val old = Runtime().start()
        val replacement = Runtime().start()
        old.player.onRelease = {
            old.attempt.stop()
            old.player.emit(PlaybackObservation.Failure(5000))
            old.player.emit(PlaybackObservation.Frame(43))
            throw IllegalStateException("Synthetic release failure")
        }
        old.attempt.stop()
        old.attempt.stop()
        assertEquals(PlaybackTerminal(PlaybackOutcome.STOPPED, 42), old.view.terminal)
        assertEquals(PlayerRelease.FAILED, old.view.release)
        assertNull(old.view.firstFrame)
        assertNull(old.view.failure)
        assertNull(replacement.view.terminal)
        assertNull(replacement.view.firstFrame)
        assertEquals(1, old.player.calls.count { it == "release" })
        assertFalse(old.attempt.setPlaying(true))
    }

    @Test fun terminalDecisionBoundsTheTransportCutOffAndRetainsAnEarlierTransportStop() {
        listOf(null to 42L, 40L to 40L, 43L to 42L).forEach { (transportCutOff, expected) ->
            var elapsed = 42L
            val player = RecordingPlayer()
            val attempt = PlaybackAttempt(player, {}, { elapsed }, initiallyPlaying = false)
            player.onCloseAdmission = { cutOff ->
                assertEquals(42L, cutOff)
                elapsed = 50L
                attempt.invalidateContext()
                transportCutOff
            }
            attempt.prepare()
            attempt.stop()
            assertEquals(PlaybackTerminal(PlaybackOutcome.STOPPED, expected), attempt.state.value.terminal)
            assertEquals(1, player.calls.count { it == "release" })
        }
    }

    @Test fun terminalPositionUsesTheLocalReadOnlyWhenItsReceiptFitsTheCutOff() {
        for (earlierCutOff in listOf(null, 40L)) {
            val player = RecordingPlayer().apply {
                terminalPosition = 425L
                onCloseAdmission = { earlierCutOff }
            }
            val attempt = PlaybackAttempt(player, {}, { 42L }, initiallyPlaying = true)
            attempt.prepare()
            player.emit(PlaybackObservation.State(EngineState(positionMs = 100L)))

            attempt.stop()

            assertEquals(425L.takeIf { earlierCutOff == null }, attempt.state.value.terminal?.mediaPositionMs)
        }
    }

    @Test fun invalidThreadCannotPrepareOrReleaseAndPartialPreparationIsRetired() {
        var allowed = false
        val player = RecordingPlayer()
        val attempt = PlaybackAttempt(player, { check(allowed) }, { 42 }, initiallyPlaying = false)
        assertThrows(IllegalStateException::class.java) { attempt.prepare() }
        assertThrows(IllegalStateException::class.java) { attempt.stop() }
        assertTrue(player.calls.isEmpty())
        allowed = true
        player.afterListener = { error("Synthetic preparation failure") }
        attempt.prepare()
        assertEquals(PlaybackOutcome.FAILED, attempt.state.value.terminal?.outcome)
        assertEquals(listOf("observe", "release"), player.calls)
    }

    private class Runtime(playing: Boolean = false) {
        val media = Any()
        val player = RecordingPlayer()
        val attempt = PlaybackAttempt(player, {}, { 42 }, playing)
        val view get() = attempt.state.value

        fun start() = apply { attempt.prepare() }

        fun state(phase: EnginePhase, playing: Boolean = false, suppression: Int = 0, position: Long = 100,
            duration: Long = 1_000) {
            player.emit(PlaybackObservation.State(EngineState(phase, playing, view.intentPlaying, suppression,
                canPlayPause = true, canSeek = true, positionMs = position, durationMs = duration, media = media)))
        }
    }

    private class RecordingPlayer : AttemptPlayer {
        val calls = mutableListOf<String>()
        lateinit var emit: (PlaybackObservation) -> Unit
        var onRelease: () -> Unit = {}
        var afterListener: () -> Unit = {}
        var onCloseAdmission: (Long) -> Long? = { null }
        var terminalPosition: Long? = null

        override fun prepare(playing: Boolean, observe: (PlaybackObservation) -> Unit) {
            calls += "observe"
            emit = observe
            afterListener()
            calls += "prepare:$playing"
        }

        override fun playWhenReady(playing: Boolean) { calls += "play:$playing" }
        override fun seek(positionMs: Long) { calls += "seek:$positionMs" }
        override fun terminalPositionMs() = terminalPosition
        override fun closeAdmission(cutOffMs: Long) = onCloseAdmission(cutOffMs)
        override fun release() {
            calls += "release"
            onRelease()
        }
    }
}
