package io.github.aud_sin.presto.tv.network

import android.net.DnsResolver
import android.net.Network
import android.os.CancellationSignal
import android.system.ErrnoException
import android.system.OsConstants
import androidx.annotation.RequiresApi
import io.github.aud_sin.presto.tv.measurement.DnsRecordType
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.PlatformDnsResult
import java.net.InetAddress
import java.net.UnknownHostException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import org.xbill.DNS.Rcode

internal val legacyNetworkDns = LegacyNetworkDns()
private val platformDnsCallbacks = Dispatchers.IO.asExecutor()

internal class LegacyNetworkDns {
    private val inFlight = AtomicBoolean()

    fun lookup(
        timeoutMs: Int, control: ProbeControl, begin: () -> Boolean, resolve: () -> List<InetAddress>,
    ): PlatformDnsResult {
        if (!inFlight.compareAndSet(false, true)) {
            return PlatformDnsResult(DnsStatus.NETWORK_UNAVAILABLE,
                detail = "A previous Android address lookup is still in progress.")
        }
        var submitted = false
        try {
            return awaitPlatformDns(timeoutMs, control, begin) { complete ->
                Thread({
                    val result = try {
                        PlatformDnsResult(DnsStatus.ANSWERED, resolve())
                    } catch (_: UnknownHostException) {
                        PlatformDnsResult(DnsStatus.DNS_ERROR, detail = "Android could not resolve the hostname.")
                    } catch (_: RuntimeException) {
                        platformFailure()
                    } finally {
                        inFlight.set(false)
                    }
                    complete(result)
                }, "Presto Android address lookup").apply { isDaemon = true }.start()
                submitted = true
            }
        } finally {
            if (!submitted) inFlight.set(false)
        }
    }
}

@RequiresApi(29)
internal fun queryAndroidDns(
    network: Network, host: String, recordType: DnsRecordType,
    timeoutMs: Int, control: ProbeControl, begin: () -> Boolean,
): PlatformDnsResult {
    val signal = CancellationSignal()
    val type = if (recordType == DnsRecordType.A) DnsResolver.TYPE_A else DnsResolver.TYPE_AAAA
    return awaitPlatformDns(timeoutMs, control, begin, cancel = signal::cancel) { complete ->
        DnsResolver.getInstance().query(network, host, type, DnsResolver.FLAG_EMPTY, platformDnsCallbacks, signal,
            object : DnsResolver.Callback<List<InetAddress>> {
                override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                    val code = Rcode.string(rcode)
                    complete(if (rcode == Rcode.NOERROR) PlatformDnsResult(DnsStatus.ANSWERED, answer, rcode = code)
                    else PlatformDnsResult(DnsStatus.DNS_ERROR, detail = "Android reported DNS $code.", rcode = code))
                }

                override fun onError(error: DnsResolver.DnsException) {
                    val result = when {
                        error.code == DnsResolver.ERROR_PARSE -> PlatformDnsResult(DnsStatus.INVALID_RESPONSE,
                            detail = "Android could not parse the DNS response.")
                        (error.cause as? ErrnoException)?.errno == OsConstants.ETIMEDOUT -> platformTimeout()
                        else -> platformFailure()
                    }
                    complete(result)
                }
            })
    }
}

internal fun awaitPlatformDns(
    timeoutMs: Int, control: ProbeControl, begin: () -> Boolean, cancel: () -> Unit = {},
    submit: ((PlatformDnsResult) -> Unit) -> Unit,
): PlatformDnsResult {
    val ready = CountDownLatch(1)
    val completion = AtomicReference<Pair<Long, PlatformDnsResult>>()
    val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
    return try {
        control.during(ready::countDown) {
            control.stopReason?.let { return@during platformInterrupted(it) }
            if (!begin()) {
                return@during PlatformDnsResult(DnsStatus.BUDGET_LIMITED, detail = "The request limit was reached.")
            }
            control.stopReason?.let { return@during platformInterrupted(it) }
            val startedUtc = Instant.now()
            val started = System.nanoTime()
            var submitted = false
            val result = try {
                submit { answer ->
                    val elapsed = System.nanoTime() - started
                    if (elapsed < timeoutNanos && control.stopped == null &&
                        completion.compareAndSet(null, elapsed to answer)) ready.countDown()
                }
                submitted = true
                ready.await(timeoutNanos - (System.nanoTime() - started), TimeUnit.NANOSECONDS)
                val finished = completion.get()
                val reason = control.stopReason
                when {
                    reason != null -> platformInterrupted(reason)
                    finished == null -> platformTimeout()
                    else -> finished.second.copy(elapsedMs = TimeUnit.NANOSECONDS.toMillis(finished.first))
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                control.stop("Interrupted while waiting for Android DNS.")
                platformInterrupted(requireNotNull(control.stopReason))
            } catch (_: RuntimeException) {
                control.stopReason?.let(::platformInterrupted) ?: platformFailure()
            }
            val stoppedWaiting = result.status == DnsStatus.INTERRUPTED || result.status == DnsStatus.TIMEOUT
            val elapsed = if (stoppedWaiting || completion.get() == null) elapsedMs(started) else result.elapsedMs
            if (stoppedWaiting) cancel()
            if (submitted) result.copy(elapsedMs = elapsed, startedUtc = startedUtc) else result
        }
    } catch (error: ProbeFailure) {
        platformInterrupted(requireNotNull(error.message))
    }
}

private fun platformFailure() =
    PlatformDnsResult(DnsStatus.NETWORK_ERROR, detail = "The Android resolver failed on the selected network.")

private fun platformTimeout() =
    PlatformDnsResult(DnsStatus.TIMEOUT, detail = "The Android resolver timed out.")

private fun platformInterrupted(reason: String) = PlatformDnsResult(DnsStatus.INTERRUPTED, detail = reason)
