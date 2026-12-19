package io.github.aud_sin.presto.tv.ui

import io.github.aud_sin.presto.tv.ui.PlaybackReportCommand.*
import io.github.aud_sin.presto.tv.ui.PlaybackReportKey.*
import org.junit.Assert.*
import org.junit.Test

class PlaybackReportInputTest {
    private val input = PlaybackReportInput()

    @Test fun heldDownAtTheBoundaryMustBeReleasedBeforeMovingToTheFooter() {
        val down = button(DOWN)
        assertEquals(SCROLL_DOWN, input.down(down, 10, false, reading = true, atBottom = false))
        assertEquals(SCROLL_DOWN, input.down(down, 10, true, reading = true, atBottom = false))
        assertNull(input.down(down, 10, true, reading = true, atBottom = true))
        assertNull(input.down(down, 10, false, reading = true, atBottom = true))
        assertNull(input.up(down, 10, false, reading = true))
        assertEquals(FOOTER, input.down(down, 20, false, reading = true, atBottom = true))
        assertNull(input.up(down, 20, false, reading = false))
    }

    @Test fun okTransfersFocusWithOnePressAndActivatesWithAnother() {
        val ok = button(OK)
        assertEquals(FOOTER, input.down(ok, 10, false, reading = true, atBottom = false))
        assertTrue(input.owns(ok, 10))
        assertFalse(input.owns(ok, 20))
        assertNull(input.down(ok, 10, true, reading = false, atBottom = false))
        assertNull(input.up(ok, 10, false, reading = false))
        assertFalse(input.owns(ok, 10))
        assertNull(input.down(ok, 20, false, reading = false, atBottom = false))
        assertNull(input.down(ok, 20, true, reading = false, atBottom = false))
        assertEquals(LEAVE, input.up(ok, 20, false, reading = false))
        assertNull(input.up(ok, 20, false, reading = false))
    }

    @Test fun upRestoresReadingWithoutReusingTheHeldPressToScroll() {
        val up = button(UP)
        assertEquals(READING, input.down(up, 10, false, reading = false, atBottom = true))
        assertNull(input.down(up, 10, true, reading = true, atBottom = true))
        assertNull(input.up(up, 10, false, reading = true))
        assertEquals(SCROLL_UP, input.down(up, 20, false, reading = true, atBottom = true))
        for (key in listOf(LEFT, RIGHT)) assertNull(input.down(button(key), 30, false, reading = true, atBottom = true))
    }

    @Test fun backAndCancelledOrUnmatchedReleasesCannotNavigateTwice() {
        val back = button(BACK)
        val ok = button(OK)
        assertNull(input.up(back, 10, false, reading = true))
        assertNull(input.down(back, 20, false, reading = true, atBottom = false))
        assertNull(input.up(back, 20, true, reading = true))
        assertNull(input.down(back, 30, false, reading = true, atBottom = false))
        assertNull(input.down(back, 30, true, reading = true, atBottom = false))
        assertNull(input.up(back, 20, false, reading = true))
        assertEquals(LEAVE, input.up(back, 30, false, reading = true))
        assertNull(input.up(back, 30, false, reading = true))
        assertNull(input.down(ok, 40, false, reading = false, atBottom = false))
        assertNull(input.up(ok, 40, true, reading = false))
    }

    private fun button(key: PlaybackReportKey) = PlaybackReportInput.Button(1, key.ordinal, key)
}
