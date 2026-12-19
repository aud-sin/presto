package io.github.aud_sin.presto.tv.playback

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import io.github.aud_sin.presto.tv.ui.UiPreferences
import io.github.aud_sin.presto.tv.ui.UiPreferencesStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SubtitlePreferenceTest {
    @Test fun preferenceSurvivesStoreReopenAndFallbackDoesNotOverwriteIt() {
        val values = mutableMapOf<String, String>()
        fun store() = UiPreferencesStore(values::get, values::putAll)
        val track = track("old-session", "zho_CN", forced = true)
        assertEquals(SubtitlePreference.Automatic, store().loadSubtitles())
        store().saveSubtitles(track.preference())
        store().save(UiPreferences(), measurementActive = false)
        val preference = store().loadSubtitles()
        assertEquals(track.preference(), preference)
        assertFalse(values.getValue("subtitles").contains("old-session"))
        assertEquals(SubtitleChoice.Automatic, preference.resolve(listOf(track("new", "zh-Hant"))))
        assertEquals(preference, store().loadSubtitles())

        val replacement = track("another-session", "zh-Hans-CN", forced = true)
        assertEquals(replacement, store().loadSubtitles().resolve(listOf(replacement)))
        store().saveSubtitles(SubtitlePreference.Off)
        assertEquals(SubtitleChoice.Off, store().loadSubtitles().resolve(emptyList()))
        store().saveSubtitles(SubtitlePreference.Automatic)
        assertEquals(SubtitleChoice.Automatic, store().loadSubtitles().resolve(listOf(replacement)))
    }

    @Test fun textMatchingUsesLanguageScriptRegionAndRoles() {
        val normal = track("normal", "cmn")
        val forced = track("forced", "cmn", forced = true)
        val sdh = track("sdh", "cmn", roles = C.ROLE_FLAG_TRANSCRIBES_DIALOG or C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND)
        val cc = track("cc", "cmn", mime = MimeTypes.APPLICATION_CEA608)
        val traditional = track("traditional", "zh-TW")
        val simplified = track("simplified", "zh-CN")
        val all = listOf(normal, forced, sdh, cc, traditional, simplified)
        for (option in all) assertEquals(option, option.preference().resolve(all))
        for (option in all) assertEquals(SubtitleChoice.Automatic, option.preference().resolve(all - option))

        val neutral = track("neutral", "en")
        val us = track("us", "en-US")
        val uk = track("uk", "en-GB")
        assertEquals(uk, uk.preference().resolve(listOf(us, neutral, uk)))
        assertEquals(neutral, uk.preference().resolve(listOf(us, neutral)))
        assertEquals(SubtitleChoice.Automatic, uk.preference().resolve(listOf(us)))
    }

    private fun track(id: String, tag: String, forced: Boolean = false, roles: Int = 0,
        mime: String = MimeTypes.TEXT_VTT): SubtitleChoice.Track =
        SubtitleChoice.Track(TrackGroup(id, Format.Builder().setLanguage(tag).setSampleMimeType(mime)
            .setRoleFlags(roles).setSelectionFlags(if (forced) C.SELECTION_FLAG_FORCED else 0).build()), 0)
}
