package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.ProbeFailure
import io.github.aud_sin.presto.tv.network.StopKind
import io.github.aud_sin.presto.tv.network.dohExchange
import java.net.InetAddress
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import okhttp3.HttpUrl
import org.json.JSONException
import org.json.JSONObject

internal enum class BenchmarkStage { DISCOVERY, DNS, SCHEDULING, MEDIA, RESULTS }

internal data class MediaWork(
    val round: Int, val group: String, val family: Int, val completed: Int, val total: Int, val job: JobEvidence?,
)

internal data class BenchmarkProgress(
    val stage: BenchmarkStage,
    val budget: BudgetUsage,
    val step: String = "",
    val programme: Programme? = null,
    val resolver: String? = null,
    val media: MediaWork? = null,
)

internal fun runBenchmark(
    transport: BenchmarkTransport,
    programme: Programme,
    selection: AssetSelection,
    profiles: List<DnsSelection>,
    settings: BenchmarkSettings,
    control: ProbeControl,
    ledger: BudgetLedger? = null,
    catalogueRevision: Int? = null,
    progress: (BenchmarkProgress) -> Unit = {},
): BenchmarkResult = runBenchmark(transport, listOf(programme), false, selection, mapOf(DEFAULT_GROUP to profiles), settings,
    control, null, ledger, catalogueRevision, progress)

internal fun runAutomaticBenchmark(
    transport: BenchmarkTransport,
    catalogues: Catalogues,
    selection: AssetSelection,
    profiles: List<DnsSelection>,
    settings: BenchmarkSettings,
    control: ProbeControl,
    progress: (BenchmarkProgress) -> Unit = {},
): BenchmarkResult {
    require(settings.execution == ExecutionPolicy.Ordinary && selection.preview == null)
    return runBenchmark(transport, catalogues.programmeCatalogue.automaticCandidates(), true, selection, mapOf(DEFAULT_GROUP to profiles),
        settings, control, null, null, catalogues.dns.revision, progress)
}

internal fun runMeasurementPlan(
    transport: BenchmarkTransport,
    resolved: ResolvedPlan,
    control: ProbeControl,
    ledger: BudgetLedger? = null,
    progress: (BenchmarkProgress) -> Unit = {},
): BenchmarkResult = runBenchmark(transport, listOf(resolved.programme), false, resolved.plan.selection, resolved.groups,
    resolved.plan.settings, control, resolved.plan, ledger, resolved.catalogueRevision, progress)

private fun runBenchmark(
    transport: BenchmarkTransport,
    programmes: List<Programme>,
    automatic: Boolean,
    selection: AssetSelection,
    groups: Map<String, List<DnsSelection>>,
    settings: BenchmarkSettings,
    control: ProbeControl,
    plan: MeasurementPlan?,
    ledger: BudgetLedger?,
    catalogueRevision: Int?,
    progress: (BenchmarkProgress) -> Unit,
): BenchmarkResult {
    require(groups.isNotEmpty() && groups.values.all { it.isNotEmpty() && it.distinctBy { profile -> profile.id }.size == it.size })
    require(programmes.isNotEmpty() && programmes.all { stableId(it.id) == it.id })
    val run = BenchmarkRun(transport, groups, settings, control, plan, ledger, catalogueRevision, progress)
    val deadlineMs = settings.controlled?.runTimeoutMs ?: return run.execute(programmes, automatic, selection)
    val timer = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "Presto run deadline").apply { isDaemon = true } }
    timer.schedule({ control.stop("The benchmark time limit expired.", StopKind.DEADLINE) },
        deadlineMs.toLong(), TimeUnit.MILLISECONDS)
    try {
        return run.execute(programmes, automatic, selection)
    } finally {
        timer.shutdownNow()
    }
}

