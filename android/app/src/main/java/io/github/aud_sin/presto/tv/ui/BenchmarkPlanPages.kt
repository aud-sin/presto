package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.TvResultPanel
import io.github.aud_sin.presto.tv.measurement.BenchmarkMode
import io.github.aud_sin.presto.tv.measurement.BenchmarkResult
import io.github.aud_sin.presto.tv.measurement.ResolvedPlan
import io.github.aud_sin.presto.tv.measurement.RoundResult

@Composable
internal fun BenchmarkPlans(
    plan: ResolvedPlan?,
    result: BenchmarkResult?,
    development: Boolean,
    writing: Boolean,
    message: String?,
    onImport: () -> Unit,
    onClear: () -> Unit,
    onFix: (RoundResult) -> Unit,
    onSave: () -> Unit,
    onDevelopment: () -> Unit,
    back: () -> Unit,
) {
    val measured = result?.takeIf { plan != null && it.plan == plan.plan }?.rounds?.lastOrNull { round ->
        round.comparable && round.asset != null && round.segments.isNotEmpty()
    }
    SetupColumns(child = true, identity = { wide ->
        SettingsIdentity(R.drawable.ic_measurement_plan, R.string.bench_plans, R.string.bench_plans_description, wide)
    }, identityFooter = { BenchmarkNote(stringResource(R.string.bench_plan_privacy)) }) {
        PrestoSettingsRow(stringResource(R.string.bench_plan_import), null, R.string.bench_plan_import,
            minHeight = 88.dp,
            enabled = !writing, onClick = onImport)
        PrestoSettingsRow(stringResource(R.string.bench_plan_save), null, R.string.bench_plan_save,
            description = stringResource(R.string.bench_plan_save_description), minHeight = 88.dp,
            enabled = plan != null && !writing, onClick = onSave)
        PrestoSettingsRow(stringResource(R.string.bench_plan_fix), null, R.string.bench_plan_fix,
            description = stringResource(if (measured == null) R.string.bench_plan_fix_unavailable else R.string.bench_plan_fix_description),
            enabled = measured != null && !writing, minHeight = 88.dp) { measured?.let(onFix) }
        if (plan == null) BenchmarkNote(stringResource(R.string.bench_plan_unrepresentable))
        else BenchmarkAction(stringResource(R.string.bench_plan_clear), onClear, Modifier.fillMaxWidth(),
            enabled = !writing, focusId = R.string.bench_plan_clear)
        message?.let { BenchmarkNote(it) }
        if (development) BenchmarkAction(stringResource(R.string.bench_development), onDevelopment, Modifier.fillMaxWidth(),
            enabled = !writing, focusId = BenchmarkPageId.DEVELOPMENT)
        SetupDone(back)
    }
}

@Composable
internal fun BenchmarkPlanPreview(plan: ResolvedPlan, use: () -> Unit, back: () -> Unit) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
        PageTitle(R.string.bench_plan_preview)
        BoxWithConstraints(Modifier.weight(1f)) {
            val split = maxWidth >= 640.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            if (split) {
                Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(TvTokens.gutter)) {
                    TvResultPanel(Modifier.weight(1f), plan, flat = true) { PlanConfiguration(plan) }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        TvResultPanel(Modifier.weight(1f), plan, flat = true) { PlanRestrictions(plan) }
                        PlanPreviewActions(use, back)
                    }
                }
            } else Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TvResultPanel(Modifier.weight(1f), plan, flat = true) {
                    PlanConfiguration(plan)
                    PlanRestrictions(plan)
                }
                PlanPreviewActions(use, back)
            }
        }
    }
}

@Composable
private fun PlanPreviewActions(use: () -> Unit, back: () -> Unit) {
    BenchmarkAction(stringResource(R.string.bench_plan_use), use, Modifier.fillMaxWidth(),
        focusId = R.string.bench_plan_use, minHeight = 52.dp)
    if (!LocalMobilePageBack.current) {
        BenchmarkAction(stringResource(R.string.bench_back), back, Modifier.fillMaxWidth(),
            focusId = R.string.bench_back, minHeight = 52.dp)
    }
}

@Composable
internal fun PlanSummary(plan: ResolvedPlan) {
    PlanConfiguration(plan)
    PlanRestrictions(plan)
}

@Composable
private fun PlanConfiguration(resolved: ResolvedPlan) {
    val plan = resolved.plan
    val settings = plan.settings
    val selection = plan.selection
    val automatic = stringResource(R.string.bench_automatic)
    val numbers = benchmarkNumbers()
    BenchmarkHeading(stringResource(if (settings.mode == BenchmarkMode.QUICK) R.string.bench_plan_quick else R.string.bench_plan_standard))
    BenchmarkFact(stringResource(R.string.bench_material), programmeTitle(resolved.programme))
    BenchmarkFact(stringResource(R.string.bench_media_family), settings.families.joinToString { "IPv$it" })
    BenchmarkNote(pluralStringResource(R.plurals.bench_plan_round_count, settings.rounds, numbers.number(settings.rounds)))
    BenchmarkNote(pluralStringResource(R.plurals.bench_plan_segment_count, settings.segments, numbers.number(settings.segments)))
    BenchmarkNote(stringResource(R.string.bench_plan_selection, selection.preview ?: automatic, selection.variant ?: automatic,
        selection.sequences.takeIf { it.isNotEmpty() }?.joinToString() ?: automatic))
    selection.resolution?.let { (width, height) ->
        BenchmarkFact(stringResource(R.string.bench_quality), stringResource(R.string.bench_resolution, width, height))
    }
    selection.pathway?.let { BenchmarkFact(stringResource(R.string.bench_plan_pathway), it) }
    selection.requiredCodecs?.let { BenchmarkFact(stringResource(R.string.bench_plan_codecs), it) }
    selection.videoRange?.let { BenchmarkFact(stringResource(R.string.bench_plan_video_range), it) }
    BenchmarkNote(stringResource(R.string.bench_plan_schedule, settings.recordTypes.joinToString { it.name },
        orderLabel(settings.order), settings.seed.toString()))
}

@Composable
private fun PlanRestrictions(resolved: ResolvedPlan) {
    val plan = resolved.plan
    val limits = plan.limits
    val settings = plan.settings
    val numbers = benchmarkNumbers()
    BenchmarkFact(stringResource(R.string.bench_plan_bytes_limit),
        stringResource(R.string.bench_plan_exact_bytes, numbers.bytes(limits.maxBytes), numbers.number(limits.maxBytes)))
    BenchmarkNote(pluralStringResource(R.plurals.bench_plan_attempt_limit, limits.maxRequests, numbers.number(limits.maxRequests)))
    BenchmarkFact(stringResource(R.string.bench_plan_run_deadline), benchmarkSeconds(limits.runTimeoutMs))
    BenchmarkNote(stringResource(R.string.bench_plan_controls, numbers.bytes(settings.objectCap),
        numbers.number(settings.dnsTimeoutMs), numbers.number(settings.httpsTimeoutMs), numbers.number(settings.paceMs)))
    if (settings.mode == BenchmarkMode.QUICK) BenchmarkNote(stringResource(R.string.bench_plan_range, numbers.bytes(settings.quickRange)))
    for ((group, profiles) in resolved.groups) {
        BenchmarkNote(stringResource(R.string.bench_group_profiles, group, profiles.joinToString { it.id }))
    }
    if (plan.controls.isNotEmpty()) BenchmarkFact(stringResource(R.string.bench_plan_fixed_controls), plan.controls.joinToString())
}
