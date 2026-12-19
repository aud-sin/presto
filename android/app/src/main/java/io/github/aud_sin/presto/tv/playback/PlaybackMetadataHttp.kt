package io.github.aud_sin.presto.tv.playback

import android.os.SystemClock
import android.util.Log
import io.github.aud_sin.presto.tv.BuildConfig
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.isPublicProbePeer
import java.net.Inet4Address
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient

/** The app's ordinary public Catalogue and Master client. It has no measurement owner. */
internal class PlaybackMetadataHttp(private val route: () -> Any?) {
    private val currentRoute = AtomicReference<Any?>()
    private val executor = Dispatchers.IO.asExecutor()
    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .dns { host ->
            Dns.SYSTEM.lookup(host).filterIsInstance<Inet4Address>().filter { it.isPublicProbePeer() }
                .takeIf { it.isNotEmpty() } ?: throw UnknownHostException("No usable default-route IPv4 address.")
        }
        .connectionPool(ConnectionPool(3, 30, TimeUnit.SECONDS))
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .fastFallback(false)
        .addNetworkInterceptor(::preparationServiceResponse)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    fun read(task: HttpTask, control: ProbeControl, timeoutMs: Int): HttpReply {
        val observed = route()
        if (currentRoute.getAndSet(observed) != observed) retireIdleConnections()
        return readPlaybackPreparation(task, control, timeoutMs, SystemClock::elapsedRealtime, executor, { null },
            transportRoute = "app_default_unverified", newCall = client::newCall).reply.also { reply ->
                if (BuildConfig.DEBUG) Log.i("PrestoPreparation", "role=${task.kind} host=${reply.transfer.hostname} " +
                    "status=${reply.transfer.status} outcome=${reply.transfer.outcome} bytes=${reply.transfer.bytes}")
            }
    }

    fun retireIdleConnections() = client.connectionPool.evictAll()
}
