package io.github.aud_sin.presto.tv.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.aud_sin.presto.tv.playback.history.PlaybackReport
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class PlaybackReportOpen { OPENED, UNAVAILABLE, CANCELLED }

/** Main-thread navigation state belonging to the current Activity composition. */
internal class PlaybackReportNavigation(private val store: PlaybackReportStore) {
    private var opened by mutableStateOf<PlaybackReport?>(null)
    private var validated by mutableStateOf(false)
    private var foreground = false
    private var visit = 0L

    val removedRecords get() = store.removedRecords
    val recordId get() = opened?.let { "${it.id}.json" }
    val visibleReport get() = opened.takeIf { validated && recordId !in removedRecords.value }
    var returnToSource by mutableStateOf<String?>(null)
        private set

    suspend fun open(id: String, stillSelected: () -> Boolean = { true }): PlaybackReportOpen {
        if (!foreground || opened != null) return PlaybackReportOpen.CANCELLED
        val request = ++visit
        val record = withContext(Dispatchers.IO) { store.readCommitted(id) }
        if (request != visit || !stillSelected()) return PlaybackReportOpen.CANCELLED
        if (record == null || id in removedRecords.value) return PlaybackReportOpen.UNAVAILABLE
        returnToSource = null
        opened = record
        validated = true
        return PlaybackReportOpen.OPENED
    }

    fun pause() {
        foreground = false
        validated = false
        visit++
    }

    suspend fun resume() {
        foreground = true
        val id = recordId ?: return
        val request = ++visit
        val record = withContext(Dispatchers.IO) { store.readCommitted(id) }
        if (request != visit) return
        if (record == null || id in removedRecords.value) leave()
        else {
            opened = record
            validated = true
        }
    }

    fun retireRemovedRecord() {
        if (recordId in removedRecords.value) leave()
    }

    fun leave() {
        val id = recordId ?: return
        visit++
        validated = false
        opened = null
        returnToSource = id
    }

    fun takeReturnToSource(): String? = returnToSource.also { returnToSource = null }

    fun destinationForStateSave(current: Destination) = if (recordId != null) Destination.BENCHMARK else current
}
