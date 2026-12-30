package io.github.aud_sin.presto.tv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import io.github.aud_sin.presto.tv.BuildConfig
import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.TvResultPanel
import io.github.aud_sin.presto.tv.geoip.GeoIpConsentState

internal enum class SettingsPage(val label: Int) {
    HOME(R.string.nav_settings),
    APPEARANCE(R.string.settings_appearance),
    LANGUAGE(R.string.settings_language),
    PRIVACY(R.string.settings_privacy),
    PRIVACY_POLICY(R.string.settings_privacy_policy),
    ABOUT(R.string.settings_about),
    LICENCES(R.string.settings_licences),
    ABOUT_LICENCES(R.string.settings_licences);

    fun backDestination(): SettingsPage? = when (this) {
        HOME -> null
        ABOUT_LICENCES -> ABOUT
        PRIVACY_POLICY -> PRIVACY
        else -> HOME
    }

    fun initialFocus(preferences: UiPreferences): Any = when (this) {
        HOME -> APPEARANCE.label
        APPEARANCE -> preferences.appearance
        LANGUAGE -> preferences.language
        ABOUT -> LICENCES.label
        PRIVACY -> R.string.settings_privacy_policy
        PRIVACY_POLICY -> 0
        else -> R.string.bench_back
    }
}

@Composable
internal fun SettingsScreen(
    page: SettingsPage,
    preferences: UiPreferences,
    enabled: Boolean,
    geoIpConsent: GeoIpConsentState?,
    geoIpWithdrawalStorageFailed: Boolean,
    changeGeoIp: () -> Unit,
    navigate: (SettingsPage) -> Unit,
    onChange: (UiPreferences) -> Unit,
) {
    val homeFocus = LocalTvPageFocus.current
    val childFocus = remember { SettingsPage.entries.associateWith { TvPageFocus() } }
    val controls = if (page == SettingsPage.HOME) homeFocus else childFocus.getValue(page)
    val states = rememberSaveableStateHolder()
    val parent = page.backDestination()
    val back: () -> Unit = { parent?.let(navigate) }
    BackHandler(enabled = parent != null, onBack = back)

    fun open(next: SettingsPage) {
        controls?.record(next.label)
        childFocus.getValue(next).reset()
        states.removeState(next.name)
        navigate(next)
    }

    key(page) {
        states.SaveableStateProvider(page.name) {
            BenchmarkPage(
                null, null, remember { FocusRequester() }, controls,
                preferredFocus = page.initialFocus(preferences),
                restoreOnEntry = page != SettingsPage.APPEARANCE && page != SettingsPage.PRIVACY_POLICY,
            ) {
                when (page) {
                    SettingsPage.HOME -> SettingsHome(preferences, enabled, ::open)
                    SettingsPage.APPEARANCE -> AppearanceScreen(preferences.appearance, enabled, back) {
                        onChange(preferences.copy(appearance = it))
                    }
                    SettingsPage.LANGUAGE -> LanguageScreen(preferences.language, enabled, back) {
                        onChange(preferences.copy(language = it))
                    }
                    SettingsPage.PRIVACY -> PrivacyScreen(
                        enabled, back, { open(SettingsPage.PRIVACY_POLICY) },
                        geoIpConsent, geoIpWithdrawalStorageFailed, changeGeoIp,
                    )
                    SettingsPage.PRIVACY_POLICY -> PrivacyPolicyScreen(back)
                    SettingsPage.ABOUT -> AboutScreen(back) { open(SettingsPage.ABOUT_LICENCES) }
                    SettingsPage.LICENCES, SettingsPage.ABOUT_LICENCES -> {
                        val resources = LocalResources.current
                        val sections = remember(resources) {
                            resources.openRawResource(R.raw.third_party_licences).bufferedReader()
                                .useLines { lines -> lines.chunked(20).map { it.joinToString("\n") }.toList() }
                        }
                        PageTitle(page.label)
                        TvResultPanel(Modifier.weight(1f).trackTvFocus(R.string.settings_licence_evidence), result = Unit) {
                            SmallResultNote(stringResource(R.string.settings_licence_evidence))
                            Text(stringResource(R.string.settings_licence_online_services),
                                style = MaterialTheme.typography.bodySmall)
                            sections.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                        SettingsExit(back)
                    }
                }
            }
        }
    }
}

private val settingsEntries = listOf(SettingsPage.APPEARANCE, SettingsPage.LANGUAGE, SettingsPage.PRIVACY,
    SettingsPage.ABOUT, SettingsPage.LICENCES)

@Composable
private fun SettingsHome(preferences: UiPreferences, enabled: Boolean, open: (SettingsPage) -> Unit) {
    val colours = LocalPrestoColours.current
    val entries: @Composable (List<SettingsPage>) -> Unit = { items ->
        for (entry in items) {
            val value = when (entry) {
                SettingsPage.APPEARANCE -> stringResource(preferences.appearance.label)
                SettingsPage.LANGUAGE -> stringResource(preferences.language.label)
                else -> null
            }
            PrestoSettingsRow(stringResource(entry.label), value, entry.label, enabled = enabled) { open(entry) }
        }
    }
    if (LocalMobileCompatibility.current) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)) {
            PageTitle(R.string.nav_settings)
            SettingsGroup { entries(settingsEntries.take(2)) }
            SettingsGroup { entries(settingsEntries.drop(2)) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                Image(painterResource(if (colours == DarkColours) R.drawable.presto_logo else R.drawable.presto_logo_light),
                    contentDescription = null, modifier = Modifier.size(22.dp))
                SmallResultNote(stringResource(R.string.settings_app_name) + " · " +
                    stringResource(R.string.settings_version, BuildConfig.VERSION_NAME))
            }
        }
        return
    }
    val identity: @Composable (Modifier, Boolean) -> Unit = { modifier, wide ->
        Column(modifier, horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            TvIcon(R.drawable.ic_settings_gear, Modifier.size(if (wide) 144.dp else 48.dp), tint = colours.text)
            PageTitle(R.string.nav_settings)
            if (wide) Spacer(Modifier.weight(1f))
            Text(stringResource(R.string.settings_app_name), color = colours.secondaryText)
            SmallResultNote(stringResource(R.string.settings_version, BuildConfig.VERSION_NAME))
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        if (maxWidth >= 590.dp * fontScale && maxHeight >= 400.dp * fontScale) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                identity(Modifier.weight(0.52f).fillMaxHeight().padding(top = 56.dp, bottom = 20.dp), true)
                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing, Alignment.CenterVertically)) { entries(settingsEntries) }
            }
        } else {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
                identity(Modifier.fillMaxWidth(), false)
                entries(settingsEntries)
            }
        }
    }
}

