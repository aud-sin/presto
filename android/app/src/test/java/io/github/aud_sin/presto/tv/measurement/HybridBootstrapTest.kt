package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.HistoryRecord
import io.github.aud_sin.presto.tv.ReportExport
import io.github.aud_sin.presto.tv.network.LegacyNetworkDns
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.StopKind
import io.github.aud_sin.presto.tv.network.awaitPlatformDns
import io.github.aud_sin.presto.tv.reportDocument
import io.github.aud_sin.presto.tv.storedBenchmarkReport
import io.github.aud_sin.presto.tv.ui.HistoryReplay
import io.github.aud_sin.presto.tv.ui.replay
import java.io.File
import java.net.InetAddress
import java.time.Instant
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HybridBootstrapTest {
    @get:Rule val temp = TemporaryFolder()
    private val catalogue = bundledCatalogues()
    private val programme = Programme("show.fixture", "Fixture programme")
    private val programmeCatalogue = catalogue.copy(
        programmeCatalogue = fixtureProgrammeCatalogue(listOf(programme), listOf(programme.id)),
    )
    private val settings = BenchmarkSettings(BenchmarkMode.STANDARD, execution = ExecutionPolicy.Ordinary,
        order = CandidateOrder.LISTED)
    private val first4 = numeric("119.29.29.29")
    private val second4 = numeric("1.1.1.1")
    private val first6 = numeric("2402:4e00::")
    private val second6 = numeric("2001:4860:4860::8844")
    private val mixed = listOf(first6, numeric("198.18.0.1"), first4, second4, second6)
    private val targets = listOf("dnspod/doh/4", "dnspod/doh/6", "dnspod/dot/4", "dnspod/dot/6")

    @Test fun allIntegratedProfilesReachTheirTransportAndStaticNeverBootstraps() {
        val transport = HybridFixture(mixed)
        val ids = catalogue.profiles.map { it.id }
        val plan = MeasurementPlan(programme.id, AssetSelection(sequences = listOf(21)), listOf(ResolverGroup("all", ids)),
            emptyList(), controlled(110))
        val result = runMeasurementPlan(transport, plan.resolve(programmeCatalogue), ProbeControl())
        assertEquals(88, result.profiles.size)
        assertEquals(ids, result.rounds.single().dns.map { it.profile })
        assertTrue(result.rounds.single().dns.all { it.status == DnsStatus.RESOLVED })
        assertEquals(mapOf("dns_udp" to 29, "dns_tcp" to 29, "dns_doh" to 16, "dns_dot" to 14),
            result.budget.attempts.filterKeys { it in setOf("dns_udp", "dns_tcp", "dns_doh", "dns_dot") })
        assertEquals(4, result.budget.attempts[DNS_BOOTSTRAP])
        for (id in targets) {
            val profile = profile(id)
            val lookup = result.rounds.single().dns.single { it.profile == id }
            val address = if (profile.family == 4) first4 else first6
            assertEquals(address, lookup.bootstrap?.address)
            assertEquals(DnsRecordType.A, lookup.recordType)
            assertEquals(profile.protocol, lookup.attempts.single().protocol)
            val target = transport.targets.single { it.protocol == profile.protocol && it.address == address }
            assertEquals(profile.tlsHostname, target.hostname)
            assertEquals(transport.networkIdentity, target.network)
            assertEquals(transport.networkIdentity, transport.calls.single {
                it.host == profile.tlsHostname && it.type?.family == profile.family
            }.network)
        }
        val static = HybridFixture(mixed).apply { dohFailure = Outcome.NETWORK_ERROR }
        val failure = run(static, listOf("alidns/doh/4")).rounds.single().dns.single()
        assertEquals(DnsStatus.NETWORK_ERROR, failure.status)
        assertNull(failure.bootstrap)
        assertEquals(numeric("223.5.5.5"), static.targets.single().address)
        assertTrue(static.calls.isEmpty())
    }

    @Test fun preservesOrderedFamilySelectionAndDoesNotTryAnotherAddressOnFailure() {
        val failure = HybridFixture(mixed).apply { dohFailure = Outcome.TLS_ERROR }
        val result = run(failure, listOf(targets.first())).rounds.single().dns.single()
        assertEquals(first4, failure.targets.single().address)
        assertEquals(DnsStatus.TLS_ERROR, result.status)
        assertEquals(1, result.attempts.size)
        assertEquals(DnsProtocol.DOH, result.attempts.single().protocol)
        assertNull(result.attempts.single().peer)
        assertEquals(DnsStatus.RESOLVED, result.bootstrap?.status)
        val unavailable = HybridFixture(mixed).apply { backing.unavailable = setOf(6) }
        val skipped = run(unavailable, listOf("dnspod/doh/6")).rounds.single().dns.single()
        assertEquals(DnsStatus.NETWORK_UNAVAILABLE, skipped.status)
        assertFalse(unavailable.calls.isNotEmpty())
        assertNull(skipped.targetElapsedMs)

        val outcomes = listOf(
            listOf(first6) to DnsStatus.NO_DATA,
            emptyList<InetAddress>() to DnsStatus.NO_DATA,
            listOf(numeric("127.0.0.1"), numeric("198.18.0.1")) to DnsStatus.ANOMALOUS_ANSWER,
        )
        for ((answers, expected) in outcomes) {
            val transport = HybridFixture(answers)
            val lookup = run(transport, listOf(targets.first())).rounds.single().dns.single()
            assertEquals(expected, lookup.status)
            assertEquals(1, transport.calls.size)
            assertTrue(transport.targets.isEmpty())
            assertNull(lookup.targetElapsedMs)
        }
    }

    @Test fun legacyPlatformUsesTheBoundedAddressLookupAndFiltersItsMixedAnswers() {
        val legacy = LegacyNetworkDns()
        val transport = HybridFixture(mixed, supportsTypedPlatformDns = false).apply {
            platform = { _, control, begin -> legacy.lookup(1_000, control, begin) { mixed } }
        }
        val result = run(transport, listOf("dnspod/dot/6"), settings.copy(recordTypes = listOf(DnsRecordType.A, DnsRecordType.AAAA)))
        assertEquals(listOf(PlatformCall("dot.pub", null, transport.networkIdentity)), transport.calls)
        assertEquals(listOf(first6, first6), transport.targets.map { it.address })
        assertTrue(transport.targets.all { it.network == transport.networkIdentity })
        val dns = result.rounds.single().dns
        assertEquals(listOf(DnsRecordType.A, DnsRecordType.AAAA), dns.map { it.recordType })
        assertEquals(listOf(false, true), dns.map { it.bootstrap?.cacheHit })
    }

    @Test fun cachesAcrossQuestionsGroupsAndRoundsAndStartsEmptyOnTheNextRun() {
        val transport = HybridFixture(mixed)
        val ids = targets.take(3)
        val twoTypes = settings.copy(recordTypes = listOf(DnsRecordType.A, DnsRecordType.AAAA))
        val result = run(transport, ids, twoTypes)
        val lookups = result.rounds.single().dns
        assertEquals(3, result.budget.attempts[DNS_BOOTSTRAP])
        assertEquals(6, transport.targets.size)
        assertEquals(listOf(false, true, false, true, false, true), lookups.map { it.bootstrap?.cacheHit })
        assertEquals(listOf(120L, null, 120L, null, 120L, null), lookups.map { it.bootstrap?.durationMs })
        assertTrue(lookups.all { it.targetElapsedMs == 280L })

        val first = targets.first()
        val another = run(transport, listOf(first))
        assertEquals(1, another.budget.attempts[DNS_BOOTSTRAP])
        assertEquals(7, transport.targets.size)
        val grouped = MeasurementPlan(programme.id, AssetSelection(sequences = listOf(21)),
            listOf(ResolverGroup("one", listOf(first)), ResolverGroup("two", listOf(first))), listOf(first),
            controlled(40).copy(rounds = 2))
        val groups = runMeasurementPlan(transport, grouped.resolve(programmeCatalogue), ProbeControl())
        assertEquals(1, groups.budget.attempts[DNS_BOOTSTRAP])
        assertEquals(4, groups.budget.attempts["dns_doh"])
        assertEquals(listOf(false, true, true, true), groups.rounds.map { it.dns.single().bootstrap?.cacheHit })

        val cache = DynamicDnsBootstrap()
        val budget = RunBudget(null, null, null)
        val networkA = HybridFixture(mixed, networkIdentity = "network-a")
        val networkANewTransport = HybridFixture(mixed, networkIdentity = "network-a")
        val networkB = HybridFixture(listOf(second4), networkIdentity = "network-b")
        assertEquals(first4, cache.resolve(profile(first), networkA, 1_000, ProbeControl(), budget).address)
        assertTrue(cache.resolve(profile(first), networkANewTransport, 1_000, ProbeControl(), budget).cacheHit)
        assertEquals(second4, cache.resolve(profile(first), networkB, 1_000, ProbeControl(), budget).address)
        assertEquals(2, budget.usage().requestsUsed)
    }

    @Test fun approvedFourBootstrapAndFiveTargetApplicationAttempts() {
        val fixture = HybridFixture(mixed)
        val first = targets.first()
        val plan = MeasurementPlan(programme.id, AssetSelection(sequences = listOf(21)),
            listOf(ResolverGroup("first", listOf(first)), ResolverGroup("again", targets.take(3))), listOf(first), controlled(45))
        val combined = runMeasurementPlan(fixture, plan.resolve(programmeCatalogue), ProbeControl())
        val next = run(fixture, listOf(first))
        assertEquals(3, combined.budget.attempts[DNS_BOOTSTRAP])
        assertEquals(listOf(false, true, false, false), combined.rounds.flatMap { it.dns }.map { it.bootstrap?.cacheHit })
        assertEquals(1, next.budget.attempts[DNS_BOOTSTRAP])
        assertEquals(4, fixture.calls.size)
        assertEquals(5, fixture.targets.size)
    }

    @Test fun separatelyAdmitsBootstrapAndTargetWithOrWithoutACacheHit() {
        for (hit in listOf(false, true)) for (remaining in 0..2) {
            val transport = HybridFixture(mixed)
            val types = if (hit) listOf(DnsRecordType.A, DnsRecordType.AAAA) else listOf(DnsRecordType.A)
            val requests = 3 + (if (hit) 2 else 0) + remaining
            val round = run(transport, listOf(targets.first()), controlled(requests).copy(recordTypes = types)).rounds.single()
            val lookup = round.dns.last()
            assertEquals(hit, lookup.bootstrap?.cacheHit)
            val bootstrap = !hit && remaining >= 1
            val target = remaining >= if (hit) 1 else 2
            assertEquals(bootstrap, lookup.bootstrap?.startedUtc != null)
            assertEquals(target, lookup.attempts.isNotEmpty())
            assertEquals(if (target) 280L else null, lookup.targetElapsedMs)
            if (!target) {
                assertEquals(DnsStatus.BUDGET_LIMITED, lookup.status)
                assertFalse(round.comparable)
            }
        }
    }

    @Test fun sharedLedgerChargesSubmittedBootstrapAndSettlesPartialTargetBody() {
        TestLedgerDatabase(temp.newFile()).use { db ->
            val ledger = BudgetLedger(db)
            val metadataBytes = listOf("catalogue.json", "master.m3u8.txt", "media.m3u8.txt").sumOf { fixture(it).encodeToByteArray().size }
            ledger.initialise(metadataBytes + 200L, 8)
            ledger.settle(checkNotNull(ledger.reserve("segment", 80)), 16)
            val transport = HybridFixture(mixed).apply { backing.dohFault = BodyFault.CANCELLED }
            val result = run(transport, listOf(targets.first()), controlled(35), ledger = ledger)
            val lookup = result.rounds.single().dns.single()
            assertEquals(1, result.budget.attempts[DNS_BOOTSTRAP])
            assertEquals(1, result.budget.attempts["dns_doh"])
            assertEquals(3L, lookup.attempts.single().bytes)
            assertEquals(metadataBytes + 3L, result.budget.bytesReceived)
            assertEquals(metadataBytes + 19L, result.budget.shared?.confirmedBytes)
            assertEquals(0L, result.budget.shared?.uncertainBytes)
            assertEquals(2, result.budget.shared?.remainingRequests)
            assertEquals(RoundStatus.INTERRUPTED, result.rounds.single().status)
        }
        TestLedgerDatabase(temp.newFile()).use { db ->
            val ledger = BudgetLedger(db)
            val metadataBytes = listOf("catalogue.json", "master.m3u8.txt", "media.m3u8.txt").sumOf { fixture(it).encodeToByteArray().size }
            ledger.initialise(metadataBytes.toLong(), 8)
            val result = run(HybridFixture(mixed), listOf(targets.first()), controlled(35), ledger = ledger)
            assertEquals(1, result.budget.attempts[DNS_BOOTSTRAP])
            assertNull(result.budget.attempts["dns_doh"])
            assertEquals(0L, result.budget.shared?.remainingBytes)
            assertEquals(RoundStatus.DEFERRED_BUDGET, result.rounds.single().status)
            assertNull(result.rounds.single().dns.single().targetElapsedMs)
        }
    }

    @Test fun failureIsRetriedOnlyByTheNextScheduledLookupAndUnsubmittedWorkIsReleased() {
        val transport = HybridFixture(mixed).apply {
            platform = { _, _, begin ->
                check(begin())
                if (calls.size == 1) PlatformDnsResult(DnsStatus.TIMEOUT, elapsedMs = 120, startedUtc = Instant.EPOCH)
                else replied(mixed)
            }
        }
        val result = run(transport, listOf(targets.first()), settings.copy(rounds = 2))
        assertEquals(2, transport.calls.size)
        assertEquals(1, transport.targets.size)
        assertEquals(DnsStatus.TIMEOUT, result.rounds.first().dns.single().status)
        assertNull(result.rounds.first().dns.single().targetElapsedMs)
        assertTrue(result.rounds.first().comparable)
        assertEquals(DnsStatus.RESOLVED, result.rounds.last().dns.single().status)
        TestLedgerDatabase(temp.newFile()).use { db ->
            val ledger = BudgetLedger(db).apply { initialise(5 * MIB, 4) }
            val rejected = HybridFixture(mixed).apply {
                platform = { _, control, begin -> awaitPlatformDns(1_000, control, begin) { throw SecurityException() } }
            }
            val refused = run(rejected, listOf(targets.first()), controlled(40), ledger = ledger)
            assertNull(refused.budget.attempts[DNS_BOOTSTRAP])
            assertEquals(1, refused.budget.shared?.remainingRequests)
            assertEquals(DnsStatus.NETWORK_ERROR, refused.rounds.single().dns.single().status)
            assertTrue(rejected.targets.isEmpty())
        }
    }

    @Test fun cancellationAndNetworkLossDuringBootstrapDisregardLateResults() {
        for (reason in listOf(StopKind.CANCELLED, StopKind.NETWORK_LOST, StopKind.DEADLINE)) {
            var late: (() -> Unit)? = null
            val transport = HybridFixture(mixed).apply {
                platform = { timeout, control, begin ->
                    assertTrue(timeout in 1..4_000)
                    awaitPlatformDns(timeout, control, begin) { complete ->
                        late = { complete(replied(listOf(second4))) }
                        control.stop("Fixture run ended.", reason)
                    }
                }
            }
            val stopped = run(transport, listOf(targets.first()), controlled(50).copy(dnsTimeoutMs = 20_000))
            assertEquals(reason, stopped.stopped?.kind)
            val round = stopped.rounds.single()
            assertFalse(round.comparable)
            assertEquals(RoundStatus.INTERRUPTED, round.status)
            assertEquals(1, stopped.budget.attempts[DNS_BOOTSTRAP])
            assertEquals(DnsStatus.INTERRUPTED, round.dns.single().bootstrap?.status)
            assertTrue(transport.targets.isEmpty())
            val fresh = HybridFixture(mixed).apply {
                platform = { _, _, begin -> late?.invoke(); check(begin()); replied(mixed) }
            }
            assertEquals(first4, run(fresh, listOf(targets.first())).rounds.single().dns.single().bootstrap?.address)
            assertEquals(0, round.dns.single().attempts.size)
        }
        val lostBeforeTarget = HybridFixture(mixed).apply {
            beforeTarget = { it.stop("The selected network was lost.", StopKind.NETWORK_LOST) }
        }
        val result = run(lostBeforeTarget, listOf(targets.first()))
        assertEquals(StopKind.NETWORK_LOST, result.stopped?.kind)
        assertTrue(lostBeforeTarget.targets.isEmpty())
        assertNull(result.budget.attempts["dns_doh"])
        assertNull(result.rounds.single().dns.single().targetElapsedMs)
    }

    @Test fun reportsBootstrapSeparatelyAndRetainsItsEvidenceThroughHistoryAndExport() {
        val id = targets.first()
        val plan = MeasurementPlan(programme.id, AssetSelection(sequences = listOf(21)),
            listOf(ResolverGroup("test", listOf(id))), emptyList(), controlled(28).copy(rounds = 2))
        val transport = HybridFixture(mixed)
        val result = runMeasurementPlan(transport, plan.resolve(programmeCatalogue), ProbeControl())
        assertEquals(1, result.groupRankings.getValue("test").getValue(4).single().rank)
        val report = result.report("0.1.0")
        assertEquals(3, report.getInt("schema_version"))
        assertEquals(1, report.getInt("dns_catalogue_revision"))
        val configured = report.getJSONArray("resolver_profiles").getJSONObject(0)
        assertTrue(configured.isNull("address"))
        assertEquals("https://doh.pub/dns-query", configured.getString("endpoint"))
        assertEquals("doh.pub", configured.getString("tls_hostname"))
        assertEquals("dynamic", configured.getString("bootstrap_strategy"))
        val evidence = report.getJSONArray("rounds").objects().map { it.getJSONArray("dns").getJSONObject(0) }
        val initial = evidence.first()
        val boot = initial.getJSONObject("bootstrap")
        assertEquals(120, boot.getInt("duration_ms"))
        assertEquals(280, initial.getInt("elapsed_ms"))
        assertEquals(1, boot.getInt("request_attempts"))
        assertEquals(first4.hostAddress, boot.getString("selected_address"))
        val route = initial.getJSONArray("attempts").getJSONObject(0).getJSONObject("route")
        assertEquals(first4.hostAddress, route.getString("target_ip"))
        assertEquals(first4.hostAddress, route.getString("peer_ip"))
        val hit = evidence.last().getJSONObject("bootstrap")
        assertEquals("cache_hit", hit.getString("outcome"))
        assertTrue(hit.isNull("duration_ms"))
        assertEquals(0, hit.getInt("request_attempts"))
        assertFalse(report.getJSONObject("measurement_plan").toString().contains(first4.hostAddress.orEmpty()))
        assertFalse(report.getJSONObject("measurement_plan").toString().contains("bootstrap"))
        val offline = File(checkNotNull(System.getProperty("presto.offline.reports")))
        offline.mkdirs()
        offline.resolve("hybrid-bootstrap.presto.json").writeText(report.toString(2) + "\n")
        val file = temp.newFile()
        val stored = storedBenchmarkReport("fixture", report, null)
        file.writeText(stored.contents)
        val saved = SavedBenchmark.read(report)
        assertNotNull(saved.rounds.first().lookups(saved.profiles.single()).single().optJSONObject("bootstrap"))
        assertTrue(HistoryRecord(file, saved).replay(programmeCatalogue) is HistoryReplay.Ready.Controlled)
        assertEquals(report.portableValues(), JSONObject(reportDocument(file, ReportExport.FULL, programmeCatalogue).contents).portableValues())
        boot.put("detail", "https://fixture.invalid/?token=example")
        boot.put("wire_attempts", 80)
        boot.put("network_handle", "private fixture")
        file.writeText(storedBenchmarkReport("fixture", report, null).contents)
        val redacted = JSONObject(reportDocument(file, ReportExport.REDACTED, programmeCatalogue).contents)
        val safe = redacted.getJSONArray("rounds").getJSONObject(0).getJSONArray("dns").getJSONObject(0).getJSONObject("bootstrap")
        assertEquals(120, safe.getInt("duration_ms"))
        assertEquals(first4.hostAddress, safe.getString("selected_address"))
        assertEquals("resolved", safe.getJSONObject("detail").getString("code"))
        assertFalse(safe.has("network_handle"))
        assertFalse(safe.has("wire_attempts"))
        assertFalse(redacted.toString().contains("token=example"))
    }

    private fun profile(id: String) = catalogue.profiles.single { it.id == id }

    private fun controlled(requests: Int) = settings.copy(
        execution = ExecutionPolicy.Controlled(80 * MIB, requests, 4_000),
        objectCap = 24 * MIB,
    )

    private fun run(
        transport: HybridFixture, ids: List<String>, settings: BenchmarkSettings = this.settings, ledger: BudgetLedger? = null,
    ) = runBenchmark(transport, programme, AssetSelection(sequences = listOf(21)), ids.map(::profile), settings, ProbeControl(), ledger,
        catalogue.dns.revision)
}

