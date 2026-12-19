package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.BuildConfig
import io.github.aud_sin.presto.tv.network.ProbeControl
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MeasurementPlanTest {
    @get:Rule val directory = TemporaryFolder()
    private val vector = JSONObject(File(checkNotNull(System.getProperty("presto.contract.fixture"))).readText())
    private val source = vector.getJSONObject("measurement_plan")
    private val catalogues = bundledCatalogues().withLegacyFixtureProgramme()

    @Test fun preservesTheWindowsPlanOnReexport() {
        val plan = read(source)
        val encoded = plan.record()
        assertEquals(source.portableValues(), encoded.portableValues())
        assertEquals(plan, read(encoded))
        assertEquals(1_250, plan.settings.httpsTimeoutMs)
        assertEquals(500, plan.settings.dnsTimeoutMs)
        assertEquals(source.getLong("max_bytes"), plan.limits.maxBytes)
        assertEquals(source.getInt("max_requests"), plan.limits.maxRequests)
        assertEquals(source.getLong("max_segment_bytes"), plan.settings.objectCap)
        assertEquals(2, plan.settings.paceMs)
        assertEquals(listOf(23L, 21L), plan.selection.sequences)
        assertEquals(listOf("chongqing/udp/4"), plan.controls)
        val output = File(checkNotNull(System.getProperty("presto.offline.plan")))
        output.parentFile?.mkdirs()
        output.writeText(encoded.toString(2) + "\n")
    }

    @Test fun rejectsOrdinarySettingsEvenWithPortableCatalogueSelections() {
        val error = assertThrows(PlanError::class.java) {
            read(source).copy(settings = BenchmarkSettings(BenchmarkMode.STANDARD, execution = ExecutionPolicy.Ordinary))
        }
        assertEquals("Ordinary execution cannot be exported as a version 1 measurement plan.", error.message)
    }

    @Test fun rejectsUnsupportedSettingsAndPrivateOrUnexpectedFields() {
        reject("matching DNS record type") { put("families", JSONArray(listOf(4, 6))) }
        reject("matching DNS record type") { put("families", JSONArray(listOf(4, 4))) }
        reject("A, AAAA or both") { put("record_types", JSONArray(listOf("A", "TXT"))) }
        reject("Cross-pathway") { getJSONObject("selection").put("pathways", JSONArray(listOf("ap", "fa"))) }
        reject("steering") { getJSONObject("steering").put("reloads", 1) }
        reject("attribution") { put("external_attribution", true) }
        reject("hash verification") { put("verify_hashes", true) }
        reject("screening") { put("screen_hostname", "cdn.example") }
        reject("requires a programme ID") { getJSONObject("selection").put("programme_id", JSONObject.NULL) }
        reject("public catalogue") { getJSONObject("selection").put("programme_id", "192.168.1.100") }
        reject("portable catalogue") { getJSONObject("selection").put("preview_id", "https://cdn.example/preview?signed=fixture") }
        reject("version 1") { getJSONObject("selection").put("extra_field", "fixture") }
        reject("whole milliseconds") { put("dns_timeout_s", 0.5005) }
        reject("fixed controls") { put("controls", JSONArray(listOf("hinet/tcp/4"))) }
        for (id in listOf("fixture/tcp/4", "chongqing/tcp/6", "hinet/dot/4", "114dns/doh/4")) {
            val unknown = JSONObject(source.toString())
            unknown.getJSONArray("groups").getJSONObject(0).getJSONArray("profiles").put(0, id)
            assertThrows(id, PlanError::class.java) { read(unknown).resolve(catalogues) }
        }
        assertThrows(PlanError::class.java) { MeasurementPlan.read(ByteArray(MIB.toInt() + 1).inputStream()) }
    }

    @Test fun rejectsTheDynamicDnsIdentityInSchemaOnePlans() {
        val modified = JSONObject(source.toString())
        modified.getJSONArray("groups").getJSONObject(0).getJSONArray("profiles").put(0, CurrentNetworkDns.id)
        val error = assertThrows(PlanError::class.java) { read(modified) }
        assertEquals("Current network DNS cannot be exported as a version 1 measurement plan.", error.message)
    }

    @Test fun replaysPortableEncryptedProfilesAndSettlesBothFamiliesInTheSharedLedger() {
        val ids = listOf("alidns/doh/6", "google/dot/4", "cloudflare/udp/6", "hinet/tcp/4")
        val original = read(source)
        val plan = original.copy(
            groups = listOf(ResolverGroup("dual", ids)), controls = listOf(ids.first()),
            selection = original.selection.copy(sequences = listOf(21)),
            settings = original.settings.copy(rounds = 1, families = listOf(6, 4),
                recordTypes = listOf(DnsRecordType.A, DnsRecordType.AAAA), order = CandidateOrder.LISTED),
        )
        val resolved = read(plan.record()).resolve(catalogues)
        assertEquals(plan, resolved.plan)
        val profiles = resolved.groups.getValue("dual")
        assertEquals(ids, profiles.map { it.id })
        assertEquals("https://dns.alidns.com/dns-query", profiles[0].endpoint)
        assertEquals(parseAddress("2400:3200::1"), profiles[0].address)
        assertEquals("dns.google", profiles[1].endpoint)
        val transport = FixtureTransport().apply { udpTruncates = true }
        val result = TestLedgerDatabase(directory.newFile()).use { db ->
            val ledger = BudgetLedger(db)
            ledger.initialise(8 * MIB, 30)
            runMeasurementPlan(transport, resolved, ProbeControl(), ledger)
        }
        assertEquals(listOf(6, 4), result.rounds.map { it.family })
        assertEquals(listOf(500, 500), transport.dohTimeouts)
        assertTrue(transport.http.filter { it.kind == "dns_doh" }.all { it.target == profiles.first().address })
        assertTrue(transport.questions.contains(Triple("cloudflare/udp/6", DnsProtocol.UDP, DnsRecordType.A)))
        assertTrue(transport.questions.contains(Triple("google/dot/4", DnsProtocol.DOT, DnsRecordType.AAAA)))
        assertTrue(result.rounds.all { it.samples.single().job.profiles == ids.sorted() })
        val dns = result.rounds.first().dns
        assertEquals(ids.flatMap { listOf(it to DnsRecordType.A, it to DnsRecordType.AAAA) },
            dns.map { it.profile to it.recordType })
        val doh = dns.filter { it.profile == ids.first() }.map { it.attempts.single() }
        assertTrue(doh.all { it.bytes > 0 && it.tlsVerified && it.records.single().ttl == 45L })
        assertEquals(mapOf("catalogue" to 1, "master_playlist" to 1, "media_playlist" to 1,
            "dns_doh" to 2, "dns_dot" to 2, "dns_udp" to 2, "dns_tcp" to 4, "segment" to 2), result.budget.attempts)
        assertEquals(result.discovery.sumOf { it.transfer.bytes } + doh.sumOf { it.bytes } + 16, result.budget.bytesReceived)
        val balance = checkNotNull(result.budget.shared)
        assertEquals(result.budget.requestsUsed, balance.requestsUsed)
        assertEquals(result.budget.bytesReceived, balance.confirmedBytes)
        assertEquals(0L, balance.uncertainBytes)

        val report = result.report(BuildConfig.VERSION_NAME)
        val round = report.getJSONArray("rounds").objects().single()
        assertEquals(listOf(6, 4), round.getJSONArray("comparable_families").indices())
        assertEquals(8, round.getJSONArray("dns").length())
        val route = round.getJSONArray("samples").getJSONObject(0).getJSONObject("route")
        assertEquals("2001:db8::2", route.getString("source_ip"))
        assertEquals(40000, route.getInt("source_port"))
        assertEquals(parseAddress("2606:4700::2"), parseAddress(route.getString("peer_ip")))
        val encrypted = round.getJSONArray("dns").getJSONObject(0).getJSONArray("attempts").getJSONObject(0)
        assertEquals(443, encrypted.getJSONObject("route").getInt("target_port"))
        assertEquals(doh.first().bytes, encrypted.getLong("bytes_received"))
        val rankings = report.getJSONObject("rankings")
        for (family in listOf("4", "6")) {
            val rows = rankings.getJSONArray(family).objects()
            assertTrue(rows.all { it.getInt("rank") == 1 })
            assertTrue(rows.all { it.getJSONObject("dns_diagnostics").getInt("lookups") == 1 })
            assertEquals(1, rows.single { it.getString("profile") == ids[2] }.getJSONObject("dns_diagnostics")
                .getJSONObject("tcp_fallback_outcomes").getInt("answered"))
        }
        assertFalse(report.toString().contains("example="))
        val output = File(checkNotNull(System.getProperty("presto.offline.reports")))
        output.mkdirs()
        output.resolve("dual-stack-ledger.presto.json").writeText(report.toString(2) + "\n")
    }

    @Test fun refreshesDiscoveryOncePerRoundAndKeepsOrderedGroupEvidenceAndLedgerAccounting() {
        val plan = read(source)
        val transport = FixtureTransport(sharedPeer = false)
        val file = directory.newFile()
        TestLedgerDatabase(file).use { db -> BudgetLedger(db).initialise(8 * MIB, 80) }
        val resolved = plan.resolve(catalogues)
        val result = withLedgerLock(file) {
            TestLedgerDatabase(file).use { db -> runMeasurementPlan(transport, resolved, ProbeControl(), BudgetLedger(db)) }
        }
        assertEquals(6, transport.http.count { it.kind != "segment" })
        assertEquals(listOf("west", "east", "west", "east"), result.rounds.map { it.group })
        val peers = listOf("199.232.163.6", "17.253.117.135")
        for ((round, expected) in result.rounds.zip(vector.getJSONArray("plan_order").objects())) {
            assertEquals(expected.getInt("round"), round.number)
            assertEquals(expected.getString("group"), round.group)
            assertEquals(RoundStatus.FINISHED, round.status)
            assertEquals("video.fixture", round.asset?.rendition?.stableVariant)
            assertEquals(listOf(23L, 21L), round.segments.map { it.sequence })
            val group = plan.groups.single { it.id == round.group }
            assertEquals(expected.getJSONArray("dns").indices().map(group.profiles::get), round.dns.map { it.profile })
            assertEquals(expected.getJSONArray("peers").indices().map(peers::get), round.jobs.map { it.address })
            assertEquals(listOf(23L, 23L, 21L, 21L), round.jobs.flatMap { it.sequences })
        }
        val report = result.report(BuildConfig.VERSION_NAME)
        assertEquals(source.portableValues(), report.getJSONObject("measurement_plan").portableValues())
        assertEquals(0.002, report.getJSONObject("settings").getDouble("pace_s"), 0.0)
        assertEquals(0, report.getJSONObject("rankings").length())
        assertEquals(setOf("east", "west"), report.getJSONObject("group_rankings").keys().asSequence().toSet())
        val budget = report.getJSONObject("budget")
        val shared = budget.getJSONObject("shared")
        assertEquals(32, shared.getInt("requests_used"))
        assertEquals(result.budget.bytesReceived, shared.getLong("confirmed_bytes"))
        assertEquals(0L, shared.getLong("uncertain_reserved_bytes"))
        assertFalse(report.toString().contains("example="))
        val reports = File(checkNotNull(System.getProperty("presto.offline.reports")))
        reports.mkdirs()
        reports.resolve("planned-ledger.presto.json").writeText(report.toString(2) + "\n")
        val frozen = plan.copy(selection = AssetSelection()).fixedTo(result.rounds.first())
        assertEquals("preview.fixture", frozen.selection.preview)
        assertEquals("video.fixture", frozen.selection.variant)
        assertEquals(3840 to 1600, frozen.selection.resolution)
        assertEquals(listOf(23L, 21L), read(frozen.record()).selection.sequences)

        val cancelled = withLedgerLock(file) {
            TestLedgerDatabase(file).use { db ->
                val interrupted = FixtureTransport().apply { fault = BodyFault.CANCELLED }
                runMeasurementPlan(interrupted, resolved, ProbeControl(), BudgetLedger(db))
            }
        }
        assertEquals(RoundStatus.INTERRUPTED, cancelled.rounds.single().status)
        assertEquals(3L, cancelled.rounds.single().samples.single().transfer.bytes)
        val final = checkNotNull(cancelled.budget.shared)
        assertEquals(result.budget.requestsUsed + cancelled.budget.requestsUsed, final.requestsUsed)
        assertEquals(result.budget.bytesReceived + cancelled.budget.bytesReceived, final.confirmedBytes)
        assertEquals(0L, final.uncertainBytes)
    }

    @Test fun defersEveryGroupWhenItsWholeFamilyCannotFitTheSharedBudget() {
        val transport = FixtureTransport(sharedPeer = false)
        val plan = read(source).resolve(catalogues)
        TestLedgerDatabase(directory.newFile()).use { db ->
            val ledger = BudgetLedger(db)
            ledger.initialise(MIB, 80)
            val result = runMeasurementPlan(transport, plan, ProbeControl(), ledger)
            assertEquals(4, result.rounds.size)
            assertTrue(result.rounds.all {
                it.status == RoundStatus.DEFERRED_BUDGET && it.jobs.size == 4 &&
                    it.samples.isEmpty() && it.admission?.admitted == false
            })
            assertTrue(transport.http.none { it.kind == "segment" })
            assertEquals(16, ledger.totals().requestsUsed)
        }
    }

    @Test fun reportsDiscoveryDeferredWhenOlderRunsHaveUsedAllAttempts() {
        val transport = FixtureTransport()
        TestLedgerDatabase(directory.newFile()).use { db ->
            val ledger = BudgetLedger(db)
            ledger.initialise(MIB, 1)
            checkNotNull(ledger.reserve("dns_udp", 0))
            val result = runMeasurementPlan(transport, read(source).resolve(catalogues), ProbeControl(), ledger)
            assertTrue(transport.http.isEmpty())
            assertTrue(transport.dns.isEmpty())
            assertEquals(Outcome.BUDGET_LIMITED, result.discovery.single().transfer.outcome)
            assertEquals(RoundStatus.DEFERRED_BUDGET, result.rounds.single().status)
            assertEquals(0, result.budget.requestsUsed)
            assertEquals(0, result.budget.shared?.remainingRequests)
        }
    }

    @Test fun reportsExpiredFixedMediaWithoutSubstitutingAnAlternative() {
        val plan = read(source)
        for ((selection, expected) in listOf(
            plan.selection.copy(preview = "expired") to Pair("fixed public preview", 1),
            plan.selection.copy(variant = "expired") to Pair("rendition attributes", 2),
            plan.selection.copy(requiredCodecs = "av01.0.00M.08") to Pair("rendition attributes", 2),
            plan.selection.copy(resolution = 1920 to 800) to Pair("rendition attributes", 2),
            plan.selection.copy(videoRange = "HLG") to Pair("rendition attributes", 2),
            plan.selection.copy(pathway = "ak") to Pair("rendition attributes", 2),
            plan.selection.copy(sequences = listOf(25L)) to Pair("missing or marked as a gap", 3),
        )) {
            val transport = FixtureTransport()
            val result = runMeasurementPlan(transport, plan.copy(selection = selection).resolve(catalogues), ProbeControl())
            assertEquals(expected.second, transport.http.size)
            assertEquals(RoundStatus.DISCOVERY_FAILED, result.rounds.single().status)
            assertTrue(result.rounds.single().error.orEmpty().contains(expected.first))
            assertTrue(transport.dns.isEmpty())
        }
    }

    private fun reject(reason: String, change: JSONObject.() -> Unit) {
        val invalid = JSONObject(source.toString()).apply(change)
        val error = assertThrows(PlanError::class.java) { read(invalid) }
        assertTrue(error.message, error.message.orEmpty().contains(reason, ignoreCase = true))
    }

    private fun read(record: JSONObject) = MeasurementPlan.read(record.toString().byteInputStream())
    private fun JSONArray.indices() = List(length(), ::getInt)

    private fun Any.portableValues(): Any = when (this) {
        is JSONObject -> keys().asSequence().associateWith { this.get(it).portableValues() }
        is JSONArray -> List(length()) { get(it).portableValues() }
        is Number -> toDouble()
        else -> this
    }
}
