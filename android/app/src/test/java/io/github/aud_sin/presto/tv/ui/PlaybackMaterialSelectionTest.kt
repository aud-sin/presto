package io.github.aud_sin.presto.tv.ui

import android.view.KeyEvent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.focus.FocusDirection
import io.github.aud_sin.presto.tv.measurement.CataloguePreview
import io.github.aud_sin.presto.tv.measurement.PreviewAvailability
import io.github.aud_sin.presto.tv.measurement.PreviewCatalogueView
import io.github.aud_sin.presto.tv.measurement.PreviewMetadata
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialIdentity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackMaterialSelectionTest {
    @Test fun videoNumbersRestartInEachVisibleCollisionGroup() {
        val rows = listOf("Dolby Vision", "Dolby Vision", "SDR", "SDR", "HDR10")
            .map { "1080p · $it" to "4.0 Mbps" }
        assertEquals(mapOf(0 to 1, 1 to 2, 2 to 1, 3 to 2), duplicateVideoNumbers(rows))
        assertEquals(emptyMap<Int, Int>(), duplicateVideoNumbers(rows.distinct()))
    }

    @Test fun initialFocusUsesOnlySelectablePreviewsFromTheProgramme() {
        val blocked = row("preview.blocked", PreviewAvailability.UNAVAILABLE)
        val unchecked = row("preview.unchecked", PreviewAvailability.UNCHECKED)
        val available = row("preview.available", PreviewAvailability.AVAILABLE)
        val view = PreviewCatalogueView(programme, listOf(blocked, unchecked, available), null)
        assertEquals(identity(available), trailerInitialFocus(view, identity(available), watchEnabled = true))
        assertEquals(identity(unchecked), trailerInitialFocus(view, identity(blocked), watchEnabled = true))
        assertEquals(identity(unchecked),
            trailerInitialFocus(view, SetupMaterialIdentity("another.show", available.metadata.id), watchEnabled = true))
        val empty = view.copy(previews = listOf(blocked))
        assertEquals(PlaybackSetupControl.WATCH_ON_APPLE_TV, trailerInitialFocus(empty, null, watchEnabled = true))
        assertEquals(PlaybackSetupControl.DONE, trailerInitialFocus(empty, null, watchEnabled = false))
    }

    @Test fun focusRestorationRevealsTheEntireOffScreenItemBeforeRequestingFocus() = runBlocking {
        val focus = TvPageFocus()
        val calls = mutableListOf<String>()
        var offset = 95
        focus.register("preview") { calls += "focus"; true }
        restoreMaterialFocus(focus, "preview", 7,
            visible = { fullyVisible(offset, 40, 0, 100) },
            reveal = { index ->
                assertEquals(7, index)
                calls += "scroll"
                offset = 60
            },
            awaitFrame = { calls += "layout" })
        assertEquals(listOf("scroll", "layout", "focus"), calls)
        calls.clear()
        restoreMaterialFocus(focus, "preview", 7,
            visible = { fullyVisible(offset, 40, 0, 100) },
            reveal = { error("An already visible item must preserve the viewport.") },
            awaitFrame = { calls += "layout" })
        assertEquals(listOf("layout", "focus"), calls)
    }

    @Test fun emptyBackFocusYieldsToTheFirstSelectableOrLockedPreviewWhenChoicesArrive() {
        val first = row("preview.first", PreviewAvailability.UNCHECKED)
        val locked = row("preview.locked", PreviewAvailability.AVAILABLE)
        val view = PreviewCatalogueView(programme, listOf(first, locked), null)
        val back = PlaybackSetupControl.DONE
        assertEquals(back, trailerFocusTarget(view.copy(previews = emptyList()), null, null, false, false, false))
        assertEquals(identity(first), trailerFocusTarget(view, null, back, false, false, false))
        assertEquals(identity(locked), trailerFocusTarget(view, identity(locked), back, false, true, false))
        assertEquals(back, trailerFocusTarget(view, identity(locked), back, false, true, true))
    }

    @Test fun externalReturnKeepsValidFocusAndFallsBackFromMissingControls() {
        val first = row("preview.first", PreviewAvailability.AVAILABLE)
        val locked = row("preview.locked", PreviewAvailability.AVAILABLE)
        val view = PreviewCatalogueView(programme, listOf(first, locked), null)
        val watch = PlaybackSetupControl.WATCH_ON_APPLE_TV
        assertEquals(watch, trailerFocusTarget(view, identity(locked), watch, false, true, true))
        assertEquals(identity(first), trailerFocusTarget(view, identity(locked), identity(first), false, true, true))
        assertEquals(identity(locked), trailerFocusTarget(view, identity(locked), watch, false, false, true))
        val empty = view.copy(previews = emptyList())
        assertEquals(watch, trailerFocusTarget(empty, null, identity(first), false, true, true))
        assertEquals(PlaybackSetupControl.DONE, trailerFocusTarget(empty, null, watch, false, false, true))
    }

    @Test fun emptyEntryMovesFromBackToWatchWhenThePlacedActionBecomesAvailable() = runBlocking {
        withTimeout(2_000) {
            val view = PreviewCatalogueView(programme, emptyList(), null)
            val focus = TvPageFocus()
            val back = PlaybackSetupControl.DONE
            val watch = PlaybackSetupControl.WATCH_ON_APPLE_TV
            focus.register(back, placed = true) { focus.record(back); true }
            val fallback = trailerFocusTarget(view, null, null, working = false, watchEnabled = false, keepBack = true)
            restoreTrailerFocus(focus, fallback, -1, { false }) { error("The header has no Preview to reveal.") }
            assertEquals(back, focus.previousId)

            val target = trailerFocusTarget(view, null, focus.previousId, working = false, watchEnabled = true, keepBack = false)
            val restore = launch(start = CoroutineStart.UNDISPATCHED) {
                restoreTrailerFocus(focus, target, -1, { false }) { error("The header has no Preview to reveal.") }
            }
            assertFalse(restore.isCompleted)
            Snapshot.withMutableSnapshot {
                focus.register(watch, placed = true) { focus.record(watch); true }
            }
            restore.join()
            assertEquals(watch, focus.previousId)
            assertTrue(focus.restoreControl(back))
        }
    }

    @Test fun trailerRestoreWaitsForVisibilityAndPlacementAndChecksFocusSuccess() = runBlocking {
        withTimeout(2_000) {
            val focus = TvPageFocus()
            val visible = mutableStateOf(false)
            val calls = mutableListOf<String>()
            val declined = CompletableDeferred<Unit>()
            val restore = launch(start = CoroutineStart.UNDISPATCHED) {
                restoreTrailerFocus(focus, "preview", 7, { visible.value }) {
                    assertEquals(7, it)
                    calls += "scroll"
                }
            }
            assertEquals(listOf("scroll"), calls)
            Snapshot.withMutableSnapshot { visible.value = true }
            focus.register("preview") { error("The card must be placed before requesting focus.") }
            yield()
            assertFalse(restore.isCompleted)
            val refused = {
                calls += "declined"
                declined.complete(Unit)
                false
            }
            Snapshot.withMutableSnapshot { focus.register("preview", placed = true, request = refused) }
            declined.await()
            assertFalse(restore.isCompleted)
            Snapshot.withMutableSnapshot {
                focus.unregister("preview", refused)
                focus.register("preview", placed = true) { calls += "focus"; true }
            }
            restore.join()
            assertEquals(listOf("scroll", "declined", "focus"), calls)
        }
    }

    @Test fun onlyTheOutwardDirectionIsBlockedAtEitherSelectableEnd() {
        val first = SetupMaterialIdentity(programme, "preview.first")
        val middle = SetupMaterialIdentity(programme, "preview.middle")
        val last = SetupMaterialIdentity(programme, "preview.last")
        val rail = listOf(first, middle, last)
        assertTrue(trailerRailBoundary(first, rail, FocusDirection.Left))
        assertFalse(trailerRailBoundary(first, rail, FocusDirection.Right))
        assertFalse(trailerRailBoundary(middle, rail, FocusDirection.Left))
        assertFalse(trailerRailBoundary(middle, rail, FocusDirection.Right))
        assertFalse(trailerRailBoundary(last, rail, FocusDirection.Left))
        assertTrue(trailerRailBoundary(last, rail, FocusDirection.Right))
        assertTrue(trailerRailBoundary(first, listOf(first), FocusDirection.Right))
        assertFalse(trailerRailBoundary(last, rail, FocusDirection.Up))
    }

    @Test fun anOkReleaseCannotCarryAcrossAControlOrVisitChange() {
        val press = MaterialSelectionPress()
        val key = KeyEvent.KEYCODE_DPAD_CENTER
        assertFalse(press.accept(KeyEvent.ACTION_UP, key, 1, 100, 0, false))
        assertTrue(press.accept(KeyEvent.ACTION_DOWN, key, 1, 100, 0, false))
        assertFalse(press.accept(KeyEvent.ACTION_DOWN, key, 1, 100, 1, false))
        press.clear()
        assertFalse(press.accept(KeyEvent.ACTION_UP, key, 1, 100, 0, false))
        assertTrue(press.accept(KeyEvent.ACTION_DOWN, key, 1, 200, 0, false))
        assertFalse(press.accept(KeyEvent.ACTION_UP, key, 1, 200, 0, true))
        assertTrue(press.accept(KeyEvent.ACTION_DOWN, key, 1, 300, 0, false))
        assertTrue(press.accept(KeyEvent.ACTION_UP, key, 1, 300, 0, false))
        assertFalse(press.accept(KeyEvent.ACTION_UP, key, 1, 300, 0, false))
    }

    private fun row(id: String, availability: PreviewAvailability) =
        CataloguePreview(PreviewMetadata(id, programme, id, null, null, null, null), availability)

    private fun identity(row: CataloguePreview) = SetupMaterialIdentity(programme, row.metadata.id)

    private companion object {
        const val programme = "fixture.show"
    }
}
