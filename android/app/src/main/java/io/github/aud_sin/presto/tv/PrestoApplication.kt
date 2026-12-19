package io.github.aud_sin.presto.tv

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.aud_sin.presto.tv.playback.PlaybackFeature
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportStore
import io.github.aud_sin.presto.tv.ui.HistoryBrowsing
import io.github.aud_sin.presto.tv.ui.PlaybackSetupHost
import io.github.aud_sin.presto.tv.ui.UiPreferencesStore

class PrestoApplication : Application() {
    internal val playbackReports by lazy { PlaybackReportStore(noBackupFilesDir) }
    internal val historyBrowsing by lazy { HistoryBrowsing() }
    internal val preferences by lazy { UiPreferencesStore.open(this) }

    internal lateinit var playback: PlaybackFeature
        private set

    internal var playbackSetup by mutableStateOf<PlaybackSetupHost?>(null)
        private set

    internal fun enterPlaybackSetup(): Boolean {
        val setup = playback.enterUserSetup() ?: return false
        if (playbackSetup?.context !== setup) playbackSetup = PlaybackSetupHost(playback, setup)
        return true
    }

    internal fun leavePlaybackSetup(host: PlaybackSetupHost): Boolean {
        if (playbackSetup !== host || !host.leave()) return false
        playbackSetup = null
        return true
    }

    override fun onCreate() {
        super.onCreate()
        playback = PlaybackFeature.open(this) { playbackReports }
    }
}