@Composable
private fun LanguageScreen(selected: UiLanguage, enabled: Boolean, back: () -> Unit, choose: (UiLanguage) -> Unit) {
    SetupColumns(child = true, centreControls = true, identity = { wide ->
        SetupIdentity(R.drawable.ic_settings_language, R.string.settings_language, null, wide)
    }, controls = {
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            for (language in UiLanguage.entries) {
                PrestoOption(stringResource(language.label), language == selected, { choose(language) },
                    Modifier.trackTvFocus(language, enabled), enabled = enabled)
            }
        }
        SettingsExit(back, done = true)
    })
}

@Composable
private fun PrivacyScreen(
    enabled: Boolean, back: () -> Unit, openPolicy: () -> Unit,
    geoIpConsent: GeoIpConsentState?, geoIpWithdrawalStorageFailed: Boolean, changeGeoIp: () -> Unit,
) {
    val colours = LocalPrestoColours.current
    val scroll = rememberScrollState()
    val identity: @Composable (Boolean) -> Unit = { wide ->
        Column(verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
            TvIcon(R.drawable.ic_settings_privacy, Modifier.size(if (wide) 120.dp else 48.dp), tint = colours.text)
            PageTitle(R.string.settings_privacy)
        }
    }
    val facts: @Composable () -> Unit = {
        val rows = listOf(
            R.string.settings_privacy_telemetry to R.string.settings_privacy_not_collected,
            R.string.settings_privacy_ads to R.string.settings_privacy_none,
            R.string.settings_privacy_reports to R.string.settings_privacy_local,
            R.string.settings_privacy_uploads to R.string.settings_privacy_none,
        )
        for ((label, value) in rows) {
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(label), Modifier.weight(1.2f), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(value), Modifier.weight(0.8f), color = colours.secondaryText, textAlign = TextAlign.End)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(colours.secondaryText.copy(alpha = 0.23f)))
        }
        SmallResultNote(stringResource(R.string.settings_privacy_network))
        SmallResultNote(stringResource(R.string.settings_privacy_export))
        if (geoIpConsent != null) {
            val granted = geoIpConsent == GeoIpConsentState.GRANTED
            PrestoOption(
                stringResource(R.string.settings_geoip_title), granted, changeGeoIp,
                Modifier.trackTvFocus(R.string.settings_geoip_title, enabled),
                description = stringResource(R.string.settings_geoip_description), enabled = enabled, role = Role.Checkbox,
            )
            if (granted) SmallResultNote(stringResource(R.string.settings_geoip_withdrawal))
            if (geoIpWithdrawalStorageFailed) SmallResultNote(stringResource(R.string.settings_geoip_cleanup_failed))
        }
        PrestoSettingsRow(stringResource(R.string.settings_privacy_policy), null, R.string.settings_privacy_policy,
            enabled = enabled, onClick = openPolicy)
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        if (maxWidth >= 610.dp * scale && maxHeight >= 397.dp * scale) {
            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(26.dp)) {
                Box(Modifier.weight(0.64f).fillMaxHeight(), contentAlignment = Alignment.CenterStart) { identity(true) }
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
                    Column(Modifier.weight(1f).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(7.dp)) { facts() }
                    SettingsExit(back)
                }
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing)) {
                Column(Modifier.weight(1f).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    identity(false)
                    facts()
                }
                SettingsExit(back)
            }
        }
    }
}

