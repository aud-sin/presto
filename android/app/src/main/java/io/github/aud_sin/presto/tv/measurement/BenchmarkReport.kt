package io.github.aud_sin.presto.tv.measurement

import org.json.JSONArray
import org.json.JSONObject

internal fun BenchmarkResult.report(appVersion: String, configuredDns: List<String>? = null): JSONObject {
    val profilesById = profiles.associateBy { it.id }
    val groups = groupRankings.mapValues { (_, families) ->
        JSONObject(families.mapKeys { it.key.toString() }.mapValues { (_, rows) -> JSONArray(rows.map { it.record() }) })
    }
    val groupedRounds = rounds.groupBy { it.number to it.group }.values
    val budgetRecord = json("max_bytes" to budget.maxBytes, "max_requests" to budget.maxRequests,
        "bytes_received" to budget.bytesReceived, "requests" to JSONObject(budget.attempts))
    budget.shared?.let { budgetRecord.put("shared", it.record()) }
    return json(
        "schema_version" to 3, "presto_version" to appVersion, "platform" to "android",
        "started_utc" to startedUtc.toString(), "finished_utc" to finishedUtc.toString(),
        "settings" to settings.record(), "measurement_plan" to plan?.record(), "manual_source" to false,
        "interrupted" to (stopped != null),
        "interruption" to stopped?.let { json("kind" to it.kind.name.lowercase(), "reason" to it.reason) },
        "interface" to null, "network" to json("android_selected_network" to measurementRoute).apply {
            configuredDns?.let { put("configured_dns", JSONArray(it)) }
        },
        "upstream_path" to upstreamPath, "resolver_profiles" to profiles.map { it.record().put("id", it.id) },
        "discovery_http" to discovery.map {
            it.transfer.record().put("round", it.round).put("kind", it.kind)
        },
        "discovery_dns" to emptyList<JSONObject>(), "discovery_issues" to rounds.filter {
            it.status == RoundStatus.DISCOVERY_FAILED
        }.mapNotNull { it.error },
        "unbound_dns_control" to null, "dns_summary" to dnsSummary(groupedRounds.map { it.first() }),
        "rounds" to groupedRounds.map { roundRecord(it, profilesById, settings, measurementRoute) },
        "budget" to budgetRecord,
        "rankings" to (groups.values.singleOrNull() ?: json()),
        "group_rankings" to JSONObject(groups), "pathway_rankings" to json(),
    ).apply { catalogueRevision?.let { put("dns_catalogue_revision", it) } }
}

private fun BenchmarkSettings.record() = json(
    "mode" to mode.name.lowercase(), "execution_policy" to execution.id, "rounds" to rounds, "segments" to segments,
    "max_bytes" to controlled?.maxBytes, "max_requests" to controlled?.maxRequests, "request_timeout_s" to httpsTimeoutMs / 1000.0,
    "dns_timeout_s" to dnsTimeoutMs / 1000.0, "max_segment_bytes" to objectCap,
    "quick_range_bytes" to quickRange.takeIf { mode == BenchmarkMode.QUICK }, "pace_s" to paceMs / 1000.0,
    "families" to families, "record_types" to recordTypes.map { it.name }, "seed" to seed, "screen_only" to false,
    "run_timeout_s" to controlled?.let { it.runTimeoutMs / 1000.0 }, "order" to order.name.lowercase(),
)

private fun roundRecord(
    rows: List<RoundResult>, profiles: Map<String, DnsSelection>, settings: BenchmarkSettings, measurementRoute: String,
): JSONObject {
    val round = rows.first()
    val families = settings.families
    val pathway = round.asset?.rendition?.pathway
    val cut = if (round.asset == null && round.status == RoundStatus.DEFERRED_BUDGET) families else families.filter { family ->
        rows.any { it.family == family && it.status == RoundStatus.DEFERRED_BUDGET } ||
            round.dns.any { it.forRecordType(DnsRecordType.entries.single { it.family == family })
                ?.status == DnsStatus.BUDGET_LIMITED }
    }
    val status = rows.map { it.status }.distinct().singleOrNull()?.name?.lowercase() ?: "partial"
    return json(
        "number" to round.number, "group" to round.group, "status" to status,
        "asset" to round.asset?.record(), "selected_segments" to round.segments.map { it.record() },
        "dns" to round.dns.map { it.record(profiles.getValue(it.profile), measurementRoute) },
        "samples" to rows.flatMap { row -> row.samples.map { it.record(row.family, pathway) } },
        "comparable_families" to rows.filter { it.comparable }.map { it.family },
        "budget_cut_families" to cut,
        "error" to rows.mapNotNull { it.error }.distinct().joinToString(" ").ifEmpty { null },
        "admission" to rows.mapNotNull { it.admissionRecord(pathway, settings.execution == ExecutionPolicy.Ordinary) },
        "equivalence" to json(),
    )
}

