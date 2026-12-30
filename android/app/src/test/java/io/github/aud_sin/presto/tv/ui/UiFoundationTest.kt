package io.github.aud_sin.presto.tv.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiFoundationTest {
    @Test fun phonePosterWallAdaptsToAvailableWidth() {
        assertEquals(2, mobilePosterColumns(280f))
        assertEquals(3, mobilePosterColumns(312f))
        assertEquals(3, mobilePosterColumns(320f))
        assertEquals(3, mobilePosterColumns(370f))
        assertEquals(5, mobilePosterColumns(620f))
        assertEquals(8, mobilePosterColumns(1200f))
    }

    @Test fun phoneGuttersKeepThreePostersAcrossCommonPortraitWidths() {
        for (width in 344..430) {
            val available = width - 2 * 16f
            val count = mobilePosterColumns(available)
            assertEquals(3, count)
            assertTrue((available - (count - 1) * MobilePosterGap) / count >= 96f)
        }
        assertEquals(2, mobilePosterColumns(320 - 32f))
        assertEquals(7, mobilePosterColumns(800 - 32f))
    }

    @Test fun phoneValueWrapsAsSoonAsTheGapWouldDisappear() {
        assertTrue(mobilePairFits(260, 120, 128, 12))
        assertFalse(mobilePairFits(259, 120, 128, 12))
        assertFalse(mobilePairFits(260, 120, 260, 12))
    }

    @Test fun mobileCanSelectFromCollapsedRailWhileRespectingMeasurementLock() {
        val current = Destination.BENCHMARK
        val target = Destination.SETTINGS
        assertEquals(target, drawerExit(false, target, current, false, allowCollapsedSelection = true))
        assertEquals(current, drawerExit(false, target, current, true, allowCollapsedSelection = true))
        assertNull(drawerExit(false, null, current, false, allowCollapsedSelection = true))
        assertNull(drawerExit(false, target, current, false))
    }

    @Test
    fun missingOrUnknownPreferencesUseSimplifiedChineseAndDark() {
        val settings = mutableMapOf<String, String>()
        val store = store(settings)
        assertEquals(UiPreferences(UiLanguage.SIMPLIFIED_CHINESE, UiAppearance.DARK), store.load())
        settings.putAll(mapOf("language" to "en-US", "appearance" to "other"))
        assertEquals("zh-CN", store.load().language.locale.toLanguageTag())
        assertEquals(UiAppearance.DARK, store.load().appearance)
    }

    @Test
    fun preferencesRoundTripThroughStableKeysAcrossStoreInstances() {
        val settings = mutableMapOf<String, String>()
        val tags = listOf("zh-CN", "en-GB")
        assertEquals(tags, UiLanguage.entries.map { it.locale.toLanguageTag() })
        for (language in UiLanguage.entries) {
            for (appearance in UiAppearance.entries) {
                val choice = UiPreferences(language, appearance)
                assertTrue(store(settings).save(choice, measurementActive = false))
                assertEquals(choice, store(settings).load())
                assertEquals(language.locale.toLanguageTag(), settings["language"])
            }
        }
        assertEquals("automatic", settings["appearance"])
    }

    @Test
    fun neitherPreferenceIsWrittenDuringActiveMeasurement() {
        val settings = mutableMapOf("language" to "en-GB", "appearance" to "light")
        val store = store(settings)
        assertFalse(store.save(UiPreferences(), measurementActive = true))
        assertEquals(UiPreferences(UiLanguage.BRITISH_ENGLISH, UiAppearance.LIGHT), store.load())
    }

    @Test
    fun automaticUsesSystemWhileExplicitChoicesOverrideIt() {
        assertTrue(UiAppearance.DARK.isDark(systemDark = false))
        assertTrue(UiAppearance.DARK.isDark(systemDark = true))
        assertFalse(UiAppearance.LIGHT.isDark(systemDark = false))
        assertFalse(UiAppearance.LIGHT.isDark(systemDark = true))
        assertFalse(UiAppearance.AUTOMATIC.isDark(systemDark = false))
        assertTrue(UiAppearance.AUTOMATIC.isDark(systemDark = true))
    }

    @Test
    fun unconfirmedFocusLeavesTheCurrentDestinationAsTheReturnTarget() {
        for (current in Destination.entries) {
            assertEquals(current, drawerExit(true, null, current, false))
            assertNull(drawerExit(false, null, current, false))
        }
    }

    @Test
    fun onlyConfirmationInAnOpenUnlockedDrawerChangesDestination() {
        val current = Destination.BENCHMARK
        val focused = Destination.SETTINGS
        assertEquals(focused, drawerExit(true, focused, current, false))
        assertEquals(current, drawerExit(true, focused, current, true))
        assertEquals(current, drawerExit(true, null, current, true))
        assertNull(drawerExit(false, focused, current, false))
    }

    @Test
    fun bothPalettesMeetMinimumTextContrast() {
        for (colours in listOf(DarkColours, LightColours)) {
            for (surface in listOf(colours.background, colours.surface)) {
                for (text in listOf(colours.text, colours.secondaryText, colours.warning, colours.error, colours.success)) {
                    assertContrast(text, surface)
                }
            }
            assertContrast(colours.onAccent, colours.accent)
        }
    }

    @Test
    fun neutralActionButtonsMeetMinimumTextContrastInBothAppearances() {
        for (colours in listOf(DarkColours, LightColours)) {
            assertContrast(colours.text, colours.control)
            assertContrast(colours.onFocus, colours.focus)
            for (focused in listOf(false, true)) {
                val surface = if (focused) colours.focus else colours.control
                assertContrast(colours.secondaryControlText(focused), surface)
                for (selected in listOf(false, true)) {
                    assertContrast(colours.choiceMark(selected, focused, enabled = true), surface, minimum = 3f)
                }
            }
            assertContrast(colours.secondaryControlText(focused = false, enabled = false), colours.control)
        }
        assertEquals(Color.White, LightColours.focus)
        assertEquals(LightColours.text, LightColours.onFocus)
    }

    private fun store(settings: MutableMap<String, String>) = UiPreferencesStore(settings::get, settings::putAll)

    private fun assertContrast(foreground: Color, background: Color, minimum: Float = 4.5f) {
        val first = foreground.luminance()
        val second = background.luminance()
        val ratio = (maxOf(first, second) + 0.05f) / (minOf(first, second) + 0.05f)
        assertTrue("Expected at least $minimum:1 for $foreground on $background, got $ratio", ratio >= minimum)
    }
}
