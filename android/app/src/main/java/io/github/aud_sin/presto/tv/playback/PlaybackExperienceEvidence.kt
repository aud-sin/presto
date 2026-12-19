package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.playback.history.ReportFact
import io.github.aud_sin.presto.tv.playback.history.ReportSource
import io.github.aud_sin.presto.tv.playback.history.ReportState
import io.github.aud_sin.presto.tv.playback.history.ReportValue

internal fun experienceCount(exact: Boolean, count: Long, source: ReportSource): ReportFact = when {
    exact -> ReportFact(ReportState.EXACT, ReportValue.Whole(count), source)
    count > 0 -> ReportFact(ReportState.LOWER_BOUND, ReportValue.Whole(count), source)
    else -> ReportFact.Unknown
}

internal enum class RendererCounterPhase { ENABLED, SAMPLE, DISABLED }

/** Counter receipts occupy separate renderer lifetimes. A reset ends coverage for that counter object. */
internal class PlaybackRendererDrops {
    private data class Lifetime(val id: Any, var value: Long = 0, var reset: Boolean = false)
    private data class Receipt(val atMs: Long, val count: Long, val exactAtReceipt: Boolean, val closed: Boolean)
    private val seen = mutableSetOf<Any>()
    private val history = mutableListOf<Receipt>()
    private var active: Lifetime? = null
    private var retired = 0L
    private var gap = false
    private var latestAtMs = -1L

    fun receive(id: Any, phase: RendererCounterPhase, atMs: Long, droppedFrames: Long?) {
        if (atMs < latestAtMs || atMs < 0) return
        if (phase == RendererCounterPhase.ENABLED) {
            if (!seen.add(id)) return
            active?.let {
                retired += it.value
                gap = true
            }
            active = Lifetime(id)
        } else {
            val lifetime = active?.takeIf { it.id === id } ?: return
            if (droppedFrames == null || droppedFrames < lifetime.value) {
                lifetime.reset = true
                gap = true
            } else if (!lifetime.reset) {
                lifetime.value = droppedFrames
            }
            if (phase == RendererCounterPhase.DISABLED) {
                retired += lifetime.value
                active = null
            }
        }
        latestAtMs = atMs
        val count = retired + (active?.value ?: 0)
        val exact = !gap && phase != RendererCounterPhase.ENABLED
        val receipt = Receipt(atMs, count, exact, active == null)
        if (history.lastOrNull()?.copy(atMs = atMs) != receipt) history.add(receipt)
    }

    fun live(atMs: Long) = history.lastOrNull { it.atMs <= atMs }?.let {
        experienceCount(it.exactAtReceipt, it.count, ReportSource.DECODER_COUNTER)
    } ?: ReportFact.Unknown

    fun terminal(cutOffMs: Long, ended: Boolean) = history.lastOrNull { it.atMs <= cutOffMs }?.let {
        experienceCount(ended && it.closed && it.exactAtReceipt, it.count, ReportSource.DECODER_COUNTER)
    } ?: ReportFact.Unknown

    fun retire() {
        seen.clear()
        history.clear()
        active = null
    }
}

internal data class PlaybackStall(val startedAtMs: Long, val confirmedThroughMs: Long, val media: Any,
    val uncertainSelectionCause: Boolean = false)

/** A native starvation witness can confirm an interval, even when its end can only be bounded. */
internal class PlaybackStalls {
    private val intervals = mutableListOf<PlaybackStall>()
    private var rejectedThroughMs = -1L
    private var active: PlaybackStall? = null
    val waiting get() = active != null

    fun receive(stall: PlaybackStall): Boolean {
        if (stall.uncertainSelectionCause) return false
        if (stall.startedAtMs <= rejectedThroughMs || stall.confirmedThroughMs < stall.startedAtMs) return false
        val previous = active
        if (previous != null && (previous.startedAtMs != stall.startedAtMs || previous.media != stall.media ||
                previous.confirmedThroughMs >= stall.confirmedThroughMs)) return false
        active = stall
        return true
    }

    fun close(atMs: Long, interrupted: Boolean): Pair<PlaybackStall, Boolean>? {
        rejectedThroughMs = maxOf(rejectedThroughMs, atMs)
        val open = active ?: return null
        active = null
        if (open.startedAtMs > atMs) return null
        val qualified = open.copy(confirmedThroughMs = minOf(open.confirmedThroughMs, atMs))
        intervals.add(qualified)
        return qualified to interrupted
    }

    fun countAt(cutOffMs: Long): Long = intervals.count { it.startedAtMs <= cutOffMs }.toLong() +
        if (active?.startedAtMs?.let { it <= cutOffMs } == true) 1 else 0

    fun durationAt(cutOffMs: Long): Long = intervals.sumOf { it.durationAt(cutOffMs) } +
        (active?.durationAt(cutOffMs) ?: 0)

    private fun PlaybackStall.durationAt(cutOffMs: Long) = (minOf(confirmedThroughMs, cutOffMs) - startedAtMs).coerceAtLeast(0)
}
