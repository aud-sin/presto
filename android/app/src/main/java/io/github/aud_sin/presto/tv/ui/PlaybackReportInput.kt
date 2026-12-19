package io.github.aud_sin.presto.tv.ui

internal enum class PlaybackReportKey { UP, DOWN, LEFT, RIGHT, OK, BACK }
internal enum class PlaybackReportCommand { SCROLL_UP, SCROLL_DOWN, READING, FOOTER, LEAVE }

/** Keep the owner of each physical key press until its matching release. */
internal class PlaybackReportInput {
    data class Button(val device: Int, val code: Int, val key: PlaybackReportKey)
    private data class Press(val downTime: Long, val reading: Boolean)

    private val held = mutableMapOf<Button, Press>()

    fun owns(button: Button, downTime: Long): Boolean = held[button]?.downTime == downTime

    fun down(button: Button, downTime: Long, repeat: Boolean, reading: Boolean, atBottom: Boolean): PlaybackReportCommand? {
        val first = !repeat && !owns(button, downTime)
        if (first) held[button] = Press(downTime, reading)
        val press = held[button]?.takeIf { it.downTime == downTime } ?: return null
        if (press.reading != reading) return null
        return when (button.key) {
            PlaybackReportKey.UP -> if (reading) PlaybackReportCommand.SCROLL_UP
                else PlaybackReportCommand.READING.takeIf { first }
            PlaybackReportKey.DOWN -> when {
                !reading -> null
                !atBottom -> PlaybackReportCommand.SCROLL_DOWN
                first -> PlaybackReportCommand.FOOTER
                else -> null
            }
            PlaybackReportKey.OK -> PlaybackReportCommand.FOOTER.takeIf { first && reading }
            else -> null
        }
    }

    fun up(button: Button, downTime: Long, cancelled: Boolean, reading: Boolean): PlaybackReportCommand? {
        val press = held[button]?.takeIf { it.downTime == downTime } ?: return null
        held.remove(button)
        return PlaybackReportCommand.LEAVE.takeIf { !cancelled &&
            (button.key == PlaybackReportKey.BACK || button.key == PlaybackReportKey.OK && !press.reading && !reading) }
    }
}