@Composable
private fun AboutScreen(back: () -> Unit, licences: () -> Unit) {
    val colours = LocalPrestoColours.current
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(TvTokens.rowSpacing, Alignment.CenterVertically)) {
        Image(painterResource(if (colours == DarkColours) R.drawable.presto_logo else R.drawable.presto_logo_light),
            contentDescription = null, modifier = Modifier.size(100.dp))
        PageTitle(R.string.settings_app_name)
        Text(stringResource(R.string.settings_version, BuildConfig.VERSION_NAME), style = MaterialTheme.typography.titleLarge)
        val statements = listOf(
            R.string.settings_about_purpose,
            R.string.settings_about_independent,
            R.string.settings_about_copyright,
            R.string.settings_about_third_party_rights,
        )
        for (text in statements) {
            Text(stringResource(text), color = colours.secondaryText, textAlign = TextAlign.Center,
                style = MaterialTheme.typography.bodyMedium)
        }
        val button = Modifier.widthIn(max = 280.dp).fillMaxWidth()
        BenchmarkAction(stringResource(R.string.settings_licences), licences, button,
            focusId = R.string.settings_licences, minHeight = 54.dp)
        SettingsExit(back, modifier = button)
    }
}

@Composable
internal fun SettingsExit(back: () -> Unit, done: Boolean = false, modifier: Modifier = Modifier) {
    if (LocalMobilePageBack.current) return
    val label = if (done) R.string.bench_finish else R.string.bench_back
    BenchmarkAction(stringResource(label), back, modifier.fillMaxWidth(), focusId = label, minHeight = 54.dp)
}

internal val UiAppearance.label get() = when (this) {
    UiAppearance.LIGHT -> R.string.appearance_light
    UiAppearance.DARK -> R.string.appearance_dark
    UiAppearance.AUTOMATIC -> R.string.appearance_automatic
}

private val UiLanguage.label get() = when (this) {
    UiLanguage.SIMPLIFIED_CHINESE -> R.string.language_simplified_chinese
    UiLanguage.BRITISH_ENGLISH -> R.string.language_english
}
