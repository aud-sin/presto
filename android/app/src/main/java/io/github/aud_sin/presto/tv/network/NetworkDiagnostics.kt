package io.github.aud_sin.presto.tv.network

import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val exampleAsset = "https://devstreaming-cdn.apple.com/videos/streaming/examples/adv_dv_atmos/main.m3u8".toHttpUrl()

internal fun diagnosticAsset(files: File, debuggable: Boolean): HttpUrl? {
    val override = files.resolve("presto-diagnostic.url")
    if (!debuggable || !override.exists()) return exampleAsset
    return try {
        if (override.length() in 1..16_384) trailerPlaylist(override.readText().trim()) else null
    } catch (_: IOException) {
        null
    }
}

internal fun trailerPlaylist(value: String): HttpUrl? = value.toHttpUrlOrNull()?.takeIf {
    it.isHttps && it.host == "vod-ap-aoc.tv.apple.com" && it.port == 443 &&
        it.username.isEmpty() && it.password.isEmpty() && it.fragment == null &&
        it.encodedPath.endsWith(".m3u8")
}

internal enum class DiagnosticResolver(val label: String, val address: Inet4Address) {
    CLOUDFLARE("Cloudflare", ipv4(1, 1, 1, 1)),
    GOOGLE("Google", ipv4(8, 8, 8, 8)),
    ALIDNS("AliDNS", ipv4(223, 5, 5, 5)),
    CHONGQING("Chongqing Telecom", ipv4(61, 128, 128, 68)),
    HINET("Chunghwa Telecom", ipv4(168, 95, 1, 1)),
}

internal data class DiagnosticRun(
    val network: String,
    val attempts: Int,
    val dns: DnsObservation?,
    val https: HttpsObservation?,
    val stopped: String?,
)

internal fun runDiagnostics(
    networks: AndroidNetworks,
    selected: PhysicalNetwork,
    resolver: DiagnosticResolver,
    asset: HttpUrl,
    control: ProbeControl,
): DiagnosticRun {
    var attempts = 0
    var dns: DnsObservation? = null
    var https: HttpsObservation? = null
    var failure: String? = null

    fun checkNetwork() {
        control.stopReason?.let { throw ProbeFailure(it) }
        val snapshot = networks.snapshot()
        snapshot.blockedReason?.let { throw ProbeFailure(it) }
        if (snapshot.physical.none { it.network == selected.network }) throw ProbeFailure("The selected network was lost.")
    }

    try {
        checkNetwork()
        networks.observe(
            changed = {},
            physicalLost = { if (it == selected.network) control.stop("The selected network was lost.") },
            defaultLost = { control.stop("Android's default network was lost.") },
            vpnDetected = { control.stop(VPN_PRESENT) },
        ).use {
            checkNetwork()
            attempts++
            val lookup = probeDns(selected.network, resolver.address, asset.host, control)
            dns = lookup
            if (lookup.failure == null) {
                val peer = lookup.answers.firstOrNull { it.isPublicProbePeer() }
                    ?: throw ProbeFailure("DNS returned no usable IPv4 address for HTTPS.")
                checkNetwork()
                attempts++
                https = probeHttps(selected.network, asset, peer, control)
            }
        }
    } catch (error: ProbeFailure) {
        failure = error.message
    } catch (error: SecurityException) {
        failure = "Android denied access to network diagnostics."
    } catch (error: IllegalStateException) {
        failure = "Android could not monitor the selected network."
    }
    return DiagnosticRun(selected.label, attempts, dns, https, control.stopReason ?: failure)
}

internal fun elapsedMs(start: Long): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