private fun RoundResult.admissionRecord(pathway: String?, ordinary: Boolean): JSONObject? {
    val admitted = admission
    if (admitted == null && status != RoundStatus.INTERFACE_UNAVAILABLE &&
        !(segments.isNotEmpty() && (ordinary || status == RoundStatus.INTERRUPTED))) return null
    val admissionStatus = when {
        status == RoundStatus.INTERFACE_UNAVAILABLE -> "interface_unavailable"
        status == RoundStatus.INTERRUPTED -> "interrupted"
        ordinary && status == RoundStatus.NO_ELIGIBLE_ENDPOINTS -> "no_eligible_endpoints"
        admitted?.admitted == false -> "deferred_budget"
        status == RoundStatus.DEFERRED_BUDGET -> "interrupted_budget"
        else -> "finished"
    }
    return json(
        "family" to family, "status" to admissionStatus, "detail" to error,
        "required_bytes" to admitted?.requiredBytes, "required_requests" to admitted?.requiredRequests,
        "available_bytes" to allowance?.bytes, "available_requests" to allowance?.requests,
        "jobs" to jobs.map {
            json("hostname" to it.hostname, "edge_ip" to it.address, "profiles" to it.profiles,
                "range" to it.span?.record(), "video" to it.sequences.map { sequence ->
                    json("pathway_id" to pathway, "sequence" to sequence)
                }, "initialisation" to emptyList<JSONObject>())
        },
    )
}

private fun AssetIdentity.record() = json(
    "programme" to programme.title, "catalogue_id" to programme.id,
    "preview" to previewTitle.takeUnless(::containsPrivateReportText),
    "preview_id" to previewId, "variant" to rendition.record(), "content_steering" to null,
    "steering_observation" to null, "pathways" to null, "variant_count" to null,
    "paired_variants" to emptyList<JSONObject>(),
)

private fun RenditionIdentity.record() = json(
    "hostname" to hostname, "pathway_id" to pathway, "stable_variant_id" to stableVariant,
    "resolution" to listOf(width, height), "codecs" to codecs, "supplemental_codecs" to supplementalCodecs,
    "video_range" to videoRange, "average_bandwidth_bps" to averageBandwidth, "peak_bandwidth_bps" to peakBandwidth,
    "frame_rate" to frameRate, "selection" to selection,
)

private fun SegmentIdentity.record() = json(
    "hostname" to resource.hostname, "pathway_id" to pathway, "sequence" to sequence, "duration_s" to durationSeconds,
    "start_s" to startSeconds, "discontinuity_sequence" to discontinuitySequence, "discontinuity" to discontinuity,
    "program_date_time" to programmeDateTime, "byterange" to resource.span?.record(),
    "initialisation" to initialisation?.let { json("hostname" to it.hostname, "byterange" to it.span?.record()) },
)

private fun ByteSpan.record() = json("start" to start, "length" to length)

private fun DnsSelection.record() = when (this) {
    is ResolverProfile -> json("resolver" to resolver, "transport" to protocol.name.lowercase(),
        "address" to address?.hostAddress, "endpoint" to endpoint, "endpoint_family" to family,
        "port" to protocol.port, "bootstrap_strategy" to bootstrapStrategy, "tls_hostname" to tlsHostname)
    CurrentNetworkDns -> json("resolver" to id, "transport" to null, "address" to null, "endpoint" to null)
}

