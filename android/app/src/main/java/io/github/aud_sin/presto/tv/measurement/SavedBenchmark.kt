package io.github.aud_sin.presto.tv.measurement

import java.time.Duration
import java.time.Instant
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal class UnsupportedReport : IllegalArgumentException()

internal enum class SavedRunStatus {
    COMPLETED, INCOMPLETE, FAILED, CANCELLED, FOREGROUND, NETWORK_LOST, VPN, DEADLINE, UNKNOWN,
}

internal data class SavedProfile(
    val id: String, val resolver: String, val protocol: String?, val address: String?, val endpoint: String?,
    val bootstrapStrategy: String?,
) {
    fun matches(profile: ResolverProfile): Boolean =
        id == profile.id && resolver == profile.resolver && protocol == profile.protocol.name.lowercase() &&
            address?.let(::parseAddress) == profile.address && endpoint == profile.endpoint &&
            (bootstrapStrategy == profile.bootstrapStrategy || bootstrapStrategy == null && profile.bootstrap != DnsBootstrap.Dynamic)
}

internal data class SavedComparison(val group: String, val family: Int, val rows: List<ResolverStatistics>)

internal class SavedBenchmark private constructor(private val document: JSONObject) {
    val started = document.instant("started_utc")
    val finished = document.instant("finished_utc")
    val elapsedSeconds = started?.let { start ->
        finished?.takeUnless { it < start }?.let { Duration.between(start, it) }?.let { it.seconds + it.nano / 1e9 }
    }
    private val settings = document.getJSONObject("settings")
    val isOrdinary = settings.optionalString("execution_policy") == ExecutionPolicy.Ordinary.id
    val mode = BenchmarkMode.entries.firstOrNull { it.name.lowercase() == settings.optionalString("mode") }
    val expectedRounds = settings.int("rounds")?.takeIf { it > 0 }
    val families = settings.getJSONArray("families").entries().map { value ->
        (value as? Int)?.takeIf { it == 4 || it == 6 } ?: invalidReport()
    }.also { if (it.isEmpty() || it.distinct() != it) invalidReport() }
    val profiles = document.getJSONArray("resolver_profiles").objects().map {
        SavedProfile(it.text("id"), it.text("resolver"), it.optionalString("transport"), it.optionalString("address"),
            it.optionalString("endpoint"), it.optionalString("bootstrap_strategy"))
    }.also { if (it.map(SavedProfile::id).distinct().size != it.size) invalidReport() }
    val route = document.optJSONObject("network")?.optionalString("android_selected_network")
    private val budget = document.optJSONObject("budget")
    val bytes = budget?.long("bytes_received")?.takeIf { it >= 0 }
    val attempts = budget?.optJSONObject("requests")?.let { totals ->
        totals.keys().asSequence().map { totals.int(it) }.toList().let { counts ->
            if (counts.all { it != null && it >= 0 }) {
                counts.filterNotNull().sumOf(Int::toLong).takeIf { it <= Int.MAX_VALUE }?.toInt()
            }
            else null
        }
    }
    val rounds = document.getJSONArray("rounds").objects().map(::SavedRound)
    val discovery = document.getJSONArray("discovery_http").objects()
    val interruption = document.optJSONObject("interruption")
    val configurationEvidence: String get() = json(
        "settings" to settings, "measurement_plan" to document.opt("measurement_plan"),
        "resolver_profiles" to document.getJSONArray("resolver_profiles"),
        "network" to document.opt("network"), "upstream_path" to document.opt("upstream_path"),
        "interruption" to interruption, "budget" to budget,
    ).apply { document.int("dns_catalogue_revision")?.let { put("dns_catalogue_revision", it) } }.toString(2)
    val comparisons = document.getJSONObject("group_rankings").let { groups ->
        // JSON object order is unspecified. Use the recorded plan order where available.
        val recordedOrder = document.optJSONObject("measurement_plan")?.optJSONArray("groups")
            ?.entries().orEmpty().mapNotNull { (it as? JSONObject)?.optionalString("id") }
        (recordedOrder + groups.keys().asSequence().sorted().toList()).distinct().filter(groups::has).flatMap { group ->
            val saved = groups.getJSONObject(group)
            if (saved.keys().asSequence().any { key -> families.none { it.toString() == key } }) invalidReport()
            families.filter { saved.has(it.toString()) }.map { family ->
                val rows = saved.getJSONArray(family.toString()).objects().map(::savedRanking)
                if (rows.map { it.profile }.distinct().size != rows.size) invalidReport()
                SavedComparison(group, family, rows)
            }
        }
    }
    val status = when (document.opt("interrupted")) {
        true -> when (interruption?.optionalString("kind")) {
            "cancelled" -> if (interruption.optionalString("reason") == "Benchmark cancelled when the app left the foreground.")
                SavedRunStatus.FOREGROUND else SavedRunStatus.CANCELLED
            "network_lost" -> SavedRunStatus.NETWORK_LOST
            "vpn" -> SavedRunStatus.VPN
            "deadline" -> SavedRunStatus.DEADLINE
            else -> SavedRunStatus.UNKNOWN
        }
        false -> when {
            rounds.isEmpty() || rounds.any { it.status == null } -> SavedRunStatus.UNKNOWN
            rounds.all { it.status in failedRounds } ||
                comparisons.flatMap { it.rows }.let { rows ->
                    rows.any { it.attempted > 0 } && rows.all { it.completed == 0 }
                } -> SavedRunStatus.FAILED
            expectedRounds != null && comparisons.isNotEmpty() && rounds.all { it.status == "finished" } &&
                comparisons.all { comparison ->
                    rounds.count { it.group == comparison.group && it.comparable(comparison.family) } == expectedRounds
                } -> SavedRunStatus.COMPLETED
            else -> SavedRunStatus.INCOMPLETE
        }
        else -> SavedRunStatus.UNKNOWN
    }