private class BenchmarkRun(
    private val transport: BenchmarkTransport,
    private val groups: Map<String, List<DnsSelection>>,
    private val settings: BenchmarkSettings,
    private val control: ProbeControl,
    private val plan: MeasurementPlan?,
    ledger: BudgetLedger?,
    private val catalogueRevision: Int?,
    private val progress: (BenchmarkProgress) -> Unit,
) {
    private val budget = RunBudget(settings.controlled?.maxBytes, settings.controlled?.maxRequests, ledger)
    private val bootstrap = DynamicDnsBootstrap()
    private val deadline = settings.controlled?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it.runTimeoutMs.toLong()) }
    private val discovery = mutableListOf<DiscoveryEvidence>()
    private val observedPreviews = linkedMapOf<String, List<PreviewChoice>>()
    private var current = BenchmarkProgress(BenchmarkStage.DISCOVERY, budget.usage())
    private var lastBodyUpdate = System.nanoTime()

    fun execute(programmes: List<Programme>, automatic: Boolean, selection: AssetSelection): BenchmarkResult {
        val started = Instant.now()
        val rounds = mutableListOf<RoundResult>()
        var chosenProgramme: Programme? = null
        for (number in 1..settings.rounds) {
            if (control.stopped != null) break
            var asset: AssetIdentity? = null
            val segments = try {
                val discovered = if (automatic) {
                    discoverAutomatic(number, chosenProgramme?.let(::listOf) ?: programmes, selection)
                } else discover(number, programmes.single(), selection)
                asset = discovered.first
                val selected = if (automatic) discovered.second else chooseSegments(discovered.second, selection, number)
                chosenProgramme = asset.programme
                selected
            } catch (error: DiscoveryFailure) {
                val stop = control.stopped
                val budgetCut = discovery.lastOrNull()?.let {
                    it.round == number && it.transfer.outcome == Outcome.BUDGET_LIMITED
                } == true
                val status = when {
                    stop != null -> RoundStatus.INTERRUPTED
                    plan != null && budgetCut -> RoundStatus.DEFERRED_BUDGET
                    else -> RoundStatus.DISCOVERY_FAILED
                }
                rounds += RoundResult(number, status, asset, emptyList(), emptyList(), null, null, emptyList(),
                    emptyList(), stop?.reason ?: error.message, family = settings.families.first(), group = groups.keys.first())
                if (plan != null || stop != null || budget.exhausted || automatic && chosenProgramme == null) break
                continue
            }
            for ((group, profiles) in groups) {
                rounds += runGroup(number, group, profiles, requireNotNull(asset), segments)
                if (control.stopped != null) break
            }
            if (control.stopped != null || budget.exhausted) break
        }
        val profiles = groups.values.flatten().distinctBy { it.id }
        val stopped = control.stopped
        report(BenchmarkStage.RESULTS)
        return BenchmarkResult(settings, profiles, discovery.toList(), rounds, budget.finalUsage(), stopped,
            started, Instant.now(), transport.measurementRoute, plan = plan, previewChoices = observedPreviews.values.flatten(),
            catalogueRevision = catalogueRevision)
    }

    private fun runGroup(
        number: Int, group: String, profiles: List<DnsSelection>, asset: AssetIdentity, segments: List<MediaSegment>,
    ): List<RoundResult> {
        val dns = mutableListOf<DnsLookup>()
        val endpoints = mutableMapOf<Pair<String, String>, MutableList<InetAddress>>()
        val hosts = segments.map { it.resource.url.host }.distinct()
        dnsCollection@ for (host in hosts) {
            val ordered = orderCandidates(profiles, settings.order, settings.seed, number, "dns|$group|$host")
            for (profile in ordered) {
                val addresses = endpoints.getOrPut(host to profile.id) { mutableListOf() }
                when (profile) {
                    is ResolverProfile -> for (recordType in settings.recordTypes) {
                        if (control.stopped != null) break@dnsCollection
                        val lookup = resolverLookup(number, host, profile, recordType)
                        dns += lookup.evidence
                        addresses += lookup.addresses
                    }
                    CurrentNetworkDns -> {
                        val types = if (transport.supportsTypedPlatformDns) settings.recordTypes else listOf(null)
                        for (type in types) {
                            if (control.stopped != null) break@dnsCollection
                            val lookup = platformLookup(number, host, type)
                            dns += lookup.evidence
                            addresses += lookup.addresses
                        }
                    }
                }
            }
        }
        return settings.families.map { family ->
            runFamily(number, group, family, profiles, asset, segments, dns, endpoints)
        }
    }

    private fun resolverLookup(number: Int, host: String, profile: ResolverProfile, recordType: DnsRecordType): ResolvedLookup {
        fun lookup(target: ResolverProfile) = lookupDns(host, target, recordType, { name, protocol ->
            query(number, name, recordType, target, protocol)
        }, control)
        if (profile.bootstrap != DnsBootstrap.Dynamic) return lookup(profile)

        val hostname = requireNotNull(profile.tlsHostname)
        report(BenchmarkStage.DNS, "Round $number · ${profile.id} · Bootstrap · $hostname", resolver = profile.id)
        val timeout = dnsTimeout()
        val unavailable = if (timeout != null) transport.unavailableFamily(profile.family) else null
        val evidence = when {
            timeout == null -> BootstrapEvidence(hostname, DnsStatus.INTERRUPTED, detail = control.stopReason)
            unavailable != null -> BootstrapEvidence(hostname, DnsStatus.NETWORK_UNAVAILABLE, detail = unavailable)
            else -> bootstrap.resolve(profile, transport, timeout, control, budget)
        }
        if (evidence.startedUtc != null) pace()
        val address = evidence.address
        val stop = control.stopReason
        if (address == null || stop != null) {
            return ResolvedLookup(DnsLookup(host, profile.id, if (stop == null) evidence.status else DnsStatus.INTERRUPTED,
                emptyList(), emptyList(), recordType, bootstrap = evidence, detail = stop ?: evidence.detail), emptyList())
        }
        val result = lookup(profile.copy(address = address))
        val attempts = result.evidence.attempts
        return ResolvedLookup(result.evidence.copy(bootstrap = evidence, attempts = attempts.filter { it.startedUtc != null },
            detail = attempts.lastOrNull()?.takeIf { it.startedUtc == null }?.detail), result.addresses)
    }

    private fun dnsTimeout(): Int? {
        if (control.stopped != null) return null
        val remaining = deadline?.let { TimeUnit.NANOSECONDS.toMillis(it - System.nanoTime()) }
            ?: return settings.dnsTimeoutMs
        if (remaining > 0) return minOf(settings.dnsTimeoutMs.toLong(), remaining).toInt()
        control.stop("The benchmark time limit expired.", StopKind.DEADLINE)
        return null
    }

    private fun platformLookup(number: Int, host: String, recordType: DnsRecordType?): ResolvedLookup {
        val question = recordType?.name ?: "Address lookup"
        report(BenchmarkStage.DNS, "Round $number · ${CurrentNetworkDns.id} · $question · $host", resolver = CurrentNetworkDns.id)
        val result = budget.platformDns("dns_platform") { begin ->
            transport.platformDns(host, recordType, settings.dnsTimeoutMs, control, begin)
        }
        val evidence = PlatformDnsEvidence(result, recordType?.let(::listOf) ?: settings.recordTypes)
        val lookup = DnsLookup(host, CurrentNetworkDns.id, evidence.status(recordType?.family),
            evidence.usable.map { it.hostAddress.orEmpty() }, emptyList(), recordType, evidence)
        if (result.startedUtc != null) pace()
        val eligible = evidence.usable.filter { address -> evidence.recordTypes.any { it.family == address.family } }
        return ResolvedLookup(lookup, eligible)
    }

    private fun query(
        number: Int, name: String, recordType: DnsRecordType, profile: ResolverProfile, protocol: DnsProtocol,
    ): DnsAttempt {
        report(BenchmarkStage.DNS, "Round $number · ${profile.id} · ${recordType.name} · $name", resolver = profile.id)
        if (profile.bootstrap == DnsBootstrap.Dynamic) transport.checkNetwork(control)
        val timeout = dnsTimeout() ?: return DnsAttempt(name, protocol, DnsStatus.INTERRUPTED, detail = control.stopReason)
        transport.unavailableFamily(profile.family)?.let {
            return DnsAttempt(name, protocol, DnsStatus.NETWORK_UNAVAILABLE, detail = it)
        }
        val attempt = if (protocol == DnsProtocol.DOH) {
            dohExchange(name, recordType, profile) { request(it, timeout) }
        } else {
            if (!budget.beginDns("dns_${protocol.name.lowercase()}")) {
                return DnsAttempt(name, protocol, DnsStatus.BUDGET_LIMITED, detail = "The request limit was reached.")
            }
            val started = Instant.now()
            transport.dns(name, recordType, profile, protocol, timeout, control).copy(startedUtc = started)
        }
        if (attempt.status != DnsStatus.BUDGET_LIMITED) pace()
        return attempt
    }

    private fun runFamily(
        number: Int, group: String, family: Int, profiles: List<DnsSelection>, asset: AssetIdentity,
        segments: List<MediaSegment>, dns: List<DnsLookup>, endpoints: Map<Pair<String, String>, List<InetAddress>>,
    ): RoundResult {
        val samples = mutableListOf<Sample>()
        var admission: FamilyAdmission? = null
        var allowance: FamilyAllowance? = null
        var jobs = emptyList<DownloadJob>()

        fun finish(status: RoundStatus, error: String? = null) = RoundResult(
            number, status, asset, segments.map { it.identity }, dns, admission, allowance,
            jobs.map { it.evidence() }, samples.toList(), error, family = family, group = group,
        )
        fun interrupted() = finish(RoundStatus.INTERRUPTED, control.stopReason)
        if (control.stopped != null) return interrupted()

        report(BenchmarkStage.SCHEDULING)
        transport.unavailableFamily(family)?.let {
            return finish(RoundStatus.INTERFACE_UNAVAILABLE, it)
        }

        jobs = planDownloads(segments, profiles, endpoints, settings, number, group, family)
        budget.remainingBytes?.let { remaining ->
            val available = FamilyAllowance(remaining, checkNotNull(budget.remainingRequests))
            allowance = available
            val recordType = DnsRecordType.entries.single { it.family == family }
            val assessment = admitFamily(jobs.map { it.span?.length }, settings.objectCap, available.bytes, available.requests,
                alreadyBudgetCut = dns.any { it.forRecordType(recordType)?.status == DnsStatus.BUDGET_LIMITED })
            admission = assessment
            if (!assessment.admitted) {
                return finish(RoundStatus.DEFERRED_BUDGET, "The budget cannot admit the whole IPv$family family-round.")
            }
        }
        if (jobs.isEmpty()) return finish(RoundStatus.NO_ELIGIBLE_ENDPOINTS, "DNS returned no usable IPv$family endpoints.")

        for ((index, job) in jobs.withIndex()) {
            if (control.stopped != null) return interrupted()
            report(BenchmarkStage.MEDIA, "Round $number · IPv$family · Download ${index + 1}/${jobs.size} · ${job.url.host}",
                media = MediaWork(number, group, family, index, jobs.size, job.evidence()))
            val cap = job.span?.length ?: settings.objectCap
            val transfer = if (cap > settings.objectCap) Transfer(
                job.url.host, Outcome.PAYLOAD_LIMIT, "The declared range exceeds the object cap.",
                SocketEvidence(transport.measurementRoute),
            ) else request(HttpTask(job.url, "segment", cap, job.address, job.span)).transfer
            samples += describeSample(job, transfer, settings.mode)
            if (control.stopped != null) return interrupted()
            if (transfer.outcome == Outcome.BUDGET_LIMITED) return finish(RoundStatus.DEFERRED_BUDGET, transfer.detail)
            pace()
            if (control.stopped != null) return interrupted()
        }
        report(BenchmarkStage.MEDIA, media = MediaWork(number, group, family, jobs.size, jobs.size, null))
        return finish(RoundStatus.FINISHED)
    }

    private fun discoverAutomatic(
        round: Int, programmes: List<Programme>, selection: AssetSelection,
    ): Pair<AssetIdentity, List<MediaSegment>> {
        var failure = "No matching public trailer was available."
        for (programme in programmes) {
            if (control.stopped != null || budget.exhausted) break
            try {
                return discover(round, programme, selection, automatic = true)
            } catch (error: DiscoveryFailure) {
                failure = error.message ?: failure
            }
        }
        throw DiscoveryFailure(failure)
    }

    private fun discover(
        number: Int, programme: Programme, selection: AssetSelection, automatic: Boolean = false,
    ): Pair<AssetIdentity, List<MediaSegment>> {
        report(BenchmarkStage.DISCOVERY, programme = programme)
        val (text, _) = metadata(number, publicCatalogueUrl(programme), "catalogue", origin = PUBLIC_CATALOGUE_ORIGIN)
        val previews = try {
            cataloguePreviews(JSONObject(text), programme)
        } catch (_: JSONException) {
            throw DiscoveryFailure("The public catalogue response could not be parsed.")
        }
        observedPreviews[programme.id] = previews.take(8).map { PreviewChoice(programme.id, it.id, it.title) }
        val candidates = when {
            selection.preview != null -> listOf(previews.firstOrNull { it.id == selection.preview }
                ?: throw DiscoveryFailure("The fixed public preview is unavailable."))
            previews.isEmpty() -> throw DiscoveryFailure("The public catalogue returned no usable previews.")
            automatic -> previews.take(8)
            else -> previews
        }
        var failure = "No matching public trailer was available."
        for (preview in candidates) {
            try {
                val (master, effectiveMaster) = metadata(number, preview.url, "master_playlist")
                val rendition = selectRendition(masterRenditions(master, effectiveMaster), selection)
                val (media, effectiveMedia) = metadata(number, rendition.url, "media_playlist")
                val timeline = mediaTimeline(media, effectiveMedia, rendition.identity.pathway)
                return AssetIdentity(programme, preview.id, preview.title, rendition.identity) to
                    if (automatic) chooseSegments(timeline, selection, number) else timeline
            } catch (error: DiscoveryFailure) {
                failure = error.message ?: failure
                if (control.stopped != null || budget.exhausted) break
            }
        }
        throw DiscoveryFailure(failure)
    }

    private fun chooseSegments(timeline: List<MediaSegment>, selection: AssetSelection, number: Int): List<MediaSegment> {
        if (selection.sequences.isNotEmpty()) {
            val usable = timeline.filterNot { it.identity.gap }.associateBy { it.identity.sequence }
            return selection.sequences.map { usable[it] ?: throw DiscoveryFailure("A fixed media sequence is missing or marked as a gap.") }
        }
        val starts = (0..timeline.size - settings.segments).filter { index ->
            timeline.subList(index, index + settings.segments).none { it.identity.gap }
        }
        if (starts.isEmpty()) throw DiscoveryFailure("The trailer has too few consecutive usable segments for this run.")
        val start = starts.random(Random(settings.seed xor number.toLong()))
        return timeline.subList(start, start + settings.segments)
    }

    private fun metadata(round: Int, initial: HttpUrl, kind: String, origin: String? = null): Pair<String, HttpUrl> =
        readPublicMetadata(initial, kind, origin) { task ->
            report(BenchmarkStage.DISCOVERY, "Round $round · Discovery · ${kind.replace('_', ' ')} · ${task.url.host}",
                programme = current.programme)
            request(task).also { discovery += DiscoveryEvidence(round, kind, it.transfer) }
        }

    private fun request(task: HttpTask, timeoutMs: Int = settings.httpsTimeoutMs): HttpReply {
        fun failed(outcome: Outcome, detail: String) = HttpReply(Transfer(
            task.url.host, outcome, detail, SocketEvidence(if (task.target == null) "app_default_unverified" else transport.measurementRoute),
        ))
        control.stopReason?.let { return failed(Outcome.INTERRUPTED, it) }
        return budget.http(task.kind, task.cap) { limit, receive ->
            val started = Instant.now()
            val reply = transport.http(task, limit, timeoutMs, control) { size ->
                receive(size)
                val now = System.nanoTime()
                if (now - lastBodyUpdate >= 250_000_000L) {
                    lastBodyUpdate = now
                    progress(current.copy(budget = budget.usage()))
                }
            }
            HttpReply(reply.transfer.copy(startedUtc = started), reply.body, reply.location)
        } ?: failed(Outcome.BUDGET_LIMITED, "The application request or payload budget was exhausted.")
    }

    private fun pace() {
        if (settings.paceMs == 0 || control.stopped != null) return
        val stopped = CountDownLatch(1)
        try {
            control.during(stopped::countDown) { stopped.await(settings.paceMs.toLong(), TimeUnit.MILLISECONDS) }
        } catch (_: ProbeFailure) {
            return
        }
    }

    private fun report(
        stage: BenchmarkStage, step: String = "", programme: Programme? = null,
        resolver: String? = null, media: MediaWork? = null,
    ) {
        current = BenchmarkProgress(stage, budget.usage(), step, programme, resolver, media)
        progress(current)
    }
}
