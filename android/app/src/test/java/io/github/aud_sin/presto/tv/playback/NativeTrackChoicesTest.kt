package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.measurement.parseHlsManifest
import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import io.github.aud_sin.presto.tv.playback.setup.AutomaticSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.PlaybackMediaPolicy
import io.github.aud_sin.presto.tv.playback.setup.ExactSetupAudio
import io.github.aud_sin.presto.tv.playback.setup.FixedSetupVideo
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeTrackChoicesTest {
    private val original = "public.original-content"
    private val description = "public.accessibility.describes-video"

    @Test fun ordinaryPlayStartsWithNativeAutomaticVideoAndAudio() {
        assertEquals(AutomaticSetupVideo, PlaybackMediaPolicy.NativeDefault.video)
        assertNull(PlaybackMediaPolicy.NativeDefault.audio)
    }

    @Test fun onlyUnambiguousOrdinaryOriginalLanguageIsPreferred() {
        assertEquals("fr-CA", language(row("fr-CA", original), row("en", "default"),
            row("en", "$original,$description"), row("fr-CA", original)))
        assertNull(language(row("fr", original), row("en", original)))
        assertNull(language(row("en", "$original,$description"), row("fr", "default")))
        assertNull(language(row("und", original), row("en", original)))
    }

    @Test fun manualPairRespectsDeclaredAssociationsWithoutRequiringAnExactInitialPair() {
        val manifest = parseHlsManifest("""
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="one",NAME="One",LANGUAGE="en",URI="one-audio.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="two",NAME="Two",LANGUAGE="fr",URI="two-audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=200000,CODECS="avc1.42C01E,mp4a.40.2",AUDIO="one"
            one.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=150000,CODECS="avc1.42C01E,mp4a.40.2",AUDIO="two"
            two.m3u8
        """.trimIndent(), "https://fixture.apple.com/master.m3u8".toHttpUrl())
        val video = FixedSetupVideo(requireNotNull(manifest.logicalVideos.first().identity))
        val first = ExactSetupAudio(requireNotNull(manifest.logicalAudio.first().identity))
        val second = ExactSetupAudio(requireNotNull(manifest.logicalAudio.last().identity))
        val compatibility = NativeOverrideCompatibility(manifest)
        assertTrue(compatibility.allows(PlaybackMediaPolicy(video, first)))
        assertFalse(compatibility.allows(PlaybackMediaPolicy(video, second)))
        assertTrue(compatibility.allows(PlaybackMediaPolicy(video, null)))
        assertTrue(compatibility.allows(PlaybackMediaPolicy(AutomaticSetupVideo, second)))
        assertTrue(compatibility.allows(PlaybackMediaPolicy(video, ExactSetupAudio(HlsLogicalIdentity()))))
        assertTrue(compatibility.allows(PlaybackMediaPolicy(FixedSetupVideo(HlsLogicalIdentity()), second)))
    }

    private fun language(vararg rows: String): String? = preferredOriginalAudioLanguage(
        parseHlsManifest("#EXTM3U\n" + rows.joinToString("\n"), "https://fixture.apple.com/master.m3u8".toHttpUrl()),
    )

    private fun row(language: String, role: String) =
        "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"$language\",LANGUAGE=\"$language\",CHARACTERISTICS=\"$role\",URI=\"$language.m3u8\""
}
