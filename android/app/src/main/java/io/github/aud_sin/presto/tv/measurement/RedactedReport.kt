package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.network.StopKind
import io.github.aud_sin.presto.tv.network.addressIssue
import java.time.format.DateTimeParseException
import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONObject

internal fun redactReport(source: JSONObject, catalogues: Catalogues): JSONObject {
    if (source.opt("schema_version") != 3 || source.opt("platform") != "android") throw UnsupportedReport()
    return ReportRedaction(catalogues).convert(source)
}

private val appleHosts = setOf(
    "uts-api.itunes.apple.com", "play-edge.itunes.apple.com", "tv.apple.com",
    "vod-ap-aoc.tv.apple.com", "vod-ak-aoc.tv.apple.com", "vod-fa-aoc.tv.apple.com",
    "hls-svod-aoc-ve.itunes.g.aaplimg.com", "apple.map.fastly.net",
)
private val transferStatuses = Outcome.entries.map { it.name.lowercase() }.toSet()
private val roundStatuses = RoundStatus.entries.map { it.name.lowercase() }.toSet() + "partial"
private val stopKinds = StopKind.entries.map { it.name.lowercase() }.toSet()
private val dnsCodes = setOf("NOERROR", "FORMERR", "SERVFAIL", "NXDOMAIN", "NOTIMP", "REFUSED", "YXDOMAIN",
    "YXRRSET", "NXRRSET", "NOTAUTH", "NOTZONE", "DSOTYPENI", "BADVERS", "BADSIG", "BADKEY",
    "BADTIME", "BADMODE", "BADNAME", "BADALG", "BADTRUNC", "BADCOOKIE")
private val dnsStatuses = DnsStatus.entries.map { it.name.lowercase() }.toSet() + dnsCodes.map(String::lowercase)
private val addressIssues = setOf("possible_fake_ip", "non_public_address", "unrelated_address_answer")
private val discoveryKinds = setOf("catalogue", "master_playlist", "media_playlist")
private val requestKinds = discoveryKinds + setOf("segment", "dns_udp", "dns_tcp", "dns_dot", "dns_doh", "dns_platform", DNS_BOOTSTRAP)
private val recordTypes = setOf("A", "AAAA")
private val protocols = setOf("udp", "tcp", "doh", "dot")
private val tlsVersions = setOf("TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3")
private val versionPattern = Regex("""\d+(?:\.\d+){1,3}(?:[-+][a-zA-Z0-9.-]{1,40})?""")
private val codecPattern = Regex("""[A-Za-z0-9.,/_ -]{1,256}""")
private val localHostname = Regex("""(?i)(?:[a-z0-9_-]+\.)+(?:local|lan|home|localhost|localdomain|internal|home\.arpa)\.?""")
private val dnsCodePattern = Regex("""RESERVED(?:[0-9]{1,5})""", RegexOption.IGNORE_CASE)
private val cacheWord = Regex("""(?i)^(?:TCP_)?(HIT|MISS|BYPASS|DYNAMIC|EXPIRED|STALE|REVALIDATED|UPDATING|REFRESH_HIT|REFRESH_MISS)(?: from [A-Za-z0-9.-]+)?$""")
private val booleanFields = setOf("manual_source", "interrupted", "screen_only", "verify_hashes", "external_attribution",
    "only", "discontinuity", "tls_verified", "usable", "complete_segment", "provisional")

// Start every object empty. These projections describe only fields produced by the Android writer.
private class ReportRedaction(catalogues: Catalogues) {
    private val catalogueProfiles = catalogues.profiles
    private val resolverIds = catalogues.resolvers.map { it.id }.toSet() + CurrentNetworkDns.id
    private val profileIds = catalogueProfiles.map { it.id }.toSet() + CurrentNetworkDns.id
    private val endpoints = catalogueProfiles.mapNotNull { it.endpoint }.toSet()
    private val hosts = appleHosts + endpoints.map { it.removePrefix("https://").substringBefore('/') }
    private val groups = mutableMapOf<String, String>()
    private val aliases = mutableMapOf<String, String>()
    private val anomalousAddresses = mutableMapOf<String, String>()

