package io.github.aud_sin.presto.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.measurement.CandidateOrder
import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.measurement.Programme
import io.github.aud_sin.presto.tv.measurement.ProgrammeCatalogue

@Composable
internal fun AdvancedSettings(
    session: BenchmarkSession,
    catalogues: Catalogues?,
    open: (BenchmarkPageId) -> Unit,
    restore: () -> Unit,
) {
    val config = session.configuration
    val editable = session.plan == null
    val first = remember { FocusRequester() }
    val reset = remember { FocusRequester() }
    SetupColumns(child = true, identity = { wide ->
        SettingsIdentity(R.drawable.ic_measurement_sliders, R.string.bench_advanced, null,
            wide, R.string.nav_benchmark)
    }, identityFooter = if (editable) {
        {
            BenchmarkAction(
                stringResource(R.string.bench_restore), restore,
                Modifier.focusRequester(reset).focusProperties { right = first }, focusId = R.string.bench_restore,
                minHeight = 44.dp,
            )
        }
    } else null) { wide ->
        val reachRestore = if (wide && editable) Modifier.focusProperties { left = reset } else Modifier
        val programme = config.programme?.let { id ->
            val title = catalogues?.programmeCatalogue?.displayTitle(id, programmeUsesChinese()) ?: id
            if (catalogues?.programmeCatalogue?.isActive(id) == true) title
            else stringResource(R.string.bench_programme_unavailable, title)
        }
        if (!editable) BenchmarkNote(stringResource(R.string.bench_plan_uses_own_settings))
        val rows = listOf(
            Triple(BenchmarkPageId.PROGRAMME, R.string.bench_material, programme ?: stringResource(R.string.bench_automatic)),
            Triple(BenchmarkPageId.QUALITY, R.string.bench_quality, config.resolution?.let { qualityLabel(it) }
                ?: stringResource(R.string.bench_automatic)),
            Triple(BenchmarkPageId.MEDIA, R.string.bench_media_family, mediaLabel(config.media)),
            Triple(BenchmarkPageId.PROFILES, R.string.bench_profiles, null),
            Triple(BenchmarkPageId.PARAMETERS, R.string.bench_parameters, null),
            Triple(BenchmarkPageId.PLANS, R.string.bench_plans, null),
        )
        for ((target, label, value) in rows) {
            val modifier = if (target == BenchmarkPageId.PROGRAMME) Modifier.focusRequester(first).then(reachRestore)
                else reachRestore
            val enabled = editable || target == BenchmarkPageId.PLANS
            PrestoSettingsRow(stringResource(label), value.takeIf { enabled }, target, modifier,
                minHeight = 58.dp, enabled = enabled) { open(target) }
        }
    }
}

@Composable
internal fun BenchmarkMaterial(
    session: BenchmarkSession,
    catalogues: Catalogues?,
    open: (BenchmarkPageId) -> Unit,
    update: (BenchmarkConfiguration) -> Unit,
) {
    val config = session.configuration
    val chinese = programmeUsesChinese()
    val catalogue = catalogues?.programmeCatalogue
    val options = materialProgrammeOptions(catalogue, chinese)
    val available = config.programme?.let { catalogue?.isActive(it) } == true
    SetupColumns(child = true, identity = { wide ->
        SettingsIdentity(R.drawable.ic_test_material, R.string.bench_material, R.string.bench_material_public_trailers, wide,
            R.string.bench_advanced)
    }) {
        if (config.programme != null && !available) {
            val title = catalogue?.displayTitle(config.programme, chinese) ?: config.programme
            BenchmarkNote(stringResource(R.string.bench_programme_unavailable, title), warning = true)
            BenchmarkNote(stringResource(R.string.bench_saved_programme_issue), warning = true)
        }
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            for (item in options) {
                val focusId = item?.id ?: R.string.bench_automatic
                key(focusId) {
                    BenchmarkChoice(item?.displayTitle(chinese) ?: stringResource(R.string.bench_automatic),
                        item?.id == config.programme, { update(config.selectProgramme(item?.id)) },
                        focusId = focusId, minHeight = 80.dp,
                        description = if (item == null) stringResource(R.string.bench_automatic_programme)
                            else item.title.takeIf { chinese })
                }
            }
        }
        BenchmarkNote(stringResource(R.string.bench_shared_material))
        PrestoSettingsRow(stringResource(R.string.bench_preview), null, BenchmarkPageId.PREVIEW,
            description = if (!available) stringResource(R.string.bench_preview_choose_programme)
                else previewLabel(config, session), enabled = available) { open(BenchmarkPageId.PREVIEW) }
    }
}

internal fun materialProgrammeOptions(catalogue: ProgrammeCatalogue?, simplifiedChinese: Boolean): List<Programme?> =
    listOf(null) + catalogue?.displayed(simplifiedChinese).orEmpty()

