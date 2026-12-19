package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.ProbeStop
import java.net.InetAddress
import java.time.Instant
import okhttp3.HttpUrl

internal const val MIB = 1024L * 1024
internal const val DISCOVERY_LIMIT = 1_500_000L

internal enum class BenchmarkMode { QUICK, STANDARD }

internal sealed class ExecutionPolicy(val id: String) {
    data object Ordinary : ExecutionPolicy("ordinary")

    data class Controlled(val maxBytes: Long, val maxRequests: Int, val runTimeoutMs: Int) :
        ExecutionPolicy("controlled") {
        init {
            require(maxBytes > 0 && maxRequests > 0 && runTimeoutMs > 0)
        }
    }
}

internal fun controlledDefaults(mode: BenchmarkMode): ExecutionPolicy.Controlled = when (mode) {
    BenchmarkMode.QUICK -> ExecutionPolicy.Controlled(8 * MIB, 16, 35_000)
    BenchmarkMode.STANDARD -> ExecutionPolicy.Controlled(80 * MIB, 24, 75_000)
}

internal data class BenchmarkSettings(
    val mode: BenchmarkMode,
    val rounds: Int = 1,
    val segments: Int = 1,
    val execution: ExecutionPolicy = controlledDefaults(mode),
    val objectCap: Long = if (execution == ExecutionPolicy.Ordinary) 128 * MIB else 24 * MIB,
    val quickRange: Long = 128 * 1024,
    val httpsTimeoutMs: Int = if (mode == BenchmarkMode.QUICK) 8_000 else 15_000,
    val dnsTimeoutMs: Int = 3_000,
    val seed: Long = 2026,
    val order: CandidateOrder = CandidateOrder.RANDOM,
    val paceMs: Int = 0,
    val families: List<Int> = listOf(4),
    val recordTypes: List<DnsRecordType> = families.map { family -> DnsRecordType.entries.single { it.family == family } },
) {
    val controlled get() = execution as? ExecutionPolicy.Controlled

    init {
        require(rounds in 1..30 && segments in 1..20)
        require(execution != ExecutionPolicy.Ordinary || mode == BenchmarkMode.STANDARD)
        require(objectCap > 0 && quickRange in 1..objectCap && httpsTimeoutMs > 0 && dnsTimeoutMs > 0)
        require(paceMs in 0..10_000)
        require(families.isNotEmpty() && families.distinct() == families &&
            recordTypes.distinct() == recordTypes && families.all { family -> recordTypes.any { it.family == family } })
    }
}

internal data class ByteSpan(val start: Long, val length: Long) {
    init {
        require(start >= 0 && length > 0 && length - 1 <= Long.MAX_VALUE - start)
    }

    val end get() = start + (length - 1)
}

internal data class BudgetUsage(
    val maxBytes: Long?,
    val maxRequests: Int?,
    val bytesReceived: Long,
    val attempts: Map<String, Int>,
    val shared: LedgerBalance? = null,
) {
    val requestsUsed get() = attempts.values.sum()
}

internal enum class Outcome {
    COMPLETE, HTTP_ERROR, INVALID_RESPONSE, INVALID_RANGE, INCOMPLETE, TIMEOUT, INTERRUPTED,
    PAYLOAD_LIMIT, BUDGET_LIMITED, TLS_ERROR, NETWORK_ERROR, ROUTE_UNVERIFIED,
}

internal data class SocketEvidence(
    val route: String,
    val local: String? = null,
    val peer: String? = null,
    val sni: String? = null,
    val httpHost: String? = null,
    val tlsVersion: String? = null,
    val verifiedBinding: Boolean = false,
)

internal data class Transfer(
    val hostname: String,
    val outcome: Outcome,
    val detail: String? = null,
    val route: SocketEvidence,
    val status: Int? = null,
    val bytes: Long = 0,
    val expectedBytes: Long? = null,
    val rangeResourceBytes: Long? = null,
    val tlsVerified: Boolean = false,
    val tcpSeconds: Double? = null,
    val tlsSeconds: Double? = null,
    val firstResponseByteSeconds: Double? = null,
    val headersSeconds: Double? = null,
    val firstBodySeconds: Double? = null,
    val totalSeconds: Double = 0.0,
    val headers: Map<String, String> = emptyMap(),
    val startedUtc: Instant? = null,
) {
    val e2eMbps get() = goodputMbps(bytes, totalSeconds)
    val payloadMbps get() = firstResponseByteSeconds?.let { goodputMbps(bytes, totalSeconds - it) }
    val payloadMbpsAfterHeaders get() = headersSeconds?.let { goodputMbps(bytes, totalSeconds - it) }
}

