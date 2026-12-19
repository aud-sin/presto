package io.github.aud_sin.presto.tv.playback

import android.view.KeyEvent
import android.view.ViewConfiguration

/** Retains a claimed key through key-up, even if the host has already left that player. */
internal class PlaybackRemote {
    private data class Button(val device: Int, val code: Int)
    private class Press(val downAt: Long, val owner: PlaybackInteraction)
    private val presses = mutableMapOf<Button, Press>()

    fun dispatch(event: KeyEvent, owner: PlaybackInteraction?): Boolean {
        val key = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> PlaybackKey.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> PlaybackKey.RIGHT
            KeyEvent.KEYCODE_DPAD_UP -> PlaybackKey.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> PlaybackKey.DOWN
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> PlaybackKey.OK
            KeyEvent.KEYCODE_BACK -> PlaybackKey.BACK
            else -> return false
        }
        val button = Button(event.deviceId, event.keyCode)
        val existing = presses[button]
        val longPress = event.isLongPress || event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0 && existing?.downAt != event.downTime) {
                    existing?.let { it.owner.up(it, cancelled = true, longPress = false) }
                    presses.remove(button)
                    if (owner == null) return false
                    val press = Press(event.downTime, owner)
                    presses[button] = press
                    owner.down(press, key)
                } else if (existing?.downAt == event.downTime && existing.owner === owner) {
                    existing.owner.repeat(existing, longPress)
                }
            }
            KeyEvent.ACTION_UP -> if (existing?.downAt == event.downTime) {
                presses.remove(button)
                if (existing.owner === owner) existing.owner.up(existing, event.isCanceled, longPress)
            }
        }
        return existing?.downAt == event.downTime || owner != null
    }
}
