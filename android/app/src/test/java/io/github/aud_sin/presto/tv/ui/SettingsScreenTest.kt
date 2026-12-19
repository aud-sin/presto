package io.github.aud_sin.presto.tv.ui

import io.github.aud_sin.presto.tv.R
import io.github.aud_sin.presto.tv.geoip.GeoIpConsentState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsScreenTest {
    @Test fun geoIpNoticeRequiresAnUndecidedLaunchOrExplicitSettingsRequest() {
        assertFalse(shouldShowGeoIpNotice(null, skipped = false, requested = false))
        assertTrue(shouldShowGeoIpNotice(GeoIpConsentState.UNDECIDED, skipped = false, requested = false))
        assertFalse(shouldShowGeoIpNotice(GeoIpConsentState.UNDECIDED, skipped = true, requested = false))
        assertFalse(shouldShowGeoIpNotice(GeoIpConsentState.DENIED, skipped = false, requested = false))
        assertTrue(shouldShowGeoIpNotice(GeoIpConsentState.DENIED, skipped = true, requested = true))
        assertFalse(shouldShowGeoIpNotice(GeoIpConsentState.GRANTED, skipped = false, requested = true))
    }

    @Test fun settingsAndAboutKeepSeparateLicenceReturnPaths() {
        val about = SettingsPage.ABOUT_LICENCES.backDestination()
        val root = SettingsPage.LICENCES.backDestination()
        assertEquals(SettingsPage.ABOUT, about)
        assertEquals(SettingsPage.HOME, root)
        assertNull(root?.backDestination())
        val preferences = UiPreferences()
        assertEquals(R.string.settings_appearance, root?.initialFocus(preferences))
        assertEquals(R.string.settings_licences, about?.initialFocus(preferences))

        val focus = TvPageFocus()
        focus.record(SettingsPage.LICENCES.label)
        val requests = mutableListOf<Int>()
        focus.register(SettingsPage.APPEARANCE.label) { requests.add(SettingsPage.APPEARANCE.label) }
        focus.register(SettingsPage.LICENCES.label) { requests.add(SettingsPage.LICENCES.label) }
        assertTrue(focus.restore(root?.initialFocus(preferences)))
        assertEquals(listOf(R.string.settings_licences), requests)
    }

    @Test fun choiceFocusFollowsSavedPreferencesOnEntryAndKeepsItsIdentityOnConfirmation() {
        val persisted = mutableMapOf<String, String>()
        val store = UiPreferencesStore(persisted::get, persisted::putAll)
        val appearance = SettingsPage.APPEARANCE
        val language = SettingsPage.LANGUAGE
        assertEquals(UiAppearance.DARK, appearance.initialFocus(store.load()))
        assertEquals(UiLanguage.SIMPLIFIED_CHINESE, language.initialFocus(store.load()))
        val focus = TvPageFocus()
        focus.record(UiAppearance.LIGHT)
        assertEquals(UiAppearance.DARK, appearance.initialFocus(store.load()))
        assertTrue(store.save(store.load().copy(appearance = UiAppearance.LIGHT), measurementActive = false))
        assertTrue(store.save(store.load().copy(language = UiLanguage.BRITISH_ENGLISH), measurementActive = false))
        assertEquals(UiAppearance.LIGHT, appearance.initialFocus(store.load()))
        assertEquals(UiLanguage.BRITISH_ENGLISH, language.initialFocus(store.load()))
        assertEquals(UiAppearance.LIGHT, focus.previousId)
        assertEquals(SettingsPage.HOME, appearance.backDestination())
        assertEquals(SettingsPage.HOME, language.backDestination())
    }

    @Test fun legacyArtworkPreferenceIsIgnoredAndPrivacyStartsOnThePolicy() {
        val persisted = mutableMapOf("language" to "en-GB", "appearance" to "light", "load_artwork" to "false")
        val store = UiPreferencesStore(persisted::get, persisted::putAll)
        val original = store.load()
        assertEquals(UiPreferences(UiLanguage.BRITISH_ENGLISH, UiAppearance.LIGHT), original)
        persisted["load_artwork"] = "true"
        assertEquals(original, store.load())
        assertEquals(R.string.settings_privacy_policy, SettingsPage.PRIVACY.initialFocus(original))
        assertEquals(SettingsPage.PRIVACY, SettingsPage.PRIVACY_POLICY.backDestination())
    }

    @Test fun packagedNoticeCoversTheDebugRuntimeComponentsAndLicenceTexts() {
        val text = File(checkNotNull(System.getProperty("presto.licences"))).readText()
        val coordinates = text.lineSequence().filter { it.matches(Regex("[a-zA-Z0-9_.-]+:[a-zA-Z0-9_.-]+:[a-zA-Z0-9_.-]+")) }.toList()
        val markers = setOf(
            "androidx.lifecycle:lifecycle-runtime-ktx-android:2.9.4",
            "androidx.lifecycle:lifecycle-viewmodel:2.9.4",
            "androidx.collection:collection-ktx:1.5.0",
            "com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava",
        )
        val runtime = checkNotNull(System.getProperty("presto.runtimeLicenceCoordinates")).split(",").toSet()
        assertTrue(runtime.containsAll(markers))
        assertEquals(runtime - markers, coordinates.toSet())
        assertEquals(coordinates.size, coordinates.distinct().size)
        for (term in listOf("END OF TERMS AND CONDITIONS", "APPENDIX: How to apply the Apache License",
            "AndroidX Media3", "The Guava Authors",
            "Brian Wellington", "QOS.ch", "Stephen Colebourne", "Boost Software License - Version 1.0",
            "Public Suffix List", "Exhibit B", "10.4. Distributing Source Code Form")) {
            assertTrue(term, term in text)
        }
    }
}
