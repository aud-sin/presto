package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.clash.ClashConfig
import io.github.aud_sin.presto.tv.clash.ClashHandoff
import io.github.aud_sin.presto.tv.clash.exportToClash
import io.github.aud_sin.presto.tv.TvResultPanel
import io.github.aud_sin.presto.tv.measurement.BenchmarkMode
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.RoundResult
import io.github.aud_sin.presto.tv.measurement.RoundStatus
import io.github.aud_sin.presto.tv.measurement.entries
import io.github.aud_sin.presto.tv.measurement.long
import io.github.aud_sin.presto.tv.measurement.optionalString
import org.json.JSONObject

@Composable
internal fun ColumnScope.BenchmarkDetails(
    result: ResultPresentation,
    details: ServiceDetails,
    technical: () -> Unit,
) {
    val (comparison, row) = details
    val profile = result.profile(row.profile)
    val quick = comparison.mode == BenchmarkMode.QUICK
    val standard = comparison.mode == BenchmarkMode.STANDARD
    val numbers = benchmarkNumbers()
    val unknown = stringResource(R.string.bench_unknown)
    val technicalFocus = remember { FocusRequester() }
    val clashServiceName = serviceLabel(profile, row.profile)
    val clashConfig = remember(profile, clashServiceName) { ClashConfig.from(profile, clashServiceName) }
    val context = LocalContext.current
    var confirmClash by remember(details) { mutableStateOf(false) }
    var clashMessage by remember(details) { mutableStateOf<Int?>(null) }
    val samples = remember(details) { comparison.rounds.flatMap { it.samples }.filter { row.profile in it.job.profiles } }
    val assets = remember(details) { comparison.rounds.mapNotNull { it.asset }.distinct() }
    val savedAssets = remember(details) { comparison.savedRounds.mapNotNull { it.asset } }
    val bytes = remember(details) {
        if (result.saved == null) samples.sumOf { it.transfer.bytes }
        else comparison.savedRounds.takeIf { it.isNotEmpty() }?.flatMap { it.samples(comparison.family, row.profile) }
            ?.map { it.long("bytes_received") }?.takeIf { counts -> counts.all { it != null } }
            ?.filterNotNull()?.sum()
    }

    if (confirmClash && clashConfig != null) {
        BenchmarkConfirm(R.string.clash_export, R.string.clash_confirmation, R.string.clash_open,
            dismiss = { confirmClash = false }, onConfirm = {
                confirmClash = false
                clashMessage = when (exportToClash(context, clashConfig)) {
                    ClashHandoff.OPENED -> R.string.clash_opened
                    ClashHandoff.NOT_INSTALLED -> R.string.clash_not_installed
                    ClashHandoff.ACCESS_FAILED -> R.string.clash_access_failed
                    ClashHandoff.INVALID -> R.string.clash_invalid
                }
            }, messageArgument = clashConfig.nameserver, preferHorizontalActions = true)
    }
    SmallResultNote(stringResource(R.string.bench_results_breadcrumb))
    DetailPanes(
        Modifier.weight(1f),
        first = { modifier ->
            TvResultPanel(modifier, details, flat = true) {
                Text(serviceLabel(profile, row.profile), Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineLarge)
                BenchmarkNote(resultContext(comparison, row.rank != null && row.provisional))
                if (row.rank == null) BenchmarkNote(stringResource(R.string.bench_unranked))
                Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                    if (quick) {
                        MetricPair(stringResource(R.string.bench_range_completion), resultRate(row.successRate),
                            stringResource(R.string.bench_quick_goodput), resultSpeed(row))
                    } else if (standard) {
                        MetricPair(stringResource(R.string.bench_on_time), resultRate(row.onTimeRate),
                            stringResource(R.string.bench_success), resultRate(row.successRate))
                        MetricPair(stringResource(R.string.bench_median_speed), resultSpeed(row),
                            stringResource(R.string.bench_ratio),
                            row.roundMedianDeliveryRatio.median?.let { stringResource(R.string.bench_ratio_value, numbers.number(it)) }
                                ?: unknown)
                    } else DetailFact(R.string.bench_median_speed, resultSpeed(row))
                }
                if (standard) SmallResultNote(stringResource(R.string.bench_speed_meaning))
                comparison.difference(row)?.takeIf { quick || standard }?.let { difference ->
                    val parts = listOfNotNull(
                        difference.onTimePoints?.let { stringResource(R.string.bench_delta_on_time, numbers.signed(it)) },
                        difference.successPoints?.let {
                            stringResource(if (quick) R.string.bench_delta_range else R.string.bench_delta_success, numbers.signed(it))
                        },
                        difference.mbps?.let { stringResource(R.string.bench_delta_speed, numbers.signed(it)) },
                    )
                    SmallResultNote(stringResource(R.string.bench_delta, parts.joinToString(" · ")))
                }
                SmallResultNote(stringResource(R.string.bench_measurement_only))
            }
        },
        second = { modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                BenchmarkHeading(stringResource(R.string.bench_measurement_details))
                TvResultPanel(Modifier.weight(1f).focusProperties { down = technicalFocus }, details, flat = true) {
                    DetailFact(R.string.bench_dns_time,
                        row.dns.latencyMs.median?.let { stringResource(R.string.bench_ms, numbers.number(it)) } ?: unknown)
                    DetailFact(if (quick) R.string.bench_verified_ranges else R.string.bench_verified_transfers,
                        stringResource(R.string.bench_count_pair, numbers.number(row.completed), numbers.number(row.attempted)))
                    DetailFact(R.string.bench_successful_rounds,
                        stringResource(R.string.bench_count_pair, numbers.number(row.successfulRounds), numbers.number(row.comparisonRounds)))
                    DetailFact(R.string.bench_nodes, numbers.number(row.nodes.size))
                    DetailFact(R.string.bench_downloaded_data, bytes?.let(numbers::bytes) ?: unknown)
                    DetailFact(R.string.bench_material, result.materialTitles(programmeUsesChinese(), comparison)
                        .joinToString(" · ").ifEmpty { unknown })
                    val qualities = assets.map { it.rendition }.distinct().map { rendition ->
                        val resolution = if (rendition.width > 0 && rendition.height > 0) {
                            stringResource(R.string.bench_resolution, rendition.width, rendition.height)
                        } else null
                        listOfNotNull(
                            resolution, rendition.videoRange, rendition.codecs, rendition.supplementalCodecs,
                        ).distinct().joinToString(" · ").ifEmpty { unknown }
                    } + savedAssets.mapNotNull { it.optJSONObject("variant") }.map { variant ->
                        val size = variant.optJSONArray("resolution")?.entries()
                        val resolution = if (size?.size == 2 && size.all { it is Int && it > 0 }) {
                            stringResource(R.string.bench_resolution, size[0], size[1])
                        } else null
                        listOfNotNull(resolution, variant.optionalString("video_range"), variant.optionalString("codecs"),
                            variant.optionalString("supplemental_codecs")).distinct().joinToString(" · ")
                    }
                    DetailFact(R.string.bench_quality, qualities.filter(String::isNotEmpty).distinct().joinToString("\n").ifEmpty { unknown })
                    if (profile != CurrentNetworkDns) DetailFact(R.string.bench_dns_profile, profileSuffixLabel(profile, row.profile))
                    if (clashConfig == null) SmallResultNote(stringResource(when {
                        profile == CurrentNetworkDns -> R.string.clash_current_dns
                        profile is ResolverProfile &&
                            profile.protocol in setOf(DnsProtocol.DOH, DnsProtocol.DOT) -> R.string.clash_encrypted
                        else -> R.string.clash_invalid
                    }))
                    clashMessage?.let { SmallResultNote(stringResource(it)) }
                }
                PrestoSettingsRow(stringResource(R.string.bench_technical), null, R.string.bench_technical,
                    Modifier.focusRequester(technicalFocus), minHeight = 46.dp, onClick = technical)
                if (clashConfig != null) BenchmarkAction(stringResource(R.string.clash_export),
                    { confirmClash = true }, Modifier.fillMaxWidth(), focusId = R.string.clash_export, minHeight = 46.dp)
            }
        },
    )
}

