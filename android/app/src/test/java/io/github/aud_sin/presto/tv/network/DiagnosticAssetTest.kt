package io.github.aud_sin.presto.tv.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticAssetTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun readsTheDebugPlaylistWithoutRewritingTheQuery() {
        val url = "https://vod-ap-aoc.tv.apple.com/public.m3u8?example=one%2Btwo"
        files.newFile("presto-diagnostic.url").writeText("$url\n")
        assertEquals(url, diagnosticAsset(files.root, debuggable = true).toString())
        assertEquals("devstreaming-cdn.apple.com", diagnosticAsset(files.root, debuggable = false)?.host)
    }

    @Test fun rejectsAnInvalidOverrideWithoutFallingBackToTheExample() {
        files.newFile("presto-diagnostic.url").writeText("https://example.com/public.m3u8")
        assertNull(diagnosticAsset(files.root, debuggable = true))
        assertNull(trailerPlaylist("http://vod-ap-aoc.tv.apple.com/public.m3u8"))
        assertNull(trailerPlaylist("https://vod-ap-aoc.tv.apple.com:8443/public.m3u8"))
        assertNull(trailerPlaylist("https://user@vod-ap-aoc.tv.apple.com/public.m3u8"))
    }
}
