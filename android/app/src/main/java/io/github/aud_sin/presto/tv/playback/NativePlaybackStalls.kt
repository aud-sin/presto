package io.github.aud_sin.presto.tv.playback

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import java.util.concurrent.atomic.AtomicReference

/** Receives the pinned engine's stamped rebuffer state while reserving heap for the app. */
@OptIn(UnstableApi::class)
internal class NativePlaybackStalls(private val targetBufferCeilingBytes: Int = Int.MAX_VALUE) : DefaultLoadControl() {
    data class Witness(val period: MediaPeriodId, val startedAtMs: Long, val confirmedThroughMs: Long,
        val uncertainSelectionCause: Boolean)

    private data class SelectionReset(val period: MediaPeriodId, val atMs: Long, val roles: Set<Int>)

    private val latest = AtomicReference<Witness?>()
    private var witnessed: Witness? = null
    private var reset: SelectionReset? = null

    override fun calculateTargetBufferBytes(parameters: LoadControl.Parameters, trackSelections: Array<out ExoTrackSelection?>): Int =
        super.calculateTargetBufferBytes(parameters, trackSelections).coerceAtMost(targetBufferCeilingBytes)

    fun selectionReset(period: MediaPeriodId, roles: Set<Int>) {
        if (roles.isNotEmpty()) reset = SelectionReset(period, SystemClock.elapsedRealtime(), roles)
    }

    fun consumed(period: MediaPeriodId, type: Int) {
        val previous = reset?.takeIf { it.period === period && type in it.roles } ?: return
        val remaining = previous.roles - type
        reset = previous.copy(roles = remaining).takeIf { remaining.isNotEmpty() }
    }

    fun clearSelectionReset(period: MediaPeriodId) {
        if (reset?.period === period) reset = null
    }

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        val result = super.shouldContinueLoading(parameters)
        if (parameters.bufferedDurationUs == 0L) receive(parameters)
        return result
    }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        val start = super.shouldStartPlayback(parameters)
        if (!start) receive(parameters)
        return start
    }

    private fun receive(parameters: LoadControl.Parameters) {
        val onset = parameters.lastRebufferRealtimeMs
        val period = parameters.mediaPeriodId
        // Seek rebuffer flags carry TIME_UNSET in the pinned engine. Require measured depletion as well.
        if (parameters.playWhenReady && parameters.rebuffering && onset >= 0 && !period.isAd &&
            (parameters.bufferedDurationUs == 0L || witnessed?.let { it.period == period && it.startedAtMs == onset } == true)
        ) {
            val previous = witnessed?.takeIf { it.period == period && it.startedAtMs == onset }
            // A same-Period reset actually discarded buffered media. The native onset still
            // cannot establish whether that loss caused this entire episode.
            val uncertain = previous?.uncertainSelectionCause ?:
                (reset?.let { it.period == period && onset >= it.atMs } == true)
            val witness = Witness(period, onset, SystemClock.elapsedRealtime(), uncertain)
            witnessed = witness
            latest.set(witness)
        }
    }

    fun take(): Witness? = latest.getAndSet(null)
}