private fun numeric(address: String) = checkNotNull(parseAddress(address))

private fun replied(addresses: List<InetAddress>) =
    PlatformDnsResult(DnsStatus.ANSWERED, addresses, elapsedMs = 120, startedUtc = Instant.EPOCH)

private data class PlatformCall(val host: String, val type: DnsRecordType?, val network: Any)
private data class TargetCall(val protocol: DnsProtocol, val address: InetAddress, val hostname: String, val network: Any)

private class HybridFixture(
    answers: List<InetAddress>,
    override val supportsTypedPlatformDns: Boolean = true,
    override val networkIdentity: Any = "fixture-network",
    val backing: FixtureTransport = FixtureTransport(),
) : BenchmarkTransport by backing {
    override val measurementRoute = "selected_android_network · Wi-Fi · network 42"
    val calls = mutableListOf<PlatformCall>()
    val targets = mutableListOf<TargetCall>()
    var dohFailure: Outcome? = null
    var beforeTarget: (ProbeControl) -> Unit = {}
    var platform: (Int, ProbeControl, () -> Boolean) -> PlatformDnsResult = { _, _, begin ->
        if (begin()) replied(answers) else PlatformDnsResult(DnsStatus.BUDGET_LIMITED)
    }

    override fun checkNetwork(control: ProbeControl) = beforeTarget(control)

    override fun platformDns(
        host: String, recordType: DnsRecordType?, timeoutMs: Int, control: ProbeControl, begin: () -> Boolean,
    ): PlatformDnsResult {
        calls += PlatformCall(host, recordType, networkIdentity)
        return platform(timeoutMs, control, begin)
    }

    override fun http(
        task: HttpTask, limit: Long, timeoutMs: Int, control: ProbeControl, receive: (Int) -> Unit,
    ): HttpReply {
        if (task.kind != "dns_doh") return backing.http(task, limit, timeoutMs, control, receive)
        targets += TargetCall(DnsProtocol.DOH, checkNotNull(task.target), task.url.host, networkIdentity)
        assertEquals("/dns-query", task.url.encodedPath)
        assertEquals(443, task.url.port)
        assertNotNull(task.dnsMessage)
        dohFailure?.let { return HttpReply(Transfer(task.url.host, it, route = SocketEvidence(measurementRoute), totalSeconds = 0.28)) }
        val reply = backing.http(task, limit, timeoutMs, control, receive)
        return HttpReply(reply.transfer.copy(totalSeconds = 0.28), reply.body, reply.location)
    }

    override fun dns(
        host: String, recordType: DnsRecordType, profile: ResolverProfile, protocol: DnsProtocol,
        timeoutMs: Int, control: ProbeControl,
    ): DnsAttempt {
        if (protocol == DnsProtocol.DOT) {
            targets += TargetCall(protocol, checkNotNull(profile.address), checkNotNull(profile.tlsHostname), networkIdentity)
        }
        return backing.dns(host, recordType, profile, protocol, timeoutMs, control).copy(elapsedMs = 280)
    }
}