    fun convert(source: JSONObject): JSONObject = source.scalars("manual_source interrupted dns_catalogue_revision").apply {
        put("report_type", "presto-redacted")
        put("schema_version", 1)
        put("source_schema_version", 3)
        put("platform", "android")
        field(source, "presto_version") { (it as? String)?.takeIf(versionPattern::matches) }
        time(source, "started_utc", "finished_utc")
        obj(source, "settings", ::settings)
        // The recorded plan order also determines the numbering of report-local groups.
        obj(source, "measurement_plan", ::plan)
        obj(source, "interruption") { interruption ->
            JSONObject().apply {
                choice(interruption, "kind", stopKinds)
                reason(interruption, "reason", stopKinds, "kind")
            }
        }
        obj(source, "network", ::network)
        choice(source, "upstream_path", setOf("unverified"))
        rows(source, "resolver_profiles", ::profile)
        rows(source, "discovery_http") { transfer(it).apply {
            scalarsFrom(it, "round")
            choice(it, "kind", discoveryKinds)
        } }
        array(source, "discovery_issues") { if (it is String) json("code" to "discovery_failed") else null }
        obj(source, "dns_summary", ::dnsSummary)
        rows(source, "rounds", ::round)
        obj(source, "budget", ::budget)
        obj(source, "rankings", ::families)
        obj(source, "group_rankings") { rankings ->
            JSONObject().apply {
                for (name in rankings.keys().asSequence().sorted()) {
                    field(rankings, name, group(name)) { families(it as JSONObject) }
                }
            }
        }
    }

    private fun settings(source: JSONObject) = source.scalars(
        "rounds segments max_bytes max_requests request_timeout_s dns_timeout_s max_segment_bytes " +
            "quick_range_bytes pace_s seed screen_only run_timeout_s",
    ).apply {
        choice(source, "mode", setOf("standard", "quick"))
        choice(source, "execution_policy", setOf("ordinary", "controlled"))
        choice(source, "order", CandidateOrder.entries.map { it.name.lowercase() }.toSet())
        array(source, "families", ::family)
        array(source, "record_types") { it.allowed(recordTypes) }
    }

    private fun plan(source: JSONObject) = settings(source).apply {
        scalarsFrom(source, "schema_version verify_hashes external_attribution")
        obj(source, "selection") { selection -> JSONObject().apply {
            mediaTokens(selection, "programme_id", "preview_id", "stable_variant_id")
            array(selection, "resolution") { it as? Number }
            array(selection, "sequences") { it as? Number }
            array(selection, "pathways") { mediaToken(it) }
            codec(selection, "codecs")
            choice(selection, "video_range", setOf("SDR", "PQ", "HLG"))
        } }
        rows(source, "groups") { row -> JSONObject().apply {
            field(row, "id") { group(it as String) }
            profiles(row, "profiles")
        } }
        profiles(source, "controls")
        obj(source, "steering") { it.scalars("reloads timeout_s max_wait_s only") }
    }

    private fun network(source: JSONObject) = JSONObject().apply {
        field(source, "connection_type") { it.allowed(setOf("Wi-Fi", "Ethernet")) }
        if (!has("connection_type")) {
            // Older reports embed the transport alongside an Android network handle.
            val route = source.optString("android_selected_network")
            val transport = route.removePrefix("selected_android_network · ").substringBefore(" · ")
            transport.allowed(setOf("Wi-Fi", "Ethernet"))?.let { put("connection_type", it) }
        }
        array(source, "configured_dns", ::dnsAddress)
    }

