package io.github.aud_sin.presto.tv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onGloballyPositioned
import kotlinx.coroutines.flow.first

internal fun <T> focusOrder(previous: T?, available: List<T>): List<T> =
    if (previous != null && previous in available) listOf(previous) + available.filterNot { it == previous }
    else available

internal class TvPageFocus {
    private val controls = linkedMapOf<Any, () -> Boolean>()
    private val placedControls = mutableStateMapOf<Any, () -> Boolean>()
    private var lastFocused: Any? = null
    val previousId get() = lastFocused

    fun register(id: Any, request: () -> Boolean) = register(id, placed = false, request = request)

    fun register(id: Any, placed: Boolean, request: () -> Boolean) {
        controls[id] = request
        if (placed) placedControls[id] = request
    }

    fun unregister(id: Any, request: () -> Boolean) {
        controls.remove(id, request)
        placedControls.remove(id, request)
    }

    fun record(id: Any) {
        lastFocused = id
    }

    fun reset() {
        lastFocused = null
    }

    fun restorePrevious(): Boolean = controls[lastFocused]?.invoke() == true

    fun restoreControl(id: Any): Boolean = controls[id]?.invoke() == true

    suspend fun restorePlacedControl(id: Any) {
        snapshotFlow { placedControls[id] }.first { request -> request?.invoke() == true }
    }

    fun restoreAvailable(preferred: Any, available: Collection<Any>): Boolean {
        val target = lastFocused?.takeIf { it in available } ?: preferred
        return restoreControl(target)
    }

    fun restore(preferred: Any? = null): Boolean =
        focusOrder(lastFocused?.takeIf(controls::containsKey) ?: preferred, controls.keys.toList())
            .any { controls[it]?.invoke() == true }
}

internal val LocalTvPageFocus = staticCompositionLocalOf<TvPageFocus?> { null }

@Composable
internal fun Modifier.focusOnFirstPlacement(requester: FocusRequester): Modifier {
    if (LocalMobileCompatibility.current) return this
    var pending by remember(requester) { mutableStateOf(true) }
    return onGloballyPositioned {
        if (pending) {
            pending = false
            requester.requestFocus()
        }
    }
}

@Composable
internal fun Modifier.trackTvFocus(id: Any?, enabled: Boolean = true, afterPlacement: Boolean = false): Modifier {
    val page = LocalTvPageFocus.current
    if (page == null || id == null || !enabled) return this
    val requester = remember(page, id) { FocusRequester() }
    var placed by remember(requester) { mutableStateOf(false) }
    DisposableEffect(page, id, requester, afterPlacement, placed) {
        val request = { requester.requestFocus() }
        if (!afterPlacement || placed) page.register(id, placed = afterPlacement, request = request)
        onDispose { page.unregister(id, request) }
    }
    val placement = if (afterPlacement) Modifier.onGloballyPositioned { placed = true } else Modifier
    return then(placement).focusRequester(requester).onFocusChanged { if (it.isFocused) page.record(id) }
}
