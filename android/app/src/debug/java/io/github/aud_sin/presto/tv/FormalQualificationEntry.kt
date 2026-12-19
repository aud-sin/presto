package io.github.aud_sin.presto.tv

import android.util.Log
import android.view.KeyEvent
import io.github.aud_sin.presto.tv.playback.FormalPlaybackQualification
import io.github.aud_sin.presto.tv.playback.history.PlaybackReportStore
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

private var qualificationReports: PlaybackReportStore? = null

/** A local run-as grant authorises one key activation of the ordinary Setup receiver. */
internal fun MainActivity.receiveFormalQualificationKey(event: KeyEvent): Boolean {
    if (event.keyCode != KeyEvent.KEYCODE_F9 || event.action != KeyEvent.ACTION_UP || event.isCanceled) return false
    val setup = (application as PrestoApplication).playbackSetup ?: return false
    val grant = filesDir.resolve("formal-playback-qualification.once")
    if (!grant.isFile || grant.length() > 64) return false
    val mode = try {
        grant.readText().trim()
    } catch (_: IOException) {
        return false
    }
    if (!grant.delete()) return false
    val qualification = when (mode) {
        "" -> {
            val store = qualificationReports ?: PlaybackReportStore(noBackupFilesDir.resolve("formal-qualification"))
                .also { qualificationReports = it }
            FormalPlaybackQualification.Isolated(store)
        }
        "production" -> FormalPlaybackQualification.Production()
        "production-fail-once" -> {
            val pending = AtomicBoolean(true)
            FormalPlaybackQualification.Production {
                if (pending.getAndSet(false)) throw IOException("Debug qualification interrupted the first Report commit.")
            }
        }
        else -> return true
    }
    val result = setup.confirmFormalPlay(setup.context.configuration.value, qualification) {
        Log.i("PrestoFormal", "admission=${it?.name ?: "ESTABLISHED"}")
    }
    if (result != null) Log.i("PrestoFormal", "admission=$result")
    return true
}