@Composable
internal fun ColumnScope.BenchmarkTechnical(result: ResultPresentation, details: ServiceDetails, back: () -> Unit) {
    val (comparison, row) = details
    val profile = result.profile(row.profile)
    val savedProfile = result.saved?.profiles?.firstOrNull { it.id == row.profile }
    val lookups = remember(details) { comparison.rounds.flatMap { it.dns }.filter { it.profile == row.profile } }
    val protocols = remember(details, savedProfile) {
        val live = lookups.flatMap { it.attempts }.filter { it.startedUtc != null }.map { it.protocol }
        val saved = comparison.savedRounds.flatMap { it.lookups(savedProfile) }.flatMap {
            it.optJSONArray("attempts")?.entries().orEmpty().filterIsInstance<JSONObject>()
        }.filter { it.optionalString("started_utc") != null }.mapNotNull { attempt ->
            DnsProtocol.entries.firstOrNull { it.name.lowercase() == attempt.optionalString("transport") }
        }
        (live + saved).distinct()
    }
    val numbers = benchmarkNumbers()
    val unknown = stringResource(R.string.bench_unknown)

    PageTitle(R.string.bench_technical)
    DetailPanes(
        Modifier.weight(1f),
        first = { modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TvResultPanel(Modifier.weight(1f, fill = false), details, flat = true) {
                    BenchmarkHeading(serviceLabel(profile, row.profile))
                    DetailFact(R.string.bench_media_family, comparisonLabel(comparison.group, comparison.family))
                    if (profile != CurrentNetworkDns) DetailFact(R.string.bench_dns_profile, profileSuffixLabel(profile, row.profile))
                    DetailFact(R.string.bench_observed_dns_transport,
                        protocols.map { protocolLabel(it, observed = true) }.joinToString(" · ").ifEmpty { unknown })
                    SmallResultNote(stringResource(R.string.bench_upstream))
                    if (profile == CurrentNetworkDns) SmallResultNote(stringResource(R.string.bench_platform_dns_evidence))
                }
                if (!LocalMobilePageBack.current) {
                    BenchmarkAction(stringResource(R.string.bench_back), back, Modifier.fillMaxWidth(),
                        focusId = R.string.bench_back, minHeight = 54.dp)
                }
            }
        },
        second = { modifier ->
            TvResultPanel(modifier.trackTvFocus(R.string.bench_evidence), details) {
                BenchmarkHeading(stringResource(R.string.bench_evidence))
                SmallResultNote(stringResource(R.string.bench_ttfb_unknown))
                if (comparison.rounds.isEmpty() && comparison.savedRounds.isEmpty()) {
                    SmallResultNote(stringResource(R.string.bench_no_round_evidence))
                }
                if (row.nodes.isNotEmpty()) {
                    BenchmarkHeading(stringResource(R.string.bench_nodes))
                    row.nodes.forEach { node ->
                        Text(stringResource(R.string.bench_node, node.hostname, node.address,
                            numbers.number(node.completed), numbers.number(node.attempted)))
                    }
                }
                for (round in comparison.rounds) {
                    BenchmarkHeading(stringResource(R.string.bench_round_status, round.number, stringResource(roundStatus(round.status))))
                    RoundEvidence(round, row.profile)
                }
                for (round in comparison.savedRounds) {
                    BenchmarkHeading(stringResource(R.string.bench_round_status, round.number,
                        stringResource(savedRoundStatus(round.familyStatus(comparison.family)))))
                    Text(remember(round, details) { round.evidence(comparison.family, savedProfile, row.profile) })
                }
            }
        },
    )
}