    fun replay(catalogues: Catalogues?): SavedReplay {
        val source = document.optJSONObject("measurement_plan") ?: return SavedReplay.Unavailable(
            if (isOrdinary) ReplayLimit.ORDINARY_SELECTION else ReplayLimit.NO_PLAN,
        )
        if (budget == null || document.opt("manual_source") != false) return SavedReplay.Unavailable(ReplayLimit.SETTINGS)
        if (!budget.isNull("shared")) return SavedReplay.Unavailable(ReplayLimit.SHARED_BUDGET)
        val route = route?.takeIf { it.startsWith("selected_android_network · ") }
            ?: return SavedReplay.Unavailable(ReplayLimit.NETWORK)
        if (catalogues == null) return SavedReplay.Unavailable(ReplayLimit.PROFILES)
        return try {
            val plan = source.toString().byteInputStream().use(MeasurementPlan::read)
            val limits = plan.limits
            val timeout = settings.milliseconds("run_timeout_s")?.takeIf { it in 1..limits.runTimeoutMs }
                ?: return SavedReplay.Unavailable(ReplayLimit.SETTINGS)
            val exact = plan.copy(settings = plan.settings.copy(execution = limits.copy(runTimeoutMs = timeout)))
            if (!settingsMatch(exact.settings)) return SavedReplay.Unavailable(ReplayLimit.SETTINGS)
            val available = catalogues.profiles.associateBy { it.id }
            val required = exact.groups.flatMap { it.profiles }.toSet()
            if (required != profiles.map { it.id }.toSet() ||
                profiles.any { saved -> available[saved.id]?.let(saved::matches) != true }) {
                return SavedReplay.Unavailable(ReplayLimit.PROFILES)
            }
            SavedReplay.Ready(exact.resolve(catalogues), route)
        } catch (error: PlanError) {
            SavedReplay.Unavailable(if (error.programmeUnavailable) ReplayLimit.PROGRAMME else ReplayLimit.SETTINGS)
        } catch (_: IllegalArgumentException) {
            SavedReplay.Unavailable(ReplayLimit.SETTINGS)
        }
    }

    fun ordinaryReplayLimit(expected: BenchmarkSettings, selected: List<DnsSelection>): ReplayLimit? {
        if (!isOrdinary || expected.execution != ExecutionPolicy.Ordinary || budget == null ||
            document.opt("manual_source") != false || !document.isNull("measurement_plan")) return ReplayLimit.SETTINGS
        if (!budget.isNull("shared")) return ReplayLimit.SHARED_BUDGET
        if (!settingsMatch(expected) || !settings.has("run_timeout_s") || !settings.isNull("run_timeout_s")) {
            return ReplayLimit.SETTINGS
        }
        if (selected.map { it.id } != profiles.map { it.id } || !selected.zip(profiles).all { (profile, saved) ->
            when (profile) {
                CurrentNetworkDns -> saved.resolver == profile.id && saved.protocol == null &&
                    saved.address == null && saved.endpoint == null
                is ResolverProfile -> saved.matches(profile)
            }
        }) return ReplayLimit.PROFILES
        return null
    }

