package io.github.aud_sin.presto.tv

import android.content.Context
import android.os.SystemClock
import io.github.aud_sin.presto.tv.geoip.AtomicGeoIpStorage
import io.github.aud_sin.presto.tv.geoip.GeoIpClock
import io.github.aud_sin.presto.tv.geoip.GeoIpFoundation
import io.github.aud_sin.presto.tv.geoip.GeoIpLocationResolver
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

internal object AndroidGeoIp {
    private const val NOTICE_VERSION = "2"
    private var opened: GeoIpFoundation? = null

    /** Open on a worker thread once the caller has an applicable approved notice version. */
    @Synchronized
    fun open(context: Context): GeoIpFoundation {
        return opened ?: create(context.applicationContext).also { opened = it }
    }

    private fun create(context: Context): GeoIpFoundation {
        val clock = object : GeoIpClock {
            override fun utcMs() = System.currentTimeMillis()
            override fun elapsedMs() = SystemClock.elapsedRealtime()
        }
        return GeoIpFoundation(
            GeoIpLocationResolver(AndroidNativePop.open(context.assets)),
            androidGeoIpLookup(),
            AtomicGeoIpStorage(File(context.noBackupFilesDir, "geoip")),
            clock,
            NOTICE_VERSION,
            CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
    }
}
