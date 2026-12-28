package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.playback.setup.PlaybackMediaPolicy
import io.github.aud_sin.presto.tv.playback.setup.AutomaticSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.SetupVideoOption
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class PlaybackRegion { PICTURE, TIMELINE, CIRCLES, ENTRIES, DIAGNOSTICS, PREVIEW, SELECTOR, RECOVERY }
internal enum class PlaybackCircleIcon { VIDEO, AUDIO, SUBTITLES, HUD }
internal enum class PlaybackPage { OVERVIEW, VIDEO, AUDIO, NETWORK, EVENTS }
internal enum class PlaybackKey { LEFT, RIGHT, UP, DOWN, OK, BACK }

internal const val VisiblePlaybackEvents = 4

internal data class PlaybackEventsVisit(val anchor: Long? = null, val card: Long? = null, val remembered: Long? = null) {
    fun firstIndex(events: List<PlaybackEvent>): Int {
        val anchored = events.indexOfFirst { it.id == anchor }
        return anchored.coerceIn(0, (events.size - VisiblePlaybackEvents).coerceAtLeast(0))
    }
}

internal data class PlaybackOverlay(
    val region: PlaybackRegion = PlaybackRegion.TIMELINE,
    val page: PlaybackPage = PlaybackPage.OVERVIEW,
    val hud: Boolean = false,
    val previewLevel: Int = 0,
    val hideAtMs: Long? = null,
    val eventsVisit: PlaybackEventsVisit = PlaybackEventsVisit(),
    val circle: PlaybackCircleIcon = PlaybackCircleIcon.HUD,
    val selectionVisit: PlaybackSelectionVisit? = null,
    val subtitleVisit: PlaybackSubtitleVisit? = null,
    val keepPreviousFocused: Boolean = true,
)

internal data class PlaybackSelectionVisit(val source: PlaybackCircleIcon?, val revision: Long,
    val focused: PlaybackMediaPolicy, val owner: Any = Any())

internal data class PlaybackSubtitleVisit(val focused: SubtitleChoice, val owner: Any = Any())

internal fun RuntimeSelection.choices(source: PlaybackCircleIcon?,
    videoOption: (PlaybackMediaPolicy) -> SetupVideoOption? = { null },
): List<PlaybackMediaPolicy> {
    if (source == null) return available.filter { it != requested }
    val video = source == PlaybackCircleIcon.VIDEO
    val groups = available.groupBy { if (video) it.video else it.audio }.values
    val (direct, joint) = groups.partition { policies ->
        policies.any { if (video) it.audio == requested.audio else it.video == requested.video }
    }
    val directChoices = direct.map { policies -> policies.single { if (video) it.audio == requested.audio else it.video == requested.video } }
    val jointChoices = joint.flatten()
    if (!video) return directChoices + jointChoices
    val automatic = (directChoices + jointChoices).filter { it.video == AutomaticSetupVideo }
    fun fixedByQuality(policies: List<PlaybackMediaPolicy>) = policies.filterNot { it.video == AutomaticSetupVideo }
        .map { it to videoOption(it) }
        .sortedWith(compareBy(nullsLast(videoQualityOrder)) { it.second })
        .map { it.first }
    return automatic + fixedByQuality(directChoices) + fixedByQuality(jointChoices)
}