internal fun goodputMbps(bytes: Long, seconds: Double): Double? =
    if (bytes > 0 && seconds > 0) bytes * 8.0 / (seconds * 1_000_000) else null

internal class HttpTask(
    val url: HttpUrl,
    val kind: String,
    val cap: Long,
    val target: InetAddress? = null,
    val span: ByteSpan? = null,
    val keepBody: Boolean = false,
    val origin: String? = null,
    val dnsMessage: ByteArray? = null,
)

// Redirects and bodies are runtime values. Results only retain the transfer evidence.
internal class HttpReply(
    val transfer: Transfer,
    val body: ByteArray = byteArrayOf(),
    val location: String? = null,
    val retryAfter: String? = null,
    val freshUntilUtc: Instant? = null,
)

internal interface BenchmarkTransport {
    val measurementRoute: String
    val networkIdentity: Any get() = this
    fun unavailableFamily(family: Int): String? = null
    fun checkNetwork(control: ProbeControl) = Unit
    val supportsTypedPlatformDns: Boolean get() = false
    fun platformDns(
        host: String, recordType: DnsRecordType?, timeoutMs: Int, control: ProbeControl, begin: () -> Boolean,
    ): PlatformDnsResult = PlatformDnsResult(DnsStatus.NETWORK_UNAVAILABLE,
        detail = "The selected network does not expose a platform resolver.")
    fun http(task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl, receive: (Int) -> Unit): HttpReply
    fun dns(
        host: String, recordType: DnsRecordType, profile: ResolverProfile, protocol: DnsProtocol,
        timeoutMs: Int, control: ProbeControl,
    ): DnsAttempt
}

internal data class SegmentResult(
    val sequence: Long, val durationSeconds: Double, val complete: Boolean,
    val downloadToDuration: Double?, val onTime: Boolean?,
)

internal data class JobEvidence(
    val hostname: String,
    val address: String,
    val span: ByteSpan?,
    val profiles: List<String>,
    val sequences: List<Long>,
)

internal data class Sample(val job: JobEvidence, val transfer: Transfer, val segments: List<SegmentResult>)

internal val Transfer.usable get() = outcome == Outcome.COMPLETE && tlsVerified && route.verifiedBinding

internal enum class RoundStatus {
    FINISHED, NO_ELIGIBLE_ENDPOINTS, DEFERRED_BUDGET, DISCOVERY_FAILED, INTERRUPTED, INTERFACE_UNAVAILABLE,
}

internal data class FamilyAllowance(val bytes: Long, val requests: Int)

internal data class RoundResult(
    val number: Int,
    val status: RoundStatus,
    val asset: AssetIdentity?,
    val segments: List<SegmentIdentity>,
    val dns: List<DnsLookup>,
    val admission: FamilyAdmission?,
    val allowance: FamilyAllowance?,
    val jobs: List<JobEvidence>,
    val samples: List<Sample>,
    val error: String?,
    val family: Int = 4,
    val group: String = DEFAULT_GROUP,
) {
    val comparable get() = status == RoundStatus.FINISHED || status == RoundStatus.NO_ELIGIBLE_ENDPOINTS
}

internal data class DiscoveryEvidence(val round: Int, val kind: String, val transfer: Transfer)

internal data class PreviewChoice(val programme: String, val id: String, val title: String)

internal data class BenchmarkResult(
    val settings: BenchmarkSettings,
    val profiles: List<DnsSelection>,
    val discovery: List<DiscoveryEvidence>,
    val rounds: List<RoundResult>,
    val budget: BudgetUsage,
    val stopped: ProbeStop?,
    val startedUtc: Instant,
    val finishedUtc: Instant,
    val measurementRoute: String,
    val upstreamPath: String = "unverified",
    val plan: MeasurementPlan? = null,
    val previewChoices: List<PreviewChoice> = emptyList(),
    val catalogueRevision: Int? = null,
) {
    val groupRankings = (plan?.groups ?: listOf(ResolverGroup(DEFAULT_GROUP, profiles.map { it.id })))
        .associate { group ->
            group.id to settings.families.associateWith { family ->
                rankResolvers(rounds.filter { it.group == group.id && it.family == family }, group.profiles, settings.mode)
            }
        }
}
