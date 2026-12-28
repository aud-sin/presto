package io.github.aud_sin.presto.tv.ui

import io.github.aud_sin.presto.tv.R

internal enum class Destination(val label: Int, val icon: Int) {
    BENCHMARK(R.string.nav_benchmark, R.drawable.ic_benchmark),
    PLAYBACK(R.string.nav_playback, R.drawable.ic_video_quality),
    HISTORY(R.string.nav_history, R.drawable.ic_history),
    DIAGNOSTICS(R.string.nav_diagnostics, R.drawable.ic_diagnostics),
    SETTINGS(R.string.nav_settings, R.drawable.ic_settings),
}

internal fun drawerExit(
    isOpen: Boolean,
    confirmed: Destination?,
    current: Destination,
    controlsLocked: Boolean,
    allowCollapsedSelection: Boolean = false,
): Destination? {
    if (!isOpen && !(allowCollapsedSelection && confirmed != null)) return null
    return if (controlsLocked) current else confirmed ?: current
}