/** Interaction state for the shared player. Media state and all commands belong to the Attempt. */
internal class PlaybackInteraction(
    private val attempt: PlaybackAttempt,
    private val now: () -> Long,
    private val currentOwner: () -> Boolean,
    private val stop: () -> Unit,
    private val selection: () -> RuntimeSelection? = { null },
    private val subtitles: () -> PlaybackSubtitles = { PlaybackSubtitles() },
    private val confirmSubtitle: (SubtitleChoice) -> Boolean = { false },
    private val videoOption: (PlaybackMediaPolicy) -> SetupVideoOption? = { null },
    private val confirmSelection: (PlaybackMediaPolicy, Long) -> Boolean = { _, _ -> false },
) {
    private data class Hold(val key: PlaybackKey, val region: PlaybackRegion, val timelineDirection: Boolean,
        val diagnosticsTarget: Long)

    private val held = mutableMapOf<Any, Hold>()
    private val mutableOverlay = MutableStateFlow(PlaybackOverlay())
    val overlay = mutableOverlay.asStateFlow()
    private var view
        get() = mutableOverlay.value
        set(value) { mutableOverlay.value = value }
    private var wasWaiting = false
    private var initialOpportunity = true
    private var firstNormal = false
    private var previewAtMs = 0L
    private var diagnosticsTarget = 0L
    private var choiceSelection: RuntimeSelection? = null
    private val choicesBySource = mutableMapOf<PlaybackCircleIcon?, List<PlaybackMediaPolicy>>()

    private val runtime get() = attempt.state.value
    private val active get() = currentOwner() && runtime.terminal == null && runtime.failure == null
    private val selected get() = selection()?.takeIf { runtime.firstFrame != null }

    fun observe() {
        if (!active) {
            held.clear()
            view = view.copy(region = if (view.region == PlaybackRegion.PREVIEW) PlaybackRegion.TIMELINE else view.region,
                previewLevel = 0, hideAtMs = null, selectionVisit = null, subtitleVisit = null)
            return
        }
        observeSelection()
        observeSubtitles()
        if (view.region == PlaybackRegion.CIRCLES && !circleEnabled(view.circle)) {
            view = view.copy(circle = PlaybackCircleIcon.HUD)
        }
        if (view.region == PlaybackRegion.DIAGNOSTICS && view.page == PlaybackPage.EVENTS &&
            view.eventsVisit.anchor == null
        ) {
            // Only the first arrival in an empty, active Events visit can move focus.
            runtime.events.firstOrNull()?.let {
                diagnosticsTarget++
                view = view.copy(eventsVisit = PlaybackEventsVisit(it.id, it.id, it.id))
            }
        }
        if (view.region == PlaybackRegion.PREVIEW && runtime.previewPositionMs == null) move(PlaybackRegion.TIMELINE)
        val waiting = runtime.waiting != null
        if (waiting && !wasWaiting) {
            if (firstNormal) initialOpportunity = false
            restartHide()
            if (view.region == PlaybackRegion.PICTURE) move(PlaybackRegion.TIMELINE)
        }
        if (!firstNormal && runtime.firstFrame != null && runtime.engine.playing && !waiting) {
            firstNormal = true
            restartHide(initial = initialOpportunity)
        } else if (!waiting && wasWaiting) {
            restartHide()
        } else if (view.hideAtMs != null && !eligible()) {
            restartHide()
        }
        wasWaiting = waiting
    }

    private fun observeSelection() {
        val selected = selected ?: return
        val visit = view.selectionVisit
        val recover = selected.recovery && selectionChoices(selected, null).isNotEmpty()
        when {
            recover && view.region != PlaybackRegion.RECOVERY &&
                !(visit?.source == null && visit?.revision == selected.revision) -> {
                if (runtime.previewPositionMs != null) attempt.cancelSeekPreview()
                move(PlaybackRegion.RECOVERY)
                view = view.copy(keepPreviousFocused = selected.keepPrevious != null, selectionVisit = null, subtitleVisit = null)
            }
            view.region == PlaybackRegion.RECOVERY && !recover -> closeSelector()
            view.region == PlaybackRegion.RECOVERY && selected.keepPrevious == null ->
                view = view.copy(keepPreviousFocused = false)
            visit != null -> {
                val choices = selectionChoices(selected, visit.source)
                if (visit.revision != selected.revision || choices.isEmpty()) closeSelector()
                else if (visit.focused !in choices) {
                    held.clear()
                    view = view.copy(selectionVisit = visit.copy(focused = choices.first()))
                }
            }
        }
    }

    private fun observeSubtitles() {
        val visit = view.subtitleVisit ?: return
        val current = subtitles()
        if (current.tracks.isEmpty()) closeSelector()
        else if (visit.focused !in current.choices) {
            held.clear()
            view = view.copy(subtitleVisit = visit.copy(focused = current.selected ?: SubtitleChoice.Automatic))
        }
    }

    fun selectionChoices(selection: RuntimeSelection, source: PlaybackCircleIcon?): List<PlaybackMediaPolicy> {
        val previous = choiceSelection
        if (previous?.requested != selection.requested || previous.available !== selection.available ||
            previous.optionsRevision != selection.optionsRevision
        ) {
            choicesBySource.clear()
            choiceSelection = selection
        }
        return choicesBySource.getOrPut(source) { selection.choices(source, videoOption) }
    }

    fun circleEnabled(circle: PlaybackCircleIcon) = when (circle) {
        PlaybackCircleIcon.HUD -> true
        PlaybackCircleIcon.SUBTITLES -> subtitles().tracks.isNotEmpty()
        else -> selected?.let { current -> selectionChoices(current, circle).any { it != current.requested } } == true
    }

    fun activateCircle(circle: PlaybackCircleIcon) {
        if (circle == PlaybackCircleIcon.HUD) {
            activateHud()
            return
        }
        observe()
        if (!active || view.region !in controls || !circleEnabled(circle)) return
        view = view.copy(circle = circle)
        if (circle == PlaybackCircleIcon.SUBTITLES) {
            move(PlaybackRegion.SELECTOR)
            view = view.copy(subtitleVisit = PlaybackSubtitleVisit(subtitles().selected ?: SubtitleChoice.Automatic))
        } else openSelector(circle)
    }

    private fun openSelector(source: PlaybackCircleIcon?) {
        val current = selected ?: return
        val choices = selectionChoices(current, source)
        val focus = current.requested.takeIf { it in choices } ?: choices.firstOrNull() ?: return
        move(PlaybackRegion.SELECTOR)
        view = view.copy(selectionVisit = PlaybackSelectionVisit(source, current.revision, focus))
    }

    private fun closeSelector() {
        view = view.copy(selectionVisit = null, subtitleVisit = null)
        move(PlaybackRegion.CIRCLES)
    }

    fun confirmCandidate(candidate: PlaybackMediaPolicy, offered: PlaybackSelectionVisit) {
        if (!active || view.region != PlaybackRegion.SELECTOR) return
        val visit = view.selectionVisit ?: return
        if (visit.owner !== offered.owner) return
        val current = selected ?: return
        if (visit.revision != current.revision || candidate !in selectionChoices(current, visit.source)) return
        if (candidate == current.requested || confirmSelection(candidate, visit.revision)) closeSelector()
    }

    fun confirmSubtitle(candidate: SubtitleChoice, offered: PlaybackSubtitleVisit) {
        if (!active || view.region != PlaybackRegion.SELECTOR || view.subtitleVisit?.owner !== offered.owner) return
        val current = subtitles()
        if (candidate in current.choices && confirmSubtitle.invoke(candidate)) closeSelector()
    }

    fun chooseAnother() {
        if (active && view.region == PlaybackRegion.RECOVERY) openSelector(null)
    }

    fun keepPrevious() {
        if (!active || view.region != PlaybackRegion.RECOVERY) return
        val current = selected ?: return
        val previous = current.keepPrevious ?: return
        if (confirmSelection(previous, current.revision)) closeSelector()
    }

    fun down(token: Any, key: PlaybackKey) {
        observe()
        if (!active) return
        initialOpportunity = false
        val direction = key.direction != 0 && view.region in timelineOwners
        held[token] = Hold(key, view.region, direction, diagnosticsTarget)
        restartHide()
        if (!direction && key != PlaybackKey.BACK) act(key)
    }

    fun repeat(token: Any, longPress: Boolean) {
        observe()
        val hold = held[token] ?: return
        if (!active || hold.region != view.region || hold.diagnosticsTarget != diagnosticsTarget) return
        if (hold.timelineDirection && longPress) {
            // This physical press can never also perform a short seek.
            held[token] = hold.copy(timelineDirection = false)
            beginPreview(hold.key.direction)
        } else if (view.region == PlaybackRegion.SELECTOR && hold.key in setOf(PlaybackKey.UP, PlaybackKey.DOWN)) {
            act(hold.key)
        } else if (hold.key.direction != 0 && (view.region in horizontalRows ||
                (view.region == PlaybackRegion.DIAGNOSTICS && view.eventsVisit.card != null))) {
            act(hold.key)
        }
    }

    fun up(token: Any, cancelled: Boolean, longPress: Boolean) {
        observe()
        val hold = held.remove(token) ?: return
        if (!active || hold.region != view.region) return
        if (!cancelled && hold.diagnosticsTarget == diagnosticsTarget) {
            when {
                hold.key == PlaybackKey.BACK -> act(PlaybackKey.BACK)
                hold.timelineDirection && longPress -> beginPreview(hold.key.direction)
                hold.timelineDirection -> {
                    attempt.refreshPosition()
                    move(PlaybackRegion.TIMELINE)
                    if (active) attempt.seekBy(10_000L * hold.key.direction)
                }
            }
        }
        observe()
        restartHide()
    }

    fun cancelKeys() {
        if (held.isEmpty()) return
        held.clear()
        restartHide()
    }

    fun systemBack() {
        observe()
        if (!active) return
        initialOpportunity = false
        act(PlaybackKey.BACK)
        restartHide()
    }

    fun touchBack() {
        observe()
        if (!active) return
        when (view.region) {
            PlaybackRegion.SELECTOR -> backFromSelector()
            PlaybackRegion.DIAGNOSTICS -> move(PlaybackRegion.ENTRIES)
            else -> systemBack()
        }
    }

    fun touchPicture() {
        observe()
        if (!active) return
        when {
            view.region == PlaybackRegion.PICTURE -> showTouchControls()
            view.region == PlaybackRegion.DIAGNOSTICS -> move(PlaybackRegion.ENTRIES)
            view.region in controls -> move(PlaybackRegion.PICTURE)
        }
    }

    fun hideTouchControls() {
        observe()
        if (active && view.region in controls && held.isEmpty() && runtime.waiting == null &&
            runtime.firstFrame != null && runtime.intentPlaying && runtime.engine.playing
        ) move(PlaybackRegion.PICTURE)
    }

    fun activateEntry(page: PlaybackPage) {
        observe()
        if (!active || view.region !in controls) return
        initialOpportunity = false
        move(PlaybackRegion.DIAGNOSTICS, page)
    }

    fun touchStop() {
        observe()
        if (active && (view.region in controls || view.region == PlaybackRegion.DIAGNOSTICS)) stop()
    }

    fun touchDiagnosticPage(page: PlaybackPage) {
        observe()
        if (!active || view.region != PlaybackRegion.DIAGNOSTICS || view.page == page) return
        move(PlaybackRegion.DIAGNOSTICS, page)
    }

    fun activateHud() {
        observe()
        if (!active || view.region !in controls) return
        initialOpportunity = false
        move(PlaybackRegion.CIRCLES)
        view = view.copy(hud = !view.hud, circle = PlaybackCircleIcon.HUD)
    }

    fun showTouchControls() {
        observe()
        if (!active || view.region != PlaybackRegion.PICTURE) return
        initialOpportunity = false
        move(PlaybackRegion.TIMELINE)
    }

    fun touchSeek(fraction: Float) {
        observe()
        if (!active || !touchTransportAvailable || !fraction.isFinite()) return
        val duration = runtime.engine.durationMs?.takeIf { it > 0 } ?: return
        initialOpportunity = false
        if (attempt.commitSeek((duration * fraction.coerceIn(0f, 1f)).toLong()) &&
            view.region != PlaybackRegion.DIAGNOSTICS
        ) move(PlaybackRegion.TIMELINE)
        restartHide()
    }

    fun touchSkip(seconds: Int) {
        observe()
        if (!active || !touchTransportAvailable) return
        initialOpportunity = false
        attempt.refreshPosition()
        if (active && touchTransportAvailable) attempt.seekBy(seconds * 1_000L)
        restartHide()
    }

    fun touchPlayPause() {
        observe()
        if (!active) return
        if (view.region == PlaybackRegion.DIAGNOSTICS) attempt.setPlaying(!runtime.intentPlaying)
        else activateTimeline()
    }

    private val touchTransportAvailable get() = view.region in controls || view.region == PlaybackRegion.DIAGNOSTICS

    fun activateTimeline() {
        observe()
        if (!active || (view.region !in controls && view.region != PlaybackRegion.PREVIEW)) return
        initialOpportunity = false
        if (view.region == PlaybackRegion.PREVIEW) runtime.previewPositionMs?.let(::commitPreview)
        else toggle()
        restartHide()
    }

    fun expire(expected: Long) {
        observe()
        if (active && view.hideAtMs == expected && eligible() && now() >= expected) move(PlaybackRegion.PICTURE)
    }

    fun advancePreview() {
        observe()
        if (!active || view.region != PlaybackRegion.PREVIEW) return
        val candidate = runtime.previewPositionMs ?: return
        val duration = runtime.engine.durationMs ?: return
        val at = now()
        val elapsed = (at - previewAtMs).coerceAtLeast(0)
        previewAtMs = at
        // Candidate speed is independent of playback speed and does not issue Media3 seeks.
        val rate = 10L shl (kotlin.math.abs(view.previewLevel) - 1)
        val next = (candidate + elapsed * rate * view.previewLevel.compareTo(0)).coerceIn(0, duration)
        when {
            next == 0L || next == duration -> commitPreview(next)
            next != candidate && !attempt.previewSeek(next) -> cancelPreview()
        }
    }

    private fun beginPreview(direction: Int) {
        attempt.refreshPosition()
        if (!active) return
        move(PlaybackRegion.TIMELINE)
        val position = runtime.engine.positionMs ?: return
        if (!attempt.previewSeek(position)) return
        previewAtMs = now()
        move(PlaybackRegion.PREVIEW)
        view = view.copy(previewLevel = direction)
    }

    private fun commitPreview(position: Long) {
        if (attempt.commitSeek(position)) move(PlaybackRegion.TIMELINE)
    }

    private fun cancelPreview() {
        attempt.refreshPosition()
        if (!active) return
        if (attempt.cancelSeekPreview()) move(PlaybackRegion.TIMELINE)
    }

    private fun act(key: PlaybackKey) {
        if (key == PlaybackKey.BACK && runtime.firstFrame == null) {
            stop()
            return
        }
        when (view.region) {
            PlaybackRegion.PICTURE -> when (key) {
                PlaybackKey.OK -> toggle()
                PlaybackKey.UP -> move(PlaybackRegion.TIMELINE)
                PlaybackKey.DOWN -> move(PlaybackRegion.DIAGNOSTICS, PlaybackPage.OVERVIEW)
                PlaybackKey.BACK -> stop()
                else -> Unit
            }
            PlaybackRegion.TIMELINE -> when (key) {
                PlaybackKey.OK -> toggle()
                PlaybackKey.UP -> move(PlaybackRegion.CIRCLES)
                PlaybackKey.DOWN -> move(PlaybackRegion.ENTRIES, PlaybackPage.OVERVIEW)
                PlaybackKey.BACK -> move(PlaybackRegion.PICTURE)
                else -> Unit
            }
            PlaybackRegion.CIRCLES -> when (key) {
                PlaybackKey.DOWN -> move(PlaybackRegion.TIMELINE)
                PlaybackKey.OK -> activateCircle(view.circle)
                PlaybackKey.LEFT, PlaybackKey.RIGHT -> {
                    val enabled = PlaybackCircleIcon.entries.filter(::circleEnabled)
                    val target = enabled.indexOf(view.circle) + key.direction
                    enabled.getOrNull(target)?.let { view = view.copy(circle = it) }
                }
                PlaybackKey.BACK -> move(PlaybackRegion.PICTURE)
                else -> Unit
            }
            PlaybackRegion.ENTRIES -> when (key) {
                PlaybackKey.LEFT, PlaybackKey.RIGHT -> {
                    val index = (view.page.ordinal + key.direction).coerceIn(0, PlaybackPage.entries.lastIndex)
                    view = view.copy(page = PlaybackPage.entries[index])
                }
                PlaybackKey.UP -> move(PlaybackRegion.TIMELINE)
                PlaybackKey.DOWN, PlaybackKey.OK -> move(PlaybackRegion.DIAGNOSTICS, view.page)
                PlaybackKey.BACK -> move(PlaybackRegion.PICTURE)
            }
            PlaybackRegion.DIAGNOSTICS -> diagnose(key)
            PlaybackRegion.SELECTOR -> {
                val textVisit = view.subtitleVisit
                if (textVisit != null) {
                    when (key) {
                        PlaybackKey.UP, PlaybackKey.DOWN -> {
                            val choices = subtitles().choices
                            val index = choices.indexOf(textVisit.focused) + if (key == PlaybackKey.UP) -1 else 1
                            choices.getOrNull(index)?.let { view = view.copy(subtitleVisit = textVisit.copy(focused = it)) }
                        }
                        PlaybackKey.OK -> confirmSubtitle(textVisit.focused, textVisit)
                        PlaybackKey.BACK -> backFromSelector()
                        else -> Unit
                    }
                    return
                }
                val visit = view.selectionVisit ?: return
                val choices = selected?.let { selectionChoices(it, visit.source) }.orEmpty()
                when (key) {
                    PlaybackKey.UP, PlaybackKey.DOWN -> {
                        val index = choices.indexOf(visit.focused) + if (key == PlaybackKey.UP) -1 else 1
                        choices.getOrNull(index)?.let { view = view.copy(selectionVisit = visit.copy(focused = it)) }
                    }
                    PlaybackKey.OK -> confirmCandidate(visit.focused, visit)
                    PlaybackKey.BACK -> backFromSelector()
                    else -> Unit
                }
            }
            PlaybackRegion.RECOVERY -> when (key) {
                PlaybackKey.LEFT -> if (selected?.keepPrevious != null) view = view.copy(keepPreviousFocused = true)
                PlaybackKey.RIGHT -> view = view.copy(keepPreviousFocused = false)
                PlaybackKey.OK -> if (view.keepPreviousFocused) keepPrevious() else chooseAnother()
                PlaybackKey.BACK -> keepPrevious()
                else -> Unit
            }
            PlaybackRegion.PREVIEW -> when (key) {
                PlaybackKey.LEFT, PlaybackKey.RIGHT -> {
                    advancePreview()
                    if (view.region == PlaybackRegion.PREVIEW) {
                        val next = (view.previewLevel + key.direction).coerceIn(-4, 4)
                        view = view.copy(previewLevel = if (next == 0) key.direction else next)
                    }
                }
                PlaybackKey.OK -> runtime.previewPositionMs?.let(::commitPreview)
                PlaybackKey.BACK -> cancelPreview()
                else -> Unit
            }
        }
    }

    private fun backFromSelector() {
        val visit = view.selectionVisit
        if (visit != null && visit.source == null && selected?.recovery == true) {
            view = view.copy(selectionVisit = null, keepPreviousFocused = false)
            move(PlaybackRegion.RECOVERY)
        } else closeSelector()
    }

    private fun diagnose(key: PlaybackKey) {
        val visit = view.eventsVisit
        val card = visit.card
        when (key) {
            PlaybackKey.LEFT, PlaybackKey.RIGHT -> if (card != null) {
                browseEvents(card, key.direction)
            } else {
                val adjacent = PlaybackPage.entries.getOrNull(view.page.ordinal + key.direction) ?: return
                diagnosticsTarget++
                view = view.copy(page = adjacent, eventsVisit = newEventsVisit(adjacent, focusCard = false))
            }
            PlaybackKey.UP -> if (card != null) {
                diagnosticsTarget++
                view = view.copy(eventsVisit = visit.copy(card = null, remembered = card))
            } else {
                move(PlaybackRegion.ENTRIES)
            }
            PlaybackKey.DOWN -> if (view.page == PlaybackPage.EVENTS && card == null) {
                val events = runtime.events
                val first = visit.firstIndex(events)
                val visible = events.drop(first).take(VisiblePlaybackEvents)
                val target = visible.firstOrNull { it.id == visit.remembered } ?: visible.firstOrNull() ?: return
                diagnosticsTarget++
                view = view.copy(eventsVisit = visit.copy(anchor = events[first].id, card = target.id, remembered = target.id))
            }
            PlaybackKey.BACK -> move(PlaybackRegion.ENTRIES)
            PlaybackKey.OK -> Unit
        }
    }

    private fun browseEvents(card: Long, direction: Int) {
        val events = runtime.events
        val current = events.indexOfFirst { it.id == card }
        if (current == -1) return
        val next = current + direction
        val target = events.getOrNull(next) ?: return
        val visit = view.eventsVisit
        val first = visit.firstIndex(events)
        val anchor = first.coerceIn((next - VisiblePlaybackEvents + 1).coerceAtLeast(0), next)
        view = view.copy(eventsVisit = PlaybackEventsVisit(events[anchor].id, target.id, target.id))
    }

    private fun newEventsVisit(page: PlaybackPage, focusCard: Boolean): PlaybackEventsVisit {
        val first = runtime.events.firstOrNull()?.id.takeIf { page == PlaybackPage.EVENTS }
        return PlaybackEventsVisit(first, first.takeIf { focusCard }, first.takeIf { focusCard })
    }

    private fun toggle() {
        move(PlaybackRegion.TIMELINE)
        attempt.setPlaying(!runtime.intentPlaying)
    }

    private fun move(region: PlaybackRegion, page: PlaybackPage = view.page) {
        if (view.region != region) held.clear()
        val events = if (region == PlaybackRegion.DIAGNOSTICS) newEventsVisit(page, focusCard = true) else PlaybackEventsVisit()
        view = view.copy(region = region, page = page, previewLevel = 0, eventsVisit = events)
        restartHide()
    }

    private fun eligible(): Boolean = active && (view.region in controls || view.region == PlaybackRegion.DIAGNOSTICS) &&
        held.isEmpty() && runtime.waiting == null &&
        (firstNormal || (!initialOpportunity && (runtime.engine.phase == EnginePhase.READY || !runtime.intentPlaying)))

    private fun restartHide(initial: Boolean = false) {
        view = view.copy(hideAtMs = if (eligible()) now() + if (initial) 2_000L else 10_000L else null)
    }

    private val PlaybackKey.direction get() = when (this) {
        PlaybackKey.LEFT -> -1
        PlaybackKey.RIGHT -> 1
        else -> 0
    }

    private companion object {
        val controls = setOf(PlaybackRegion.TIMELINE, PlaybackRegion.CIRCLES, PlaybackRegion.ENTRIES)
        val timelineOwners = setOf(PlaybackRegion.PICTURE, PlaybackRegion.TIMELINE)
        val horizontalRows = setOf(PlaybackRegion.CIRCLES, PlaybackRegion.ENTRIES)
    }
}
