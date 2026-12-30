package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.TvResultPanel
import io.github.aud_sin.presto.tv.tvResultScrolling
import io.github.aud_sin.presto.tv.measurement.BenchmarkMode
import io.github.aud_sin.presto.tv.measurement.BenchmarkResult
import io.github.aud_sin.presto.tv.measurement.SavedBenchmark
import io.github.aud_sin.presto.tv.measurement.SavedRunStatus
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.ResolverStatistics
import io.github.aud_sin.presto.tv.measurement.RoundStatus
import io.github.aud_sin.presto.tv.network.StopKind

@Composable
internal fun ColumnScope.BenchmarkResults(
    result: ResultPresentation?,
    rerun: () -> Unit,
    export: () -> Unit,
    finish: () -> Unit,
    showDetails: (ServiceDetails) -> Unit,
    notice: String?,
    documentMessage: String?,
    canRerun: Boolean = true,
    canExport: Boolean,
    problem: Int? = null,
) {
    val comparisons = result?.comparisons.orEmpty()
    var selected by rememberSaveable { mutableStateOf(0) }
    val comparison = comparisons.getOrNull(selected)
    val quick = result?.mode == BenchmarkMode.QUICK
    val standard = result?.mode == BenchmarkMode.STANDARD
    val primaryLabel = when (result?.mode) {
        BenchmarkMode.QUICK -> R.string.bench_range_completion
        BenchmarkMode.STANDARD -> R.string.bench_on_time
        null -> R.string.bench_unknown
    }
    val speedLabel = if (quick) R.string.bench_quick_goodput else R.string.bench_speed
    val numbers = benchmarkNumbers()
    val material = result?.materialTitles(programmeUsesChinese(), comparison).orEmpty()

    BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
        val pageHeight = maxHeight
        val mobile = LocalMobileCompatibility.current
        val scrollPage = mobile || resultsPageScrolls(maxWidth, pageHeight, LocalDensity.current.fontScale)
        val pageScroll = rememberScrollState()
        val scrolling = if (scrollPage) Modifier.verticalScroll(pageScroll) else Modifier
        Column(Modifier.fillMaxSize().then(scrolling), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            val body = if (scrollPage) Modifier else Modifier.weight(1f)
            if (mobile) {
                PageTitle(R.string.bench_results)
                val context = comparison?.let { item ->
                    resultContext(item, item.rows.any { it.rank != null && it.provisional })
                }
                val caption = (listOfNotNull(context) + material).joinToString(" · ")
                if (caption.isNotEmpty()) BenchmarkNote(caption)
            } else ResultsReadOnlyPane(pageHeight / 4, focusWhenContentFits = scrollPage) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(TvTokens.gutter)) {
                    PageTitle(R.string.bench_results, Modifier.weight(1f))
                    if (comparison != null) {
                        Text((listOf(resultContext(comparison, comparison.rows.any { it.rank != null && it.provisional })) +
                            material).joinToString(" · "),
                            Modifier.weight(0.85f),
                            color = LocalPrestoColours.current.secondaryText, textAlign = TextAlign.End,
                            style = MaterialTheme.typography.bodyMedium)
                    }
                    if (comparison == null && material.isNotEmpty()) {
                        SmallResultNote(material.joinToString(" · "))
                    }
                }
            }
            if (comparisons.size > 1) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    comparisons.forEachIndexed { index, item ->
                        PrestoChoice(selected == index, { selected = index }, Modifier.trackTvFocus(item.group to item.family),
                            minHeight = 36.dp) {
                            Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (selected == index) TvIcon(R.drawable.ic_selected, Modifier.align(Alignment.CenterVertically))
                                Text(comparisonLabel(item.group, item.family), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
            key(comparison?.group, comparison?.family) {
                BoxWithConstraints(body.fillMaxWidth().padding(horizontal = if (mobile) 0.dp else 12.dp)) {
                    val summaryLimit = if (scrollPage) pageHeight / 2 else resultsSummaryLimit(maxHeight)
                    val rankingScroll = rememberScrollState()
                    val columnHeadings: @Composable () -> Unit = {
                        if (comparison != null && comparison.rows.isNotEmpty()) {
                            RankingCells(stringResource(R.string.bench_dns), null,
                                stringResource(primaryLabel).takeIf { standard },
                                stringResource(if (standard) R.string.bench_success else primaryLabel),
                                stringResource(speedLabel), header = true)
                        }
                    }
                    Column(Modifier.fillMaxWidth()) {
                        ResultsReadOnlyPane(summaryLimit, focusWhenContentFits = scrollPage) {
                            if (result != null && comparison != null) {
                                ResultSummary(result, comparison, primaryLabel, speedLabel)
                                if (comparison.incomplete) SmallResultNote(stringResource(R.string.bench_comparison_incomplete))
                                for (round in comparison.rounds.filter {
                                    it.status != RoundStatus.FINISHED && it.status != RoundStatus.DISCOVERY_FAILED
                                }) {
                                    SmallResultNote(stringResource(R.string.bench_round_status, round.number,
                                        stringResource(roundStatus(round.status))))
                                }
                                for (round in comparison.savedRounds) {
                                    val status = round.familyStatus(comparison.family)
                                    if (status != "finished" && status != "discovery_failed") {
                                        SmallResultNote(stringResource(R.string.bench_round_status, round.number,
                                            stringResource(savedRoundStatus(status))))
                                    }
                                }
                            } else {
                                SmallResultNote(stringResource(problem ?: R.string.bench_no_ranking))
                            }
                            if (scrollPage && !mobile) columnHeadings()
                        }
                        if (result != null && comparison != null) {
                            if (!scrollPage) columnHeadings()
                            // The TV focus pivot can scroll ranking rows without moving the summary.
                            val ranking = if (scrollPage) Modifier else Modifier.weight(1f).verticalScroll(rankingScroll)
                            Column(ranking.fillMaxWidth().padding(vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                comparison.rows.forEach { row ->
                                    val profile = result.profile(row.profile)
                                    PrestoChoice(
                                        selected = false, onClick = { showDetails(ServiceDetails(comparison, row)) },
                                        modifier = Modifier.fillMaxWidth().trackTvFocus(comparison.rowFocus(row)),
                                        role = Role.Button, minHeight = 50.dp,
                                    ) {
                                        RankingCells(serviceLabel(profile, row.profile), row.rank?.let(numbers::number),
                                            resultRate(row.onTimeRate).takeIf { standard },
                                            resultRate(row.successRate.takeIf { quick || standard }),
                                            resultSpeed(row), profileSuffix = comparisonProfileSuffix(result, profile, row.profile),
                                            provisional = row.rank != null && row.provisional,
                                            successLabel = if (standard) R.string.bench_success else primaryLabel,
                                            speedLabel = speedLabel)
                                    }
                                }
                                result.live?.let { DiscoveryFailures(it) }
                                result.saved?.let { SavedReportEvidence(it) }
                            }
                        } else if (result?.saved != null) {
                            SavedReportEvidence(result.saved)
                        }
                    }
                }
            }
            if (result != null || notice != null || documentMessage != null) {
                ResultsReadOnlyPane(pageHeight / 4, focusWhenContentFits = scrollPage) {
                    if (result != null) problem?.let { BenchmarkNote(stringResource(it), warning = true) }
                    notice?.let { BenchmarkNote(it, warning = true) }
                    documentMessage?.let { BenchmarkNote(it) }
                    if (result != null) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (quick || standard) {
                                SmallResultNote(stringResource(if (quick) R.string.bench_result_quick else R.string.bench_rate_help))
                            }
                            val unknown = stringResource(R.string.bench_unknown)
                            val usage = stringResource(R.string.bench_result_usage, result.bytes?.let(numbers::bytes) ?: unknown,
                                result.attempts?.let { pluralStringResource(R.plurals.bench_application_attempts, it, numbers.number(it)) }
                                    ?: unknown)
                            val status = result.live?.let { resultStatus(it, comparisons) }
                                ?: savedStatus(requireNotNull(result.saved).status)
                            SmallResultNote(stringResource(R.string.bench_menu_value, stringResource(status), usage))
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BenchmarkAction(stringResource(R.string.bench_rerun), rerun, Modifier.weight(1f),
                    enabled = canRerun, focusId = R.string.bench_rerun, minHeight = 42.dp)
                BenchmarkAction(stringResource(R.string.bench_export_report), export, Modifier.weight(1f),
                    enabled = canExport, focusId = R.string.bench_export_report, minHeight = 42.dp)
                if (!LocalMobilePageBack.current) {
                    BenchmarkAction(stringResource(R.string.bench_finish), finish, Modifier.weight(1f),
                        focusId = R.string.bench_finish, minHeight = 42.dp)
                }
            }
        }
    }
}

internal fun resultsPageScrolls(width: Dp, height: Dp, fontScale: Float): Boolean {
    val scale = fontScale.coerceAtLeast(1f)
    return width < 600.dp * scale || height < 420.dp * scale
}

internal fun resultsSummaryLimit(bodyHeight: Dp): Dp =
    bodyHeight - minOf(bodyHeight / 2, 112.dp)

@Composable
private fun ResultsReadOnlyPane(
    maxHeight: Dp,
    focusWhenContentFits: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val mobile = LocalMobileCompatibility.current
    Column(
        Modifier.fillMaxWidth().then(if (mobile) Modifier else Modifier.heightIn(max = maxHeight)
            .tvResultScrolling(rememberScrollState(), focusWhenContentFits)),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
private fun ResultSummary(result: ResultPresentation, comparison: BenchmarkComparison, primaryLabel: Int, speedLabel: Int) {
    val leader = comparison.leaders.singleOrNull()
    val quick = comparison.mode == BenchmarkMode.QUICK
    val difference = leader?.let(comparison::difference).takeIf { comparison.mode != null && comparison.rankedCount > 1 }
    val numbers = benchmarkNumbers()
    val caption = when {
        comparison.tiedFirst -> R.string.bench_joint_first
        leader == null -> R.string.bench_no_comparable_result
        comparison.rankedCount == 1 -> R.string.bench_one_service
        else -> R.string.bench_best_observed
    }
    val names = comparison.leaders.map { row ->
        serviceLabel(result.profile(row.profile), row.profile)
    }
    val primaryDelta = if (quick) difference?.successPoints else difference?.onTimePoints
    val primary = when (comparison.mode) {
        BenchmarkMode.QUICK -> leader?.successRate
        BenchmarkMode.STANDARD -> leader?.onTimeRate
        null -> null
    }
    val summaryTitle: @Composable () -> Unit = {
        SmallResultNote(stringResource(caption))
        if (names.isNotEmpty()) Text(names.joinToString(" · "), style = MaterialTheme.typography.headlineMedium)
        if (difference != null) SmallResultNote(stringResource(R.string.bench_current_comparison))
    }
    val measurements: @Composable () -> Unit = {
        MetricPair(
            stringResource(primaryLabel), resultRate(primary),
            stringResource(speedLabel), resultSpeed(leader),
            primaryDelta?.let { stringResource(R.string.bench_points, numbers.signed(it)) },
            difference?.mbps?.let { stringResource(R.string.bench_mbps, numbers.signed(it)) },
        )
    }
    BoxWithConstraints(Modifier.fillMaxWidth().background(LocalPrestoColours.current.surface, TvTokens.cardShape)
        .padding(horizontal = 20.dp, vertical = 14.dp)) {
        if (leader == null) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { summaryTitle() }
        } else if (maxWidth >= 560.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 90.dp), horizontalArrangement = Arrangement.spacedBy(20.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) { summaryTitle() }
                Box(Modifier.weight(1.6f)) { measurements() }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                summaryTitle()
                measurements()
            }
        }
    }
}

@Composable
private fun RankingCells(
    service: String,
    rank: String?,
    onTime: String?,
    success: String,
    speed: String,
    header: Boolean = false,
    profileSuffix: String? = null,
    provisional: Boolean = false,
    successLabel: Int = R.string.bench_success,
    speedLabel: Int = R.string.bench_speed,
) {
    val style = if (header) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyLarge
    if (LocalMobileCompatibility.current) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (rank == null) service else stringResource(R.string.bench_ranked_service, rank, service),
                style = if (header) style else MaterialTheme.typography.titleMedium)
            if (!header && (rank == null || provisional || profileSuffix != null)) {
                Text(listOfNotNull(profileSuffix, stringResource(R.string.bench_unranked).takeIf { rank == null },
                    stringResource(R.string.bench_provisional).takeIf { provisional }).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall)
            }
            if (onTime != null) HistoryFact(R.string.bench_on_time, onTime)
            HistoryFact(successLabel, success)
            HistoryFact(speedLabel, speed)
        }
        return
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(if (onTime == null) 1.6f else 1.9f)) {
            Text(if (rank == null) service else stringResource(R.string.bench_ranked_service, rank, service), style = style)
            if (!header && (rank == null || provisional || profileSuffix != null)) {
                Text(listOfNotNull(profileSuffix,
                    stringResource(R.string.bench_unranked).takeIf { rank == null },
                    stringResource(R.string.bench_provisional).takeIf { provisional }).joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium)
            }
        }
        if (onTime != null) Text(onTime, Modifier.weight(0.9f), textAlign = TextAlign.End,
            style = if (header) style else style.copy(fontWeight = FontWeight.SemiBold))
        Text(success, Modifier.weight(1f), textAlign = TextAlign.End,
            style = if (onTime == null && !header) style.copy(fontWeight = FontWeight.SemiBold) else style)
        Text(speed, Modifier.weight(1f), textAlign = TextAlign.End, style = style)
    }
}