@Composable
private fun DetailPanes(modifier: Modifier, first: @Composable (Modifier) -> Unit, second: @Composable (Modifier) -> Unit) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        if (maxWidth >= 600.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(TvTokens.gutter)) {
                first(Modifier.weight(1.08f))
                second(Modifier.weight(1f))
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                first(Modifier.weight(1f))
                second(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun DetailFact(label: Int, value: String) {
    val colours = LocalPrestoColours.current
    Row(
        Modifier.fillMaxWidth().background(colours.control, TvTokens.rowShape).padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Text(value, Modifier.weight(1f), color = colours.secondaryText, textAlign = TextAlign.End,
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun RoundEvidence(round: RoundResult, profile: String) {
    val numbers = benchmarkNumbers()
    val unknown = stringResource(R.string.bench_unknown)
    round.error?.let { BenchmarkNote(stringResource(R.string.bench_raw_reason, it), warning = true) }
    round.asset?.let { asset ->
        val rendition = asset.rendition
        Text(stringResource(R.string.bench_media_identity, asset.programme.title, asset.programme.id,
            asset.previewTitle, asset.previewId ?: unknown))
        Text(stringResource(R.string.bench_variant, rendition.stableVariant ?: unknown, rendition.pathway ?: unknown,
            rendition.width, rendition.height, rendition.codecs ?: unknown))
        rendition.averageBandwidth?.let {
            BenchmarkNote(stringResource(R.string.bench_advertised, numbers.number(it / 1_000_000.0)))
        }
    }
    for (segment in round.segments) {
        Text(stringResource(R.string.bench_segment, segment.sequence.toString(), numbers.number(segment.durationSeconds),
            segment.resource.hostname))
        segment.resource.span?.let {
            BenchmarkNote(stringResource(R.string.bench_segment_range, numbers.bytes(it.start), numbers.bytes(it.length)))
        }
    }
    for (lookup in round.dns.filter { it.profile == profile }) {
        val timing = if (lookup.platform?.result?.startedUtc != null || lookup.attempts.any { it.startedUtc != null }) {
            stringResource(R.string.bench_ms, numbers.number(lookup.elapsedMs))
        } else unknown
        Text(stringResource(R.string.bench_dns_observation, lookup.host,
            lookup.recordType?.name ?: stringResource(R.string.bench_address_lookup),
            stringResource(dnsStatus(lookup.status)), timing))
        if (lookup.addresses.isNotEmpty()) BenchmarkNote(lookup.addresses.joinToString())
        lookup.platform?.result?.detail?.let { BenchmarkNote(stringResource(R.string.bench_raw_reason, it)) }
        lookup.bootstrap?.let {
            val status = stringResource(if (it.cacheHit) R.string.bench_bootstrap_cached else dnsStatus(it.status))
            val duration = it.durationMs?.let { ms -> stringResource(R.string.bench_ms, numbers.number(ms)) } ?: unknown
            BenchmarkNote(stringResource(R.string.bench_bootstrap_observation, it.hostname, status,
                it.address?.hostAddress ?: unknown, duration))
            it.detail?.takeUnless { detail -> detail == lookup.detail }
                ?.let { detail -> BenchmarkNote(stringResource(R.string.bench_raw_reason, detail)) }
        }
        lookup.detail?.let { BenchmarkNote(stringResource(R.string.bench_raw_reason, it)) }
        for (attempt in lookup.attempts) {
            BenchmarkNote(stringResource(R.string.bench_dns_attempt, protocolLabel(attempt.protocol, observed = true),
                attempt.peer ?: unknown, stringResource(dnsStatus(attempt.status)), attempt.rcode ?: unknown))
            attempt.fallbackCause?.let {
                BenchmarkNote(stringResource(R.string.bench_fallback_reason, stringResource(dnsStatus(it))))
            }
            attempt.detail?.let { BenchmarkNote(stringResource(R.string.bench_raw_reason, it)) }
            for (record in attempt.records) {
                BenchmarkNote(stringResource(R.string.bench_dns_record, record.name, record.type, record.value,
                    numbers.number(record.ttl)))
            }
        }
    }
    if (round.status == RoundStatus.DEFERRED_BUDGET) {
        val jobs = round.jobs.count { profile in it.profiles }
        BenchmarkNote(pluralStringResource(R.plurals.bench_deferred_jobs, jobs, numbers.number(jobs)))
    }
    for (sample in round.samples.filter { profile in it.job.profiles }) {
        val transfer = sample.transfer
        Text(stringResource(R.string.bench_transfer, sample.job.hostname, sample.job.address,
            stringResource(transferStatus(transfer.outcome)), numbers.bytes(transfer.bytes),
            numbers.number(transfer.totalSeconds)))
        if (sample.job.sequences.isNotEmpty()) {
            BenchmarkNote(pluralStringResource(R.plurals.bench_sequence_ids, sample.job.sequences.size,
                sample.job.sequences.joinToString()))
        }
        sample.job.span?.let {
            BenchmarkNote(stringResource(R.string.bench_segment_range, numbers.bytes(it.start), numbers.bytes(it.length)))
        }
        BenchmarkNote(stringResource(R.string.bench_transfer_socket, transfer.status?.toString() ?: unknown,
            transfer.route.peer ?: unknown, transfer.route.tlsVersion ?: unknown,
            stringResource(if (transfer.tlsVerified) R.string.bench_verified else R.string.bench_unverified)))
        BenchmarkNote(stringResource(R.string.bench_transfer_binding,
            stringResource(if (transfer.route.verifiedBinding) R.string.bench_verified else R.string.bench_unverified)))
        transfer.expectedBytes?.let {
            BenchmarkNote(stringResource(R.string.bench_transfer_expected, numbers.bytes(it)))
        }
        transfer.detail?.let { BenchmarkNote(stringResource(R.string.bench_raw_reason, it)) }
        transfer.payloadMbpsAfterHeaders?.let {
            BenchmarkNote(stringResource(R.string.bench_after_headers, numbers.number(it)))
        }
    }
}

internal fun roundStatus(status: RoundStatus) = when (status) {
    RoundStatus.FINISHED -> R.string.bench_round_finished
    RoundStatus.NO_ELIGIBLE_ENDPOINTS -> R.string.bench_round_no_endpoints
    RoundStatus.DEFERRED_BUDGET -> R.string.bench_round_deferred
    RoundStatus.DISCOVERY_FAILED -> R.string.bench_round_discovery_failed
    RoundStatus.INTERRUPTED -> R.string.bench_round_interrupted
    RoundStatus.INTERFACE_UNAVAILABLE -> R.string.bench_round_interface
}

internal fun transferStatus(status: Outcome) = when (status) {
    Outcome.COMPLETE -> R.string.bench_status_complete
    Outcome.HTTP_ERROR -> R.string.bench_status_http
    Outcome.INVALID_RESPONSE -> R.string.bench_status_invalid
    Outcome.INVALID_RANGE -> R.string.bench_status_invalid_range
    Outcome.INCOMPLETE -> R.string.bench_status_partial
    Outcome.TIMEOUT -> R.string.bench_status_timeout
    Outcome.INTERRUPTED -> R.string.bench_round_interrupted
    Outcome.PAYLOAD_LIMIT -> R.string.bench_status_object_limit
    Outcome.BUDGET_LIMITED -> R.string.bench_round_deferred
    Outcome.TLS_ERROR -> R.string.bench_status_tls
    Outcome.NETWORK_ERROR -> R.string.bench_status_network
    Outcome.ROUTE_UNVERIFIED -> R.string.bench_status_route
}

private fun dnsStatus(status: DnsStatus) = when (status) {
    DnsStatus.ANSWERED -> R.string.bench_status_answered
    DnsStatus.RESOLVED -> R.string.bench_status_resolved
    DnsStatus.NO_DATA -> R.string.bench_status_no_data
    DnsStatus.ANOMALOUS_ANSWER -> R.string.bench_status_anomalous
    DnsStatus.TRUNCATED -> R.string.bench_status_truncated
    DnsStatus.TIMEOUT -> R.string.bench_status_timeout
    DnsStatus.NETWORK_ERROR -> R.string.bench_status_network
    DnsStatus.INVALID_RESPONSE -> R.string.bench_status_invalid
    DnsStatus.DNS_ERROR -> R.string.bench_status_dns
    DnsStatus.CNAME_LOOP -> R.string.bench_status_alias_loop
    DnsStatus.CNAME_LIMIT -> R.string.bench_status_alias_limit
    DnsStatus.BUDGET_LIMITED -> R.string.bench_round_deferred
    DnsStatus.INTERRUPTED -> R.string.bench_round_interrupted
    DnsStatus.TLS_ERROR -> R.string.bench_status_tls
    DnsStatus.HTTP_ERROR -> R.string.bench_status_http
    DnsStatus.INCOMPLETE -> R.string.bench_status_partial
    DnsStatus.PAYLOAD_LIMIT -> R.string.bench_status_object_limit
    DnsStatus.ROUTE_UNVERIFIED -> R.string.bench_status_route
    DnsStatus.NETWORK_UNAVAILABLE -> R.string.bench_round_interface
}
