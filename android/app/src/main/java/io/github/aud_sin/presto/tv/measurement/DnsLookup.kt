package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.addressIssue
import java.net.InetAddress
import java.time.Instant

internal enum class DnsStatus {
    ANSWERED, RESOLVED, NO_DATA, ANOMALOUS_ANSWER, TRUNCATED, TIMEOUT, NETWORK_ERROR,
    INVALID_RESPONSE, DNS_ERROR, CNAME_LOOP, CNAME_LIMIT, BUDGET_LIMITED, INTERRUPTED,
    TLS_ERROR, HTTP_ERROR, INCOMPLETE, PAYLOAD_LIMIT, ROUTE_UNVERIFIED, NETWORK_UNAVAILABLE,
}

internal data class DnsAnswer(val name: String, val type: String, val value: String, val ttl: Long) {
    val issue: String? get() = if (type == "CNAME") null else parseAddress(value)?.let(::addressIssue)
}

internal data class DnsAttempt(
    val host: String,
    val protocol: DnsProtocol,
    val status: DnsStatus,
    val elapsedMs: Long = 0,
    val local: String? = null,
    val peer: String? = null,
    val rcode: String? = null,
    val records: List<DnsAnswer> = emptyList(),
    val addresses: List<InetAddress> = emptyList(),
    val alias: String? = null,
    val fallbackCause: DnsStatus? = null,
    val detail: String? = null,
    val verifiedBinding: Boolean = false,
    val startedUtc: Instant? = null,
    val unrelatedAddressAnswer: Boolean = false,
    val tlsVerified: Boolean = false,
    val tlsVersion: String? = null,
    val sni: String? = null,
    val httpHost: String? = null,
    val httpStatus: Int? = null,
    val bytes: Long = 0,
) {
    val reportStatus get() = status.reportStatus(rcode)
    val issues get() = records.mapNotNull { it.issue }.distinct() +
        listOfNotNull("unrelated_address_answer".takeIf { unrelatedAddressAnswer })
}

internal data class DnsLookup(
    val host: String,
    val profile: String,
    val status: DnsStatus,
    val addresses: List<String>,
    val attempts: List<DnsAttempt>,
    val recordType: DnsRecordType? = DnsRecordType.A,
    val platform: PlatformDnsEvidence? = null,
    val bootstrap: BootstrapEvidence? = null,
    val detail: String? = null,
) {
    val elapsedMs get() = platform?.result?.elapsedMs ?: attempts.sumOf { it.elapsedMs }
    val targetElapsedMs get() = elapsedMs.takeIf {
        when {
            platform != null -> platform.result.startedUtc != null
            bootstrap != null -> attempts.isNotEmpty()
            else -> true
        }
    }
    val reportStatus get() = status.reportStatus(platform?.result?.rcode ?: attempts.lastOrNull()?.rcode)

    fun forRecordType(type: DnsRecordType): DnsLookup? {
        val evidence = platform ?: return takeIf { recordType == type }
        if (type !in evidence.recordTypes) return null
        return copy(recordType = type, status = evidence.status(type.family),
            addresses = evidence.usable.filter { it.family == type.family }.map { it.hostAddress.orEmpty() })
    }
}

internal data class PlatformDnsResult(
    val status: DnsStatus,
    val addresses: List<InetAddress> = emptyList(),
    val elapsedMs: Long = 0,
    val startedUtc: Instant? = null,
    val detail: String? = null,
    val rcode: String? = null,
)

internal class PlatformDnsEvidence(val result: PlatformDnsResult, val recordTypes: List<DnsRecordType>) {
    val usable = if (result.status == DnsStatus.ANSWERED) usableAddresses(result.addresses) else emptyList()
    val issues = result.addresses.mapNotNull(::addressIssue).distinct()
    val reportStatus get() = status().reportStatus(result.rcode)

    fun status(family: Int? = null): DnsStatus = when {
        result.status != DnsStatus.ANSWERED -> result.status
        usable.any { family == null || it.family == family } -> DnsStatus.RESOLVED
        result.addresses.any { family == null || it.family == family } -> DnsStatus.ANOMALOUS_ANSWER
        else -> DnsStatus.NO_DATA
    }
}

private fun DnsStatus.reportStatus(rcode: String?): String =
    if (this == DnsStatus.DNS_ERROR && rcode != null) rcode.lowercase() else name.lowercase()

internal class ResolvedLookup(val evidence: DnsLookup, val addresses: List<InetAddress>)

private val fallbackCauses = setOf(DnsStatus.TRUNCATED, DnsStatus.TIMEOUT, DnsStatus.NETWORK_ERROR)

internal fun lookupDns(
    host: String,
    profile: ResolverProfile,
    recordType: DnsRecordType,
    query: (String, DnsProtocol) -> DnsAttempt,
    control: ProbeControl,
    acceptsAddress: (InetAddress) -> Boolean = { addressIssue(it) == null },
): ResolvedLookup {
    val attempts = mutableListOf<DnsAttempt>()
    val seen = mutableSetOf<String>()
    var current = host
    fun finish(status: DnsStatus, addresses: List<InetAddress> = emptyList()) = ResolvedLookup(
        DnsLookup(host, profile.id, status, addresses.map { it.hostAddress.orEmpty() }, attempts.toList(), recordType),
        addresses,
    )

    repeat(8) {
        if (control.stopped != null) return finish(DnsStatus.INTERRUPTED)
        if (!seen.add(current.trimEnd('.').lowercase())) return finish(DnsStatus.CNAME_LOOP)
        var attempt = query(current, profile.protocol)
        attempts += attempt
        if (control.stopped != null) return finish(DnsStatus.INTERRUPTED)
        if (profile.protocol == DnsProtocol.UDP && attempt.status in fallbackCauses) {
            attempt = query(current, DnsProtocol.TCP).copy(fallbackCause = attempt.status)
            attempts += attempt
        }
        if (control.stopped != null) return finish(DnsStatus.INTERRUPTED)
        if (attempt.status != DnsStatus.ANSWERED) return finish(attempt.status)
        if (attempt.addresses.isNotEmpty()) {
            val usable = attempt.addresses.filter { it.family == recordType.family && acceptsAddress(it) }
                .distinct().sortedWith(addressOrder)
            return finish(if (usable.isEmpty()) DnsStatus.ANOMALOUS_ANSWER else DnsStatus.RESOLVED, usable)
        }
        val alias = attempt.alias
        if (alias == null) {
            if (attempt.records.none { it.type == recordType.name }) return finish(DnsStatus.NO_DATA)
            attempts[attempts.lastIndex] = attempt.copy(unrelatedAddressAnswer = true)
            return finish(DnsStatus.ANOMALOUS_ANSWER)
        }
        current = alias
    }
    return finish(DnsStatus.CNAME_LIMIT)
}

private fun usableAddresses(addresses: List<InetAddress>) =
    addresses.filter { addressIssue(it) == null }.distinct().sortedWith(addressOrder)