private fun DnsLookup.record(selection: DnsSelection, measurementRoute: String): JSONObject {
    val attemptRecords = when (selection) {
        is ResolverProfile -> attempts.map {
            it.record((bootstrap?.address ?: selection.address)?.hostAddress, requireNotNull(recordType))
        }
        CurrentNetworkDns -> {
            val evidence = checkNotNull(platform)
            val result = evidence.result
            val elapsed = elapsedMs.takeIf { result.startedUtc != null }
            listOf(
                json("transport" to null, "name" to host, "record_type" to recordType?.name,
                    "route" to SocketEvidence(measurementRoute).record(null, null),
                    "status" to reportStatus, "detail" to result.detail, "elapsed_ms" to elapsed,
                    "rcode" to result.rcode, "records" to emptyList<JSONObject>(), "issues" to evidence.issues,
                    "tls_verified" to null, "tls_version" to null, "http_status" to null, "bytes_received" to 0,
                    "started_utc" to result.startedUtc?.toString(), "fallback_reason" to null),
            )
        }
    }
    return json("profile" to selection.record().put("id", selection.id), "name" to host, "record_type" to recordType?.name,
        "status" to reportStatus, "addresses" to addresses, "attempts" to attemptRecords,
        "elapsed_ms" to targetElapsedMs).apply {
        bootstrap?.let { put("bootstrap", it.record()) }
        detail?.let { put("detail", it) }
    }
}

private fun BootstrapEvidence.record() = json(
    "hostname" to hostname, "outcome" to if (cacheHit) "cache_hit" else status.name.lowercase(),
    "duration_ms" to durationMs, "selected_address" to address?.hostAddress, "started_utc" to startedUtc?.toString(),
    "request_attempts" to if (startedUtc == null) 0 else 1, "detail" to detail,
)

private fun DnsAttempt.record(target: String?, recordType: DnsRecordType) = json(
    "transport" to protocol.name.lowercase(), "name" to host, "record_type" to recordType.name,
    "route" to SocketEvidence("selected_android_network", local, peer, sni, httpHost, tlsVersion, verifiedBinding)
        .record(target, protocol.port),
    "status" to reportStatus, "detail" to detail, "elapsed_ms" to elapsedMs, "rcode" to rcode,
    "records" to records.map {
        json("name" to it.name, "type" to it.type, "value" to it.value, "ttl" to it.ttl, "issue" to it.issue)
    }, "issues" to issues, "tls_verified" to tlsVerified, "tls_version" to tlsVersion,
    "http_status" to httpStatus, "bytes_received" to bytes, "started_utc" to startedUtc?.toString(),
    "fallback_reason" to fallbackCause?.name?.lowercase(),
)

private fun dnsSummary(rounds: List<RoundResult>): JSONObject {
    val shared = rounds.flatMap { round ->
        val owners = sortedMapOf<Triple<String, DnsRecordType, String>, MutableSet<String>>(
            compareBy({ it.first }, { it.second }, { it.third }))
        for (lookup in round.dnsByType()) {
            for (address in lookup.addresses) {
                owners.getOrPut(Triple(lookup.host, requireNotNull(lookup.recordType), address)) { sortedSetOf() } += lookup.profile
            }
        }
        owners.filterValues { it.size > 1 }.map { (node, profiles) ->
            json("round" to round.number, "group" to round.group, "hostname" to node.first, "record_type" to node.second.name,
                "edge_ip" to node.third, "profiles" to profiles.toList())
        }
    }
    val series = rounds.flatMap { round ->
        round.dnsByType().filter { it.status == DnsStatus.RESOLVED }.map { round to it }
    }.groupBy { (round, lookup) -> (round.group to lookup.host) to (lookup.recordType to lookup.profile) }
    val changes = series.mapNotNull { (key, observations) ->
        val answers = observations.groupBy({ it.second.addresses.sorted() }, { it.first.number })
        if (answers.size < 2) null else json(
            "group" to key.first.first, "hostname" to key.first.second,
            "record_type" to requireNotNull(key.second.first).name, "profile" to key.second.second,
            "answer_sets" to answers.map { (addresses, numbers) -> json("addresses" to addresses, "rounds" to numbers) },
        )
    }
    return json("shared_nodes" to shared, "address_set_changes" to changes)
}

private fun RoundResult.dnsByType() = dns.flatMap { lookup ->
    lookup.platform?.recordTypes?.mapNotNull(lookup::forRecordType) ?: listOf(lookup)
}

private fun SocketEvidence.record(target: String?, port: Int?) = json(
    "status" to if (verifiedBinding) "physical_socket_verified" else "unverified",
    "upstream" to "unverified", "requested_interface" to null, "verified_interface" to null,
    "source_ip" to local?.substringBeforeLast(':')?.removeSurrounding("[", "]"),
    "source_port" to local?.substringAfterLast(':', "")?.toIntOrNull(),
    "target_ip" to target, "target_port" to port, "peer_ip" to peer?.substringBeforeLast(':')?.removeSurrounding("[", "]"),
    "peer_port" to peer?.substringAfterLast(':', "")?.toIntOrNull(), "android_route" to route,
    "sni_hostname" to sni, "http_host" to httpHost,
)