@Composable
internal fun BenchmarkQuality(session: BenchmarkSession, openPlans: () -> Unit, update: (BenchmarkConfiguration) -> Unit) {
    val config = session.configuration
    val observed = session.rendition?.rendition?.let { it.width to it.height }
    SetupColumns(child = true, identity = { wide ->
        SettingsIdentity(R.drawable.ic_video_quality, R.string.bench_quality, R.string.bench_quality_description, wide)
    }) {
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            BenchmarkChoice(stringResource(R.string.bench_quality_automatic), config.resolution == null,
                { update(config.copy(resolution = null)) }, focusId = R.string.bench_automatic,
                description = stringResource(R.string.bench_preferred_quality), minHeight = 80.dp)
            for (resolution in listOfNotNull(observed, config.resolution).distinct()) {
                BenchmarkChoice(qualityLabel(resolution), config.resolution == resolution,
                    { update(config.copy(resolution = resolution)) }, focusId = resolution,
                    description = stringResource(R.string.bench_observed_resolution), minHeight = 80.dp)
            }
        }
        PrestoSettingsRow(stringResource(R.string.bench_fixed_rendition), null, BenchmarkPageId.PLANS,
            description = stringResource(R.string.bench_fixed_rendition_description), minHeight = 80.dp, onClick = openPlans)
        BenchmarkNote(stringResource(R.string.bench_quality_explanation))
    }
}

@Composable
internal fun BenchmarkMediaFamily(
    config: BenchmarkConfiguration,
    unavailable: List<Int>,
    connectionProblem: Int?,
    update: (BenchmarkConfiguration) -> Unit,
) {
    SetupColumns(child = true, identity = { wide ->
        SettingsIdentity(R.drawable.ic_media_family, R.string.bench_media_family, R.string.bench_family_description, wide)
    }) {
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            for (family in MediaFamilies.entries) {
                val description = if (family == MediaFamilies.BOTH) stringResource(R.string.bench_family_both_description) else null
                val missing = family.values.filter { it in unavailable }
                val supporting = if (missing.isEmpty()) description else stringResource(
                    R.string.bench_family_unavailable_now, missing.joinToString { "IPv$it" },
                )
                BenchmarkChoice(mediaLabel(family), config.media == family,
                    { update(config.copy(media = family)) }, focusId = family,
                    description = supporting, minHeight = 80.dp)
            }
        }
        BenchmarkNote(stringResource(R.string.bench_media_explanation))
        connectionProblem?.let { BenchmarkNote(stringResource(it), warning = true) }
    }
}

@Composable
internal fun BenchmarkParameters(
    config: BenchmarkConfiguration,
    open: (BenchmarkPageId) -> Unit,
    update: (BenchmarkConfiguration) -> Unit,
) {
    val settings = config.settings()
    val numbers = benchmarkNumbers()
    SetupColumns(child = true, centreControls = true, identity = { wide ->
        SettingsIdentity(R.drawable.ic_settings, R.string.bench_parameters, R.string.bench_parameters_description,
            wide, parent = null)
    }) {
        PrestoSettingsRow(stringResource(R.string.bench_rounds), numbers.number(config.rounds), BenchmarkPageId.ROUNDS) {
            open(BenchmarkPageId.ROUNDS)
        }
        PrestoSettingsRow(stringResource(R.string.bench_segments), numbers.number(config.segments), BenchmarkPageId.SEGMENTS) {
            open(BenchmarkPageId.SEGMENTS)
        }
        BenchmarkFact(stringResource(R.string.bench_dns_deadline), benchmarkSeconds(settings.dnsTimeoutMs))
        BenchmarkFact(stringResource(R.string.bench_https_deadline), benchmarkSeconds(settings.httpsTimeoutMs))
        PrestoSettingsRow(stringResource(R.string.bench_fixed_plan_controls), null, BenchmarkPageId.PLANS,
            description = stringResource(R.string.bench_plans)) { open(BenchmarkPageId.PLANS) }
        PrestoSettingsRow(stringResource(R.string.bench_order), orderLabel(config.order), BenchmarkPageId.ORDER) {
            open(BenchmarkPageId.ORDER)
        }
        PrestoSettingsRow(stringResource(R.string.bench_pacing),
            stringResource(R.string.bench_ms, numbers.number(config.paceMs)), BenchmarkPageId.PACE) {
            open(BenchmarkPageId.PACE)
        }
        BenchmarkChoice(stringResource(R.string.bench_extra_records), config.extraRecords,
            { update(config.copy(extraRecords = !config.extraRecords)) }, multi = true, focusId = R.string.bench_extra_records)
    }
}