    private fun settingsMatch(expected: BenchmarkSettings): Boolean {
        val limits = expected.controlled
        val usage = budget ?: return false
        val equalLimits = if (limits == null) listOf(settings, usage).all {
            it.has("max_bytes") && it.isNull("max_bytes") && it.has("max_requests") && it.isNull("max_requests")
        } else settings.long("max_bytes") == limits.maxBytes && settings.int("max_requests") == limits.maxRequests &&
            usage.long("max_bytes") == limits.maxBytes && usage.int("max_requests") == limits.maxRequests
        return mode == expected.mode && settings.optionalString("execution_policy") == expected.execution.id &&
            expectedRounds == expected.rounds && settings.int("segments") == expected.segments && equalLimits &&
            settings.milliseconds("request_timeout_s") == expected.httpsTimeoutMs &&
            settings.milliseconds("dns_timeout_s") == expected.dnsTimeoutMs &&
            settings.long("max_segment_bytes") == expected.objectCap &&
            (if (mode == BenchmarkMode.QUICK) settings.long("quick_range_bytes") == expected.quickRange
                else settings.has("quick_range_bytes") && settings.isNull("quick_range_bytes")) &&
            settings.long("seed") == expected.seed && settings.optionalString("order") == expected.order.name.lowercase() &&
            settings.milliseconds("pace_s") == expected.paceMs && families == expected.families &&
            settings.optJSONArray("record_types")?.entries() == expected.recordTypes.map { it.name } &&
            settings.opt("screen_only") == false
    }

    companion object {
        fun read(text: String): SavedBenchmark {
            val parser = JSONTokener(text)
            val document = parser.nextValue() as? JSONObject ?: invalidReport()
            if (parser.nextClean() != '\u0000') invalidReport()
            return read(document)
        }

        fun read(document: JSONObject): SavedBenchmark {
            val version = document.int("schema_version") ?: invalidReport()
            if (version != 3 || document.text("platform") != "android") throw UnsupportedReport()
            return SavedBenchmark(document)
        }
    }
}

internal enum class ReplayLimit { ORDINARY_SELECTION, NO_PLAN, SETTINGS, SHARED_BUDGET, PROFILES, NETWORK, PROGRAMME }

internal sealed interface SavedReplay {
    data class Ready(val plan: ResolvedPlan, val route: String) : SavedReplay
    data class Unavailable(val limit: ReplayLimit) : SavedReplay
}

private val failedRounds = setOf("discovery_failed", "interface_unavailable", "no_eligible_endpoints")
private val roundStatuses = RoundStatus.entries.map { it.name.lowercase() }.toSet() + "partial"

internal class SavedRound(private val record: JSONObject) {
    val group = record.text("group")
    val number = record.requiredInt("number", minimum = 1)
    val rawStatus = record.optionalString("status")
    val status = rawStatus?.takeIf { it in roundStatuses }
    val asset = record.optJSONObject("asset")
    val samples = record.getJSONArray("samples").objects()
    private val dns = record.getJSONArray("dns").objects()
    private val comparableFamilies = record.getJSONArray("comparable_families").entries()
    private val budgetCutFamilies = record.getJSONArray("budget_cut_families").entries()
    private val admissions = record.getJSONArray("admission").objects()

    fun comparable(family: Int) = family in comparableFamilies
    fun fullEvidence(): String = record.toString(2)

    fun samples(family: Int, profile: String) = samples.filter {
        it.int("family") == family && profile in it.optJSONArray("profiles")?.entries().orEmpty()
    }

    fun lookups(profile: SavedProfile?) = dns.filter {
        profile != null && it.optJSONObject("profile")?.let { saved ->
            saved.optionalString("resolver") == profile.resolver && saved.optionalString("transport") == profile.protocol &&
                saved.optionalString("address") == profile.address && saved.optionalString("endpoint") == profile.endpoint
        } == true
    }

