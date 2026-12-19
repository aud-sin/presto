package io.github.aud_sin.presto.tv.geoip

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/** Explicit standalone JVM entry. The unit test runner never invokes it. */
internal object FreeIpApiQualification {
    private const val MAX_ATTEMPTS = 120
    private const val MAX_MS = 1_800_000L
    private const val MAX_BODY = 32_768L
    private const val TOTAL_BODY = 3_932_160L
    private const val DEADLINE = 3_000L
    private const val START_INTERVAL = 2_000L

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2) { "Supply the private sample file and cumulative ledger path." }
        val samples = File(args[0]).readLines().filter(String::isNotBlank).map { line ->
            val (label, ip) = line.split('\t', limit = 2)
            require(label.matches(Regex("[A-Za-z0-9-]{1,24}")))
            label to requireNotNull(GeoIpAddress.parse(ip)) { "An input address is ineligible." }
        }
        require(samples.isNotEmpty() && samples.distinctBy { it.second }.size == samples.size)
        val ledger = File(args[1]).absoluteFile
        FileChannel.open(ledger.resolveSibling("${ledger.name}.lock").toPath(), CREATE, WRITE).use { lock ->
            requireNotNull(lock.tryLock()) { "A qualification window is already active." }.use {
                val state = if (ledger.exists()) JSONObject(ledger.readText()) else JSONObject()
                check(!state.optBoolean("window_open")) { "An interrupted window must be reconciled before re-entry." }
                runBlocking { qualify(samples, ledger, state) }
            }
        }
        exitProcess(0)
    }

    private suspend fun qualify(samples: List<Pair<String, GeoIpAddress>>, ledger: File, state: JSONObject) {
        val totals = state.optJSONArray("attempts") ?: JSONArray().also { state.put("attempts", it) }
        val previousTime = state.optLong("window_ms")
        val previousWait = state.optLong("cooldown_wait_ms")
        val remainingTime = MAX_MS - previousTime
        var waitMs = previousWait
        var bytes = state.optLong("body_bytes")
        var nextStartUtc = state.optLong("next_start_utc")
        var cooldownUntil = state.optLong("cooldown_until_utc")
        var lastStartNanos: Long? = null
        var serviceFailures = 0
        var stop = "Selected sample outcomes recorded."
        if (remainingTime <= DEADLINE || totals.length() >= MAX_ATTEMPTS || bytes + MAX_BODY > TOTAL_BODY) return
        val observations = Exchange()
        val client = FreeIpApiClient(observations) { observations.bodyBytes.addAndGet(it) }

        val openedAt = System.nanoTime()
        fun elapsed() = elapsedMs(openedAt)
        state.put("window_open", true).put("window_opened_utc", System.currentTimeMillis())
        save(ledger, state)
        val watchdog = thread(isDaemon = true, name = "Qualification ceiling") {
            try {
                Thread.sleep((remainingTime - elapsed()).coerceAtLeast(0))
                Runtime.getRuntime().halt(2)
            } catch (_: InterruptedException) {
                // The ledger was settled within the authorised window.
            }
        }
        try {
            for ((label, address) in samples) {
                val now = System.currentTimeMillis()
                val interval = maxOf(nextStartUtc - now, lastStartNanos?.let { START_INTERVAL - elapsedMs(it) } ?: 0L)
                val cooldown = (cooldownUntil - now).coerceAtLeast(0)
                val wait = maxOf(interval, cooldown)
                if (totals.length() >= MAX_ATTEMPTS || bytes + MAX_BODY > TOTAL_BODY ||
                    remainingTime - elapsed() - DEADLINE <= wait) {
                    stop = "Remaining allowance cannot admit the next Call or its cooldown."
                    break
                }
                if (wait > 0) {
                    val waitingSince = System.nanoTime()
                    delay(wait)
                    waitMs += minOf(cooldown, elapsedMs(waitingSince))
                }
                // Persist admission before enqueue so an interrupted run cannot reuse the attempt or budget.
                val row = JSONObject().put("sample", label).put("family", address.family)
                    .put("admitted_body_ceiling", MAX_BODY).put("settled", false)
                totals.put(row)
                state.put("in_flight", true)
                save(ledger, state)
                observations.reset(address)
                val outcome = client.lookup(address) { enqueue ->
                    if (remainingTime - elapsed() <= DEADLINE) return@lookup false
                    lastStartNanos = System.nanoTime()
                    val startedUtc = System.currentTimeMillis()
                    nextStartUtc = geoIpDeadline(startedUtc, START_INTERVAL)
                    row.put("started_utc", startedUtc)
                    enqueue()
                    true
                }
                val consumed = observations.bodyBytes.get()
                check(consumed <= MAX_BODY && observations.transmissions <= 1)
                bytes += consumed
                row.put("settled", true).put("body_bytes", consumed)
                    .put("http_transmissions", observations.transmissions)
                    .put("path_verified", observations.pathVerified).put("status", observations.status)
                    .put("tls", observations.tls).put("protocol", observations.protocol).put("failure_type", observations.failure)
                    .put("call_ms", lastStartNanos?.let(::elapsedMs))
                when (outcome) {
                    is GeoIpOutcome.Success -> {
                        serviceFailures = 0
                        val place = outcome.geography
                        row.put("outcome", "Success").put("country_received", true)
                            .put("city_received", place.city != null).put("region_received", place.region != null)
                            .put("proxy", place.isProxy)
                    }
                    is GeoIpOutcome.Failure -> {
                        val policy = geoIpCooldown(outcome, System.currentTimeMillis())
                        if (policy != null) {
                            serviceFailures++
                            cooldownUntil = geoIpDeadline(System.currentTimeMillis(), policy.durationMs)
                        }
                        row.put("outcome", outcome.category.name).put("cooldown_ms", policy?.durationMs)
                    }
                    GeoIpOutcome.Cancelled -> row.put("outcome", "Unstarted")
                }
                state.put("body_bytes", bytes).put("next_start_utc", nextStartUtc)
                    .put("cooldown_until_utc", cooldownUntil).put("in_flight", false)
                save(ledger, state)
                if (serviceFailures >= 2) {
                    stop = "Repeated service or transport failure."
                    break
                }
            }
        } finally {
            state.put("window_ms", previousTime + elapsed()).put("cooldown_wait_ms", waitMs)
                .put("stop", stop).put("window_open", state.optBoolean("in_flight"))
            save(ledger, state)
            watchdog.interrupt()
        }
    }

    private fun elapsedMs(start: Long) = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)

    private fun save(file: File, state: JSONObject) {
        val staging = file.resolveSibling("${file.name}.new")
        staging.outputStream().use { output ->
            output.write(state.toString(2).encodeToByteArray())
            output.fd.sync()
        }
        Files.move(staging.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private class Exchange : EventListener() {
        val bodyBytes = AtomicLong()
        @Volatile var transmissions = 0
        @Volatile var pathVerified = false
        @Volatile var status: Int? = null
        @Volatile var tls: String? = null
        @Volatile var protocol: String? = null
        @Volatile var failure: String? = null
        private lateinit var expected: GeoIpAddress

        fun reset(address: GeoIpAddress) {
            expected = address
            bodyBytes.set(0)
            transmissions = 0
            pathVerified = false
            status = null
            tls = null
            protocol = null
            failure = null
        }

        override fun secureConnectEnd(call: Call, handshake: Handshake?) {
            tls = handshake?.tlsVersion?.javaName
        }

        override fun requestHeadersEnd(call: Call, request: Request) {
            transmissions++
            pathVerified = request.method == "GET" && request.url.isHttps &&
                request.url.host == "free.freeipapi.com" &&
                request.url.pathSegments == listOf("api", "v1", "json", expected.text) &&
                request.url.query == null && request.header("Cookie") == null && request.header("Authorization") == null
        }

        override fun responseHeadersEnd(call: Call, response: Response) {
            status = response.code
            protocol = response.protocol.toString()
            tls = response.handshake?.tlsVersion?.javaName ?: tls
        }

        override fun callFailed(call: Call, ioe: IOException) {
            failure = ioe.javaClass.simpleName
        }
    }
}