    private fun profile(source: JSONObject) = source.scalars("port").apply {
        choice(source, "id", profileIds)
        choice(source, "resolver", resolverIds)
        choice(source, "transport", protocols)
        field(source, "address", transform = ::dnsAddress)
        choice(source, "endpoint", endpoints)
        field(source, "endpoint_family", transform = ::family)
        choice(source, "bootstrap_strategy", setOf("static", "dynamic"))
        choice(source, "tls_hostname", hosts)
    }

    private fun route(source: JSONObject, dns: Boolean) = source.scalars("target_port peer_port").apply {
        choice(source, "status", setOf("physical_socket_verified", "unverified"))
        choice(source, "upstream", setOf("unverified"))
        val address = if (dns) ::dnsAddress else ::cdnAddress
        field(source, "target_ip", transform = address)
        field(source, "peer_ip", transform = address)
        field(source, "android_route") {
            when {
                it == "app_default_unverified" -> it
                it is String && (it == "selected_android_network" || it.startsWith("selected_android_network · ")) ->
                    "selected_android_network"
                else -> null
            }
        }
        field(source, "sni_hostname", transform = ::hostname)
        field(source, "http_host", transform = ::hostname)
    }

    private fun transfer(source: JSONObject) = source.scalars(
        "http_status tls_verified tcp_s tls_s ttfb_s total_s bytes_received expected_bytes " +
            "end_to_end_mbps payload_mbps headers_s first_body_s payload_mbps_after_headers",
    ).apply {
        field(source, "hostname", transform = ::hostname)
        obj(source, "route") { route(it, dns = false) }
        choice(source, "status", transferStatuses)
        choice(source, "tls_version", tlsVersions)
        time(source, "started_utc")
        reason(source, "detail", transferStatuses)
        source.optJSONObject("headers")?.let { headers ->
            val cache = cacheEvidence(headers)
            if (cache.length() > 0) put("cache", cache)
        }
    }

    private fun round(source: JSONObject) = source.scalars("number").apply {
        field(source, "group") { group(it as String) }
        choice(source, "status", roundStatuses)
        reason(source, "error", roundStatuses)
        array(source, "comparable_families", ::family)
        array(source, "budget_cut_families", ::family)
        obj(source, "asset", ::asset)
        rows(source, "selected_segments", ::segment)
        rows(source, "dns", ::lookup)
        rows(source, "samples", ::sample)
        rows(source, "admission", ::admission)
    }

    private fun asset(source: JSONObject) = JSONObject().apply {
        mediaTokens(source, "catalogue_id", "preview_id")
        for (key in listOf("programme", "preview")) field(source, key) {
            (it as? String)?.takeIf { title -> title.length in 1..128 && title.none(Char::isISOControl) &&
                !containsPrivateReportText(title) && !localHostname.matches(title) }
        }
        obj(source, "variant") { variant ->
            variant.scalars("average_bandwidth_bps peak_bandwidth_bps frame_rate").apply {
                field(variant, "hostname", transform = ::hostname)
                mediaTokens(variant, "pathway_id", "stable_variant_id")
                array(variant, "resolution") { it as? Number }
                codec(variant, "codecs", "supplemental_codecs")
                choice(variant, "video_range", setOf("SDR", "PQ", "HLG"))
                choice(variant, "selection", setOf("4K HEVC Dolby Vision", "4K HEVC", "4K", "Video"))
            }
        }
    }

    private fun segment(source: JSONObject) = source.scalars(
        "sequence duration_s start_s discontinuity_sequence discontinuity",
    ).apply {
        field(source, "hostname", transform = ::hostname)
        mediaTokens(source, "pathway_id")
        time(source, "program_date_time", format = DateTimeFormatter.ISO_DATE_TIME)
        range(source, "byterange")
        obj(source, "initialisation") { initialisation -> JSONObject().apply {
            field(initialisation, "hostname", transform = ::hostname)
            range(initialisation, "byterange")
        } }
    }