    fun evidence(family: Int, profile: SavedProfile?, id: String): String = JSONObject().apply {
        for (key in record.keys()) put(key, record.get(key))
        put("samples", JSONArray(samples(family, id)))
        put("dns", JSONArray(lookups(profile)))
        put("admission", JSONArray(admissions.filter { it.int("family") == family }))
    }.toString(2)

    fun familyStatus(family: Int): String? = when {
        status == "discovery_failed" -> status
        family in budgetCutFamilies -> "deferred_budget"
        status != "partial" -> status
        else -> admissions.singleOrNull { it.int("family") == family }?.optionalString("status")
    }
}

private fun savedRanking(row: JSONObject): ResolverStatistics = with(row) {
    val dns = getJSONObject("dns_diagnostics")
    ResolverStatistics(
        profile = text("profile"), rank = if (get("rank") == JSONObject.NULL) null else requiredInt("rank", minimum = 1),
        comparisonRounds = requiredInt("comparison_rounds"),
        successfulRounds = requiredInt("successful_rounds"), attempted = requiredInt("attempted"),
        completed = requiredInt("completed"), successRate = number("success_rate"),
        transferSuccessRate = number("transfer_success_rate"), onTimeRate = number("real_time_delivery_success_rate"),
        attemptedOnTimeRate = number("attempted_real_time_delivery_success_rate"), onTimeSegments = int("on_time_segments"),
        attemptedSegmentSlots = int("attempted_segment_slots"), completeSegments = int("complete_segments"),
        endToEndMbps = distribution("end_to_end_mbps"), payloadMbps = distribution("payload_mbps"),
        deliveryRatio = distribution("download_to_duration"), roundMedianDeliveryRatio = distribution("round_median_delivery_ratio"),
        dns = DnsDiagnostics(dns.requiredInt("lookups"), dns.requiredInt("tested_lookups"), dns.requiredInt("resolved_lookups"),
            dns.number("resolution_rate"), dns.counts("lookup_outcomes"), dns.counts("attempt_outcomes"),
            dns.counts("issues"), dns.counts("tcp_fallback_outcomes"), dns.distribution("latency_ms")),
        nodes = getJSONArray("cdn_nodes").objects().map(::savedNode),
        bestNodes = getJSONArray("best_observed_nodes").objects().map(::savedNode),
        provisional = opt("provisional") as? Boolean ?: invalidReport(),
    )
}

private fun savedNode(node: JSONObject): NodeStatistics = with(node) {
    NodeStatistics(text("hostname"), text("address"), requiredInt("observed_rounds"), requiredInt("eligible_rounds"),
        requiredInt("attempted"), requiredInt("completed"), number("transfer_success_rate") ?: invalidReport(),
        number("real_time_delivery_success_rate"), distribution("download_to_duration"), distribution("end_to_end_mbps"))
}

private fun JSONObject.distribution(key: String) = with(getJSONObject(key)) {
    Distribution(requiredInt("count"), number("mean"), number("median"), number("p10"), number("cv"))
}

private fun JSONObject.counts(key: String) = with(getJSONObject(key)) {
    keys().asSequence().associateWith { requiredInt(it) }
}

private fun invalidReport(): Nothing = throw JSONException("Invalid saved Android benchmark report.")
internal fun JSONArray.entries(): List<Any> = List(length(), ::get)
private fun JSONObject.number(key: String) = (opt(key) as? Number)?.toDouble()?.takeIf(Double::isFinite)
internal fun JSONObject.long(key: String) = when (val value = opt(key)) {
    is Int -> value.toLong()
    is Long -> value
    else -> null
}
private fun JSONObject.int(key: String) = long(key)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
private fun JSONObject.requiredInt(key: String, minimum: Int = 0) = int(key)?.takeIf { it >= minimum } ?: invalidReport()
private fun JSONObject.text(key: String) = optionalString(key) ?: invalidReport()
private fun JSONObject.instant(key: String) = optionalString(key)?.let { runCatching { Instant.parse(it) }.getOrNull() }
private fun JSONObject.milliseconds(key: String) = number(key)?.let { seconds ->
    val millis = seconds * 1000
    val rounded = kotlin.math.round(millis)
    rounded.toInt().takeIf { rounded in 0.0..Int.MAX_VALUE.toDouble() && kotlin.math.abs(millis - rounded) < 0.000001 }
}