@Composable
internal fun BenchmarkSettingChoices(page: BenchmarkPageId, session: BenchmarkSession, update: (BenchmarkConfiguration) -> Unit) {
    val config = session.configuration
    val numbers = benchmarkNumbers()
    when (page) {
        BenchmarkPageId.PREVIEW -> {
            BenchmarkNote(stringResource(R.string.bench_preview_explanation))
            BenchmarkChoice(stringResource(R.string.bench_automatic), config.preview == null,
                { update(config.copy(preview = null)) }, focusId = R.string.bench_automatic)
            val observed = session.previews.filter { it.programme == config.programme }
            for (choice in observed) {
                BenchmarkChoice(choice.title, config.preview == choice.id, { update(config.copy(preview = choice.id)) },
                    focusId = choice.id)
            }
            config.preview?.takeIf { id -> observed.none { it.id == id } }?.let {
                BenchmarkChoice(it, true, {}, focusId = it)
            }
        }
        BenchmarkPageId.ROUNDS -> for (value in 1..30) {
            BenchmarkChoice(numbers.number(value), config.rounds == value, { update(config.copy(rounds = value)) }, focusId = value)
        }
        BenchmarkPageId.SEGMENTS -> for (value in 1..20) {
            BenchmarkChoice(numbers.number(value), config.segments == value, { update(config.copy(segments = value)) }, focusId = value)
        }
        BenchmarkPageId.PACE -> for (value in (listOf(0, 250, 500, 1000, 2000, 5000, 10_000) + config.paceMs).distinct().sorted()) {
            BenchmarkChoice(stringResource(R.string.bench_ms, numbers.number(value)), config.paceMs == value,
                { update(config.copy(paceMs = value)) }, focusId = value)
        }
        BenchmarkPageId.ORDER -> for (order in CandidateOrder.entries) {
            BenchmarkChoice(orderLabel(order), config.order == order, { update(config.copy(order = order)) }, focusId = order)
        }
        else -> Unit
    }
}

@Composable
internal fun SettingsIdentity(icon: Int, title: Int, description: Int?, wide: Boolean, parent: Int? = R.string.bench_advanced) {
    if (LocalMobileCompatibility.current) {
        PageTitle(title)
        if (description != null) {
            Spacer(Modifier.height(8.dp))
            BenchmarkNote(stringResource(description))
        }
        return
    }
    if (parent != null) {
        BenchmarkNote(stringResource(R.string.bench_breadcrumb, stringResource(parent)))
        Spacer(Modifier.height(if (wide) 46.dp else 8.dp))
    }
    TvIcon(icon, Modifier.size(if (wide) 126.dp else 48.dp))
    Spacer(Modifier.height(if (wide) 14.dp else 8.dp))
    PageTitle(title)
    if (description != null) {
        Spacer(Modifier.height(8.dp))
        BenchmarkNote(stringResource(description))
    }
}

@Composable
internal fun SetupDone(back: () -> Unit) {
    if (LocalMobilePageBack.current) return
    BenchmarkAction(stringResource(R.string.bench_done), back, Modifier.fillMaxWidth(), focusId = R.string.bench_done, minHeight = 52.dp)
}

@Composable
internal fun BenchmarkFact(label: String, value: String) {
    val colours = LocalPrestoColours.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            Text(label, Modifier.weight(1f), color = colours.secondaryText, style = MaterialTheme.typography.bodyMedium)
            Text(value, Modifier.weight(1.1f), textAlign = TextAlign.End, style = MaterialTheme.typography.bodyMedium)
        }
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(colours.secondaryText.copy(alpha = 0.25f)))
    }
}

@Composable
internal fun benchmarkSeconds(ms: Int): String =
    stringResource(R.string.bench_seconds, benchmarkNumbers().seconds(ms))

@Composable
internal fun programmeUsesChinese(): Boolean = LocalResources.current.configuration.locales[0].language == "zh"

@Composable
internal fun programmeTitle(programme: Programme): String = programme.displayTitle(programmeUsesChinese())

@Composable
private fun previewLabel(config: BenchmarkConfiguration, session: BenchmarkSession): String =
    config.preview?.let { id -> session.previews.firstOrNull { it.id == id && it.programme == config.programme }?.title ?: id }
        ?: stringResource(R.string.bench_automatic)

@Composable
private fun qualityLabel(resolution: Pair<Int, Int>): String =
    stringResource(R.string.bench_resolution, resolution.first, resolution.second)

@Composable
private fun mediaLabel(media: MediaFamilies) = when (media) {
    MediaFamilies.IPV4 -> stringResource(R.string.bench_ip_family, 4)
    MediaFamilies.IPV6 -> stringResource(R.string.bench_ip_family, 6)
    MediaFamilies.BOTH -> stringResource(R.string.bench_both_families)
}

@Composable
internal fun orderLabel(order: CandidateOrder) = stringResource(when (order) {
    CandidateOrder.RANDOM -> R.string.bench_order_random
    CandidateOrder.LISTED -> R.string.bench_order_fixed
    CandidateOrder.ALTERNATING -> R.string.bench_order_rotated
})