    private fun lookup(source: JSONObject) = source.scalars("elapsed_ms").apply {
        obj(source, "profile", ::profile)
        field(source, "name", transform = ::hostname)
        choice(source, "record_type", recordTypes)
        field(source, "status") { dnsStatus(it) }
        array(source, "addresses", ::cdnAddress)
        reason(source, "detail", dnsStatuses)
        obj(source, "bootstrap") { value ->
            val outcomes = dnsStatuses + "cache_hit"
            value.scalars("duration_ms request_attempts").apply {
                choice(value, "hostname", hosts)
                choice(value, "outcome", outcomes)
                time(value, "started_utc")
                field(value, "selected_address") { address ->
                    dnsAddress(address)?.takeIf { parseAddress(it)?.let(::addressIssue) == null }
                }
                reason(value, "detail", outcomes, "outcome")
            }
        }
        rows(source, "attempts", ::dnsAttempt)
    }

    private fun dnsAttempt(source: JSONObject) = source.scalars("elapsed_ms tls_verified http_status bytes_received").apply {
        field(source, "name", transform = ::hostname)
        choice(source, "transport", protocols)
        choice(source, "record_type", recordTypes)
        field(source, "status") { dnsStatus(it) }
        field(source, "rcode") { it.allowed(dnsCodes) ?: (it as? String)?.takeIf(dnsCodePattern::matches) }
        choice(source, "tls_version", tlsVersions)
        choice(source, "fallback_reason", setOf("timeout", "truncated", "network_error"))
        time(source, "started_utc")
        reason(source, "detail", dnsStatuses)
        obj(source, "route") { route(it, dns = true) }
        array(source, "issues") { it.allowed(addressIssues) }
        rows(source, "records") { record -> record.scalars("ttl").apply {
            field(record, "name", transform = ::hostname)
            choice(record, "type", recordTypes + "CNAME")
            choice(record, "issue", addressIssues)
            field(record, "value") {
                when (record.optString("type")) {
                    "CNAME" -> hostname(it)
                    "A", "AAAA" -> cdnAddress(it)
                    else -> null
                }
            }
        } }
    }

    private fun sample(source: JSONObject) = transfer(source).apply {
        scalarsFrom(source, "usable")
        field(source, "family", transform = ::family)
        field(source, "address", transform = ::cdnAddress)
        profiles(source, "profiles")
        range(source, "requested_range")
        rows(source, "segments") { segment ->
            segment.scalars("sequence duration_s complete_segment download_to_duration").apply {
                mediaTokens(segment, "pathway_id")
            }
        }
    }

    private fun admission(source: JSONObject) = source.scalars(
        "required_bytes required_requests available_bytes available_requests",
    ).apply {
        val statuses = roundStatuses + "interrupted_budget"
        field(source, "family", transform = ::family)
        choice(source, "status", statuses)
        reason(source, "detail", statuses)
        rows(source, "jobs") { job -> JSONObject().apply {
            field(job, "hostname", transform = ::hostname)
            field(job, "edge_ip", transform = ::cdnAddress)
            profiles(job, "profiles")
            range(job, "range")
            rows(job, "video") { it.scalars("sequence").apply { mediaTokens(it, "pathway_id") } }
        } }
    }

    private fun dnsSummary(source: JSONObject) = JSONObject().apply {
        rows(source, "shared_nodes") { node -> dnsSummaryIdentity(node).apply {
            scalarsFrom(node, "round")
            field(node, "edge_ip", transform = ::cdnAddress)
            profiles(node, "profiles")
        } }
        rows(source, "address_set_changes") { change -> dnsSummaryIdentity(change).apply {
            profiles(change, "profile")
            rows(change, "answer_sets") { answers -> JSONObject().apply {
                array(answers, "addresses", ::cdnAddress)
                array(answers, "rounds") { it as? Number }
            } }
        } }
    }

