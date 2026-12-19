package io.github.aud_sin.presto.tv

import android.os.SystemClock
import android.util.Log
import io.github.aud_sin.presto.tv.geoip.FreeIpApiClient
import io.github.aud_sin.presto.tv.geoip.GeoIpLookup
import io.github.aud_sin.presto.tv.geoip.GeoIpOutcome
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Call
import okhttp3.EventListener

internal fun androidGeoIpLookup(): GeoIpLookup =
    if (BuildConfig.GEO_IP_QUALIFICATION) qualificationLookup() else FreeIpApiClient()

/** Private, single-process qualification accounting with no address, body or geography logging. */
private fun qualificationLookup(): GeoIpLookup {
    val calls = AtomicInteger()
    val transmissions = AtomicInteger()
    val bytes = AtomicLong()
    var startedAtMs: Long? = null
    val events = object : EventListener() {
        override fun callStart(call: Call) {
            Log.i("PrestoGeoIp", "calls=${calls.incrementAndGet()}")
        }

        override fun requestHeadersStart(call: Call) {
            Log.i("PrestoGeoIp", "transmissions=${transmissions.incrementAndGet()}")
        }
    }
    val client = FreeIpApiClient(events) { bytes.addAndGet(it) }
    return GeoIpLookup { address, start ->
        val before = calls.get()
        var outcome = "cancelled"
        try {
            client.lookup(address) { enqueue ->
                val now = SystemClock.elapsedRealtime()
                val elapsed = now - (startedAtMs ?: now)
                if (calls.get() >= 120 || transmissions.get() >= 120 ||
                    elapsed > 30 * 60_000L - 3_000L || bytes.get() > 120 * 32_768L - 32_768L) false
                else start {
                    if (startedAtMs == null) startedAtMs = now
                    enqueue()
                }
            }.also {
                outcome = when (it) {
                    is GeoIpOutcome.Success -> if (it.geography.isProxy == true) "proxy" else "valid"
                    is GeoIpOutcome.Failure -> listOfNotNull(it.category.name, it.status).joinToString("-")
                    GeoIpOutcome.Cancelled -> "cancelled"
                }
            }
        } finally {
            if (calls.get() > before) Log.i("PrestoGeoIp",
                "family=${address.family} outcome=$outcome calls=${calls.get()} transmissions=${transmissions.get()} " +
                    "bodyBytes=${bytes.get()} elapsedMs=${SystemClock.elapsedRealtime() - requireNotNull(startedAtMs)}")
        }
    }
}