@Composable
internal fun MetricPair(
    first: String, firstValue: String, second: String, secondValue: String,
    firstNote: String? = null, secondNote: String? = null,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Metric(first, firstValue, firstNote, Modifier.weight(1f))
        Metric(second, secondValue, secondNote, Modifier.weight(1f))
    }
}

@Composable
private fun Metric(label: String, value: String, note: String?, modifier: Modifier) {
    val colours = LocalPrestoColours.current
    Column(modifier.then(if (LocalMobileCompatibility.current) Modifier.background(colours.control, TvTokens.rowShape).padding(10.dp) else Modifier), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SmallResultNote(label)
        Text(value, style = MaterialTheme.typography.headlineMedium)
        if (note != null) SmallResultNote(note)
    }
}

@Composable
internal fun SmallResultNote(label: String) {
    Text(label, color = LocalPrestoColours.current.secondaryText, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun serviceLabel(profile: DnsSelection?, fallback: String): String = when (profile) {
    CurrentNetworkDns -> stringResource(R.string.current_network_dns)
    is ResolverProfile -> dnsServiceName(profile.name, profile.simplifiedChineseName)
    null -> fallback
}

@Composable
internal fun comparisonProfileSuffix(result: ResultPresentation, profile: DnsSelection?, fallback: String): String? {
    if (profile !is ResolverProfile) return null
    return if (result.profiles.filterIsInstance<ResolverProfile>().count { it.name == profile.name } > 1) {
        profileSuffixLabel(profile, fallback)
    } else null
}

@Composable
internal fun resultContext(comparison: BenchmarkComparison, provisional: Boolean) =
    listOfNotNull(comparisonLabel(comparison.group, comparison.family),
        stringResource(R.string.bench_quick_mode).takeIf { comparison.mode == BenchmarkMode.QUICK },
        stringResource(R.string.bench_provisional).takeIf { provisional }).joinToString(" · ")

@Composable
internal fun resultRate(rate: Double?) =
    rate?.let(benchmarkNumbers()::percent) ?: stringResource(R.string.bench_unknown)

@Composable
internal fun resultSpeed(row: ResolverStatistics?) =
    row?.endToEndMbps?.median?.let { stringResource(R.string.bench_mbps, benchmarkNumbers().number(it)) }
        ?: stringResource(R.string.bench_unknown)

private fun resultStatus(result: BenchmarkResult, comparisons: List<BenchmarkComparison>) = when (result.stopped?.kind) {
    StopKind.CANCELLED -> if (result.stopped.reason == "Cancelled by the user.") R.string.bench_cancelled else R.string.bench_foreground_stopped
    StopKind.NETWORK_LOST -> R.string.bench_network_interrupted
    StopKind.VPN -> R.string.bench_vpn_interrupted
    StopKind.DEADLINE -> R.string.bench_deadline
    null -> if (result.rounds.isNotEmpty() && result.rounds.all { it.status == RoundStatus.FINISHED } &&
        comparisons.all { it.rounds.size == it.expectedRounds }) R.string.bench_completed else R.string.bench_incomplete
}

internal fun savedStatus(status: SavedRunStatus) = when (status) {
    SavedRunStatus.COMPLETED -> R.string.bench_completed
    SavedRunStatus.INCOMPLETE -> R.string.bench_incomplete
    SavedRunStatus.FAILED -> R.string.history_failed
    SavedRunStatus.CANCELLED -> R.string.bench_cancelled
    SavedRunStatus.FOREGROUND -> R.string.bench_foreground_stopped
    SavedRunStatus.NETWORK_LOST -> R.string.bench_network_interrupted
    SavedRunStatus.VPN -> R.string.bench_vpn_interrupted
    SavedRunStatus.DEADLINE -> R.string.bench_deadline
    SavedRunStatus.UNKNOWN -> R.string.bench_unknown
}

internal fun savedRoundStatus(status: String?): Int =
    RoundStatus.entries.firstOrNull { it.name.lowercase() == status }?.let(::roundStatus)
        ?: when (status) {
            "interrupted_budget" -> R.string.bench_round_deferred
            "partial" -> R.string.bench_incomplete
            else -> R.string.bench_unknown
        }

@Composable
private fun SavedReportEvidence(report: SavedBenchmark) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    BenchmarkAction(stringResource(if (expanded) R.string.history_hide_evidence else R.string.history_show_evidence),
        { expanded = !expanded }, Modifier.fillMaxWidth(), focusId = R.string.history_show_evidence, minHeight = 42.dp)
    if (expanded) {
        val height = (LocalConfiguration.current.screenHeightDp * 0.34f).coerceIn(80f, 180f).dp
        TvResultPanel(Modifier.fillMaxWidth().height(height).trackTvFocus(R.string.bench_evidence), report) {
            Text(remember(report) { report.configurationEvidence })
            for (transfer in report.discovery) Text(remember(transfer) { transfer.toString(2) })
            if (report.comparisons.all { it.rows.isEmpty() }) {
                for (round in report.rounds) Text(remember(round) { round.fullEvidence() })
            }
        }
    }
}

@Composable
private fun DiscoveryFailures(result: BenchmarkResult) {
    val failures = result.rounds.filter { it.status == RoundStatus.DISCOVERY_FAILED }
    val transfers = result.discovery.filter { it.transfer.outcome != Outcome.COMPLETE }
    if (failures.isEmpty() && transfers.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    BenchmarkAction(stringResource(if (expanded) R.string.bench_hide_discovery else R.string.bench_show_discovery),
        { expanded = !expanded }, Modifier.fillMaxWidth(), focusId = R.string.bench_show_discovery, minHeight = 42.dp)
    if (expanded) {
        val height = (LocalConfiguration.current.screenHeightDp * 0.34f).coerceIn(80f, 180f).dp
        TvResultPanel(Modifier.fillMaxWidth().height(height).trackTvFocus(R.string.bench_evidence), result.discovery) {
            for (round in failures) {
                BenchmarkNote(stringResource(R.string.bench_round_status, round.number, stringResource(roundStatus(round.status))), warning = true)
                round.error?.let { SmallResultNote(stringResource(R.string.bench_raw_reason, it)) }
            }
            val numbers = benchmarkNumbers()
            for (item in transfers) {
                Text(stringResource(R.string.bench_discovery_item, item.round, item.transfer.hostname,
                    stringResource(transferStatus(item.transfer.outcome)), numbers.bytes(item.transfer.bytes)))
                item.transfer.detail?.let { SmallResultNote(stringResource(R.string.bench_raw_reason, it)) }
            }
        }
    }
}