    private fun dnsSummaryIdentity(source: JSONObject) = JSONObject().apply {
        field(source, "group") { group(it as String) }
        field(source, "hostname", transform = ::hostname)
        choice(source, "record_type", recordTypes)
    }

    private fun budget(source: JSONObject) = source.scalars("max_bytes max_requests bytes_received").apply {
        obj(source, "requests") { it.counters(requestKinds) }
        obj(source, "shared") {
            it.scalars("schema_version max_bytes max_requests requests_used confirmed_bytes " +
                "uncertain_reserved_bytes remaining_bytes remaining_requests")
        }
    }

    private fun families(source: JSONObject) = JSONObject().apply {
        rows(source, "4", ::ranking)
        rows(source, "6", ::ranking)
    }

    private fun ranking(source: JSONObject) = source.scalars(
        "rank comparison_rounds successful_rounds attempted completed success_rate transfer_success_rate " +
            "real_time_delivery_success_rate attempted_real_time_delivery_success_rate on_time_segments " +
            "attempted_segment_slots complete_segments provisional",
    ).apply {
        profiles(source, "profile")
        for (key in listOf("end_to_end_mbps", "payload_mbps", "download_to_duration", "round_median_delivery_ratio", "dns_ms")) {
            obj(source, key, ::distribution)
        }
        obj(source, "dns_diagnostics") { dns ->
            dns.scalars("lookups tested_lookups resolved_lookups resolution_rate").apply {
                for (key in listOf("lookup_outcomes", "attempt_outcomes", "tcp_fallback_outcomes")) {
                    obj(dns, key) { it.counters(it.keys().asSequence().filter { name -> dnsStatus(name) != null }.toSet()) }
                }
                obj(dns, "issues") { it.counters(addressIssues) }
                obj(dns, "latency_ms", ::distribution)
            }
        }
        rows(source, "cdn_nodes", ::node)
        rows(source, "best_observed_nodes", ::node)
    }

    private fun node(source: JSONObject) = source.scalars(
        "observed_rounds eligible_rounds attempted completed transfer_success_rate real_time_delivery_success_rate",
    ).apply {
        field(source, "hostname", transform = ::hostname)
        field(source, "address", transform = ::cdnAddress)
        obj(source, "download_to_duration", ::distribution)
        obj(source, "end_to_end_mbps", ::distribution)
    }

    private fun distribution(source: JSONObject) = source.scalars("count mean median p10 cv")

    private fun JSONObject.profiles(source: JSONObject, key: String) {
        if (key == "profile") choice(source, key, profileIds)
        else array(source, key) { it.allowed(profileIds) }
    }

    private fun group(name: String) = if (name == DEFAULT_GROUP) name else
        groups.getOrPut(name) { "group-${groups.size + 1}" }

    private fun hostname(value: Any): String? {
        val name = value as? String ?: return null
        val canonical = name.trimEnd('.').lowercase()
        return if (canonical in hosts) name else aliases.getOrPut(canonical) { "hostname-${aliases.size + 1}" }
    }

    private fun cdnAddress(value: Any): Any? {
        val text = value as? String ?: return null
        val address = parseAddress(text.substringBefore('%'))
        val kind = if (address == null) "invalid_address" else addressIssue(address)
        if (kind == null) return text.substringBefore('%')
        val id = anomalousAddresses.getOrPut(address?.hostAddress ?: text) { "address-${anomalousAddresses.size + 1}" }
        return json("kind" to kind, "id" to id, "family" to address?.family)
    }
}

private fun dnsAddress(value: Any): String? = (value as? String)?.substringBefore('%')?.takeIf { parseAddress(it) != null }
private fun family(value: Any): Any? = value.takeIf { it == 4 || it == 6 }
private fun dnsStatus(value: Any) = value.allowed(dnsStatuses) ?: (value as? String)?.takeIf(dnsCodePattern::matches)
private fun Any.allowed(values: Set<String>) = (this as? String)?.takeIf { it in values }
private fun mediaToken(value: Any) = stableId(value as? String)?.takeIf { parseIpv4(it) == null && !localHostname.matches(it) }