private fun Transfer.record(target: String? = null) = json(
    "hostname" to hostname, "route" to route.record(target, 443),
    "status" to outcome.name.lowercase(), "detail" to detail,
    "http_status" to status, "tls_verified" to tlsVerified, "tls_version" to route.tlsVersion,
    "tcp_s" to tcpSeconds, "tls_s" to tlsSeconds, "ttfb_s" to firstResponseByteSeconds, "total_s" to totalSeconds,
    "bytes_received" to bytes, "expected_bytes" to expectedBytes, "headers" to JSONObject(headers.mapValues { (_, value) ->
        if (containsPrivateReportText(value)) "[redacted]" else value
    }),
    "started_utc" to startedUtc?.toString(), "sha256" to null,
    "end_to_end_mbps" to e2eMbps, "payload_mbps" to payloadMbps,
    "headers_s" to headersSeconds, "first_body_s" to firstBodySeconds,
    "payload_mbps_after_headers" to payloadMbpsAfterHeaders,
)

private fun Sample.record(family: Int, pathway: String?) = transfer.record(job.address)
    .put("address", job.address).put("family", family).put("profiles", JSONArray(job.profiles))
    .put("requested_range", job.span?.record() ?: JSONObject.NULL)
    .put("segments", JSONArray(segments.map {
        json("sequence" to it.sequence, "duration_s" to it.durationSeconds, "pathway_id" to pathway,
            "complete_segment" to it.complete, "download_to_duration" to it.downloadToDuration)
    }))
    .put("usable", transfer.usable).put("initialisation_for", JSONArray()).put("attribution", JSONArray())

private fun Distribution.record() = json("count" to count, "mean" to mean, "median" to median, "p10" to p10, "cv" to cv)

private fun DnsDiagnostics.record() = json(
    "lookups" to lookups, "tested_lookups" to testedLookups, "resolved_lookups" to resolvedLookups,
    "resolution_rate" to resolutionRate, "lookup_outcomes" to JSONObject(lookupOutcomes),
    "attempt_outcomes" to JSONObject(attemptOutcomes), "issues" to JSONObject(issues),
    "tcp_fallback_outcomes" to JSONObject(tcpFallbackOutcomes), "latency_ms" to latencyMs.record(),
)

private fun NodeStatistics.record() = json(
    "hostname" to hostname, "address" to address, "observed_rounds" to observedRounds, "eligible_rounds" to eligibleRounds,
    "attempted" to attempted, "completed" to completed, "transfer_success_rate" to transferSuccessRate,
    "real_time_delivery_success_rate" to onTimeRate, "download_to_duration" to deliveryRatio.record(),
    "end_to_end_mbps" to endToEndMbps.record(),
)

private fun ResolverStatistics.record() = json(
    "profile" to profile, "rank" to rank, "comparison_rounds" to comparisonRounds, "successful_rounds" to successfulRounds,
    "attempted" to attempted, "completed" to completed, "success_rate" to successRate,
    "transfer_success_rate" to transferSuccessRate, "real_time_delivery_success_rate" to onTimeRate,
    "attempted_real_time_delivery_success_rate" to attemptedOnTimeRate, "on_time_segments" to onTimeSegments,
    "attempted_segment_slots" to attemptedSegmentSlots, "complete_segments" to completeSegments,
    "end_to_end_mbps" to endToEndMbps.record(), "payload_mbps" to payloadMbps.record(),
    "download_to_duration" to deliveryRatio.record(), "round_median_delivery_ratio" to roundMedianDeliveryRatio.record(),
    "dns_ms" to dns.latencyMs.record(), "dns_diagnostics" to dns.record(), "cdn_nodes" to nodes.map { it.record() },
    "best_observed_nodes" to bestNodes.map { it.record() }, "provisional" to provisional,
)

internal fun json(vararg fields: Pair<String, Any?>) = JSONObject().apply {
    for ((key, value) in fields) put(key, when (value) {
        null -> JSONObject.NULL
        is List<*> -> JSONArray(value)
        else -> value
    })
}
