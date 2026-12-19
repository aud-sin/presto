package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.addressIssue
import java.net.InetAddress
import java.time.Instant

internal const val DNS_BOOTSTRAP = "dns_bootstrap"

internal data class BootstrapEvidence(
    val hostname: String,
    val status: DnsStatus,
    val address: InetAddress? = null,
    val cacheHit: Boolean = false,
    val durationMs: Long? = null,
    val startedUtc: Instant? = null,
    val detail: String? = null,
)

internal class DynamicDnsBootstrap {
    private data class Key(val network: Any, val hostname: String, val family: Int)
    private val successful = mutableMapOf<Key, InetAddress>()

    fun resolve(
        profile: ResolverProfile, transport: BenchmarkTransport, timeoutMs: Int, control: ProbeControl, budget: RunBudget,
    ): BootstrapEvidence {
        val host = requireNotNull(profile.tlsHostname)
        val key = Key(transport.networkIdentity, host, profile.family)
        control.stopReason?.let { return BootstrapEvidence(host, DnsStatus.INTERRUPTED, detail = it) }
        successful[key]?.let { return BootstrapEvidence(host, DnsStatus.RESOLVED, it, cacheHit = true) }
        val type = if (transport.supportsTypedPlatformDns) DnsRecordType.entries.single { it.family == profile.family } else null
        val result = budget.platformDns(DNS_BOOTSTRAP) { begin ->
            transport.platformDns(host, type, timeoutMs, control, begin)
        }
        val duration = result.elapsedMs.takeIf { result.startedUtc != null }
        control.stopReason?.let {
            return BootstrapEvidence(host, DnsStatus.INTERRUPTED, durationMs = duration, startedUtc = result.startedUtc, detail = it)
        }
        if (result.status != DnsStatus.ANSWERED) {
            return BootstrapEvidence(host, result.status, durationMs = duration, startedUtc = result.startedUtc, detail = result.detail)
        }
        val first = bootstrapAddress(result, profile.family)
        if (first == null) {
            val status = if (result.addresses.any { it.family == profile.family }) DnsStatus.ANOMALOUS_ANSWER else DnsStatus.NO_DATA
            return BootstrapEvidence(host, status, durationMs = duration, startedUtc = result.startedUtc,
                detail = "Bootstrap returned no usable IPv${profile.family} address.")
        }
        successful[key] = first
        return BootstrapEvidence(host, DnsStatus.RESOLVED, first, durationMs = duration, startedUtc = result.startedUtc)
    }
}

internal fun bootstrapAddress(result: PlatformDnsResult, family: Int): InetAddress? =
    if (result.status == DnsStatus.ANSWERED) result.addresses.firstOrNull { it.family == family && addressIssue(it) == null }
    else null