private fun cacheEvidence(headers: JSONObject) = JSONObject().apply {
    (headers.opt("age") as? String)?.toLongOrNull()?.takeIf { it >= 0 }?.let { put("age_s", it) }
    val hits = (headers.opt("x-cache-hits") as? String)?.split(',')?.map { it.trim().toLongOrNull() }
    if (!hits.isNullOrEmpty() && hits.all { it != null && it >= 0 }) put("hits", JSONArray(hits))
    for (key in listOf("x-cache", "cf-cache-status")) {
        val values = (headers.opt(key) as? String)?.split(',')?.mapNotNull {
            cacheWord.matchEntire(it.trim())?.groupValues?.get(1)?.lowercase()
        }.orEmpty()
        if (values.isNotEmpty()) put(key.replace('-', '_'), JSONArray(values))
    }
}

private fun JSONObject.reason(source: JSONObject, key: String, statuses: Set<String>, statusKey: String = "status") {
    field(source, key) {
        val code = when (it) {
            "Cancelled by the user." -> "cancelled"
            "Benchmark cancelled when the app left the foreground." -> "foreground"
            "The benchmark time limit expired." -> "deadline"
            else -> source.opt(statusKey)?.allowed(statuses) ?: "unspecified"
        }
        json("code" to code)
    }
}

private fun JSONObject.time(
    source: JSONObject, vararg keys: String, format: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME,
) {
    for (key in keys) field(source, key) {
        val text = it as? String
        try {
            text?.takeUnless { '[' in it }?.also { value -> format.parse(value) }
        } catch (_: DateTimeParseException) { null }
    }
}

private fun JSONObject.mediaTokens(source: JSONObject, vararg keys: String) {
    for (key in keys) field(source, key, transform = ::mediaToken)
}

private fun JSONObject.codec(source: JSONObject, vararg keys: String) {
    for (key in keys) field(source, key) {
        (it as? String)?.takeIf { codecs ->
            codecPattern.matches(codecs) && codecs.split(',').none { localHostname.matches(it.trim()) }
        }
    }
}

private fun JSONObject.choice(source: JSONObject, key: String, choices: Set<String>) =
    field(source, key) { it.allowed(choices) }

private fun JSONObject.range(source: JSONObject, key: String) = obj(source, key) { it.scalars("start length") }
private fun JSONObject.counters(keys: Set<String>) = JSONObject().apply {
    for (key in keys) field(this@counters, key) { it as? Number }
}
private fun JSONObject.scalars(keys: String) = JSONObject().apply { scalarsFrom(this@scalars, keys) }
private fun JSONObject.scalarsFrom(source: JSONObject, keys: String) {
    for (key in keys.split(' ')) field(source, key) { if (key in booleanFields) it as? Boolean else it as? Number }
}
private fun JSONObject.obj(source: JSONObject, key: String, project: (JSONObject) -> JSONObject) =
    field(source, key) { project(it as JSONObject) }

private fun JSONObject.rows(source: JSONObject, key: String, project: (JSONObject) -> JSONObject) =
    array(source, key) { project(it as JSONObject) }

private fun JSONObject.array(source: JSONObject, key: String, project: (Any) -> Any?) =
    field(source, key) {
        val entries = it as JSONArray
        JSONArray(List(entries.length()) { index ->
            val value = entries.get(index)
            if (value == JSONObject.NULL) value else project(value) ?: JSONObject.NULL
        })
    }

private fun JSONObject.field(source: JSONObject, key: String, output: String = key, transform: (Any) -> Any?) {
    val value = source.opt(key) ?: return
    put(output, if (value == JSONObject.NULL) value else transform(value) ?: JSONObject.NULL)
}
