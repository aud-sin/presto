package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.BuildConfig
import java.math.BigDecimal
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsManifestTest {
    private val base = "https://play-edge.itunes.apple.com/redirected/master.m3u8?example=base%2Bvalue".toHttpUrl()

    @Test fun localFixtureReferencesRequireExplicitDebugAdmission() {
        val local = "https://one.checkpoint.test:18443/multipath/entry.m3u8".toHttpUrl()
        val text = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=200000
            video/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=200000
            https://unrelated.test/video/index.m3u8
        """.trimIndent()
        assertTrue(parseHlsManifest(text, local).variants.all { it.uri.effectiveUri == null })
        val fixture = parseHlsManifest(text, local, debugFixtureResource = { it.host == local.host && it.port == local.port })
        assertEquals(local.resolve("video/index.m3u8").takeIf { BuildConfig.DEBUG }, fixture.variants.first().uri.effectiveUri)
        assertNull(fixture.variants.last().uri.effectiveUri)
    }

    @Test fun ordinaryDeclarationsPreserveOrderPrecisionAndCompleteReferences() {
        val model = parseHlsManifest(fixture("master.m3u8.txt"), base)
        val benchmarkRows = masterRenditions(fixture("master.m3u8.txt"), base)
        assertEquals(benchmarkRows.map { it.url }, model.variants.map { it.uri.effectiveUri })
        assertEquals(benchmarkRows.map { it.identity.stableVariant }, model.variants.map { it.stableId.value })

        val extra = parse("""
            #EXT-X-STREAM-INF:RESOLUTION=3840x1606,FRAME-RATE=23.97600,CODECS="hvc1.2.4,ec-3",SUPPLEMENTAL-CODECS="dvh1.08.07/db4h",VIDEO-RANGE=PQ,AVERAGE-BANDWIDTH=25267679,BANDWIDTH=30402792,PATHWAY-ID="ap",STABLE-VARIANT-ID="variant/1+=",AUDIO="main",VIDEO="picture",SUBTITLES="subs",CLOSED-CAPTIONS=NONE
            ../rendition.m3u8?example=video%2Bvalue&step=1&step=2
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="main",NAME="English",URI="?example=audio%2Bvalue"
            #EXT-X-STREAM-INF:BANDWIDTH=30402792
            bare.m3u8
        """)
        val variant = extra.variants.first()
        val track = extra.audio.single()
        assertTrue(variant.ordinal < track.ordinal && track.ordinal < extra.variants.last().ordinal)
        assertEquals(HlsResolution(3840, 1606), variant.resolution.value)
        assertEquals("23.97600", variant.frameRate.raw)
        assertEquals(BigDecimal("23.97600"), variant.frameRate.value)
        assertEquals("variant/1+=", variant.stableId.value)
        assertEquals(listOf("hvc1.2.4", "ec-3"), variant.codecs.value)
        assertEquals(listOf("dvh1.08.07/db4h"), variant.supplementalCodecs.value)
        assertEquals("PQ", variant.videoRange.value)
        assertEquals(25_267_679uL, variant.averageBandwidth.value)
        assertEquals(30_402_792uL, variant.bandwidth.value)
        assertEquals(listOf("ap", "main", "picture", "subs", "NONE"), listOf(variant.pathway.value,
            variant.audioGroup.value, variant.videoGroup.value, variant.subtitlesGroup.value, variant.closedCaptions.value))
        assertEquals(base.host, variant.uri.hostname)
        assertEquals("../rendition.m3u8?example=video%2Bvalue&step=1&step=2", variant.uri.raw)
        assertEquals("https://play-edge.itunes.apple.com/rendition.m3u8?example=video%2Bvalue&step=1&step=2",
            variant.uri.effectiveUri.toString())
        assertEquals("/redirected/master.m3u8", track.uri.effectiveUri?.encodedPath)
        assertEquals("example=audio%2Bvalue", track.uri.effectiveUri?.encodedQuery)
        assertNull(extra.variants.last().uri.effectiveUri?.encodedQuery)
        assertFalse(track.uri.toString().contains("example="))
    }

    @Test fun iFrameDeclarationsStayOrderedAndSeparateFromOrdinaryVariants() {
        val text = """
            #EXTM3U
            #EXT-X-I-FRAME-STREAM-INF:URI="trick.m3u8?example=signed%2Bvalue",BANDWIDTH=18446744073709551615,AVERAGE-BANDWIDTH=12345678999,VIDEO="picture",PATHWAY-ID="ap",STABLE-VARIANT-ID="trick",HDCP-LEVEL=TYPE-0
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="sound",NAME="English"
            #EXT-X-STREAM-INF:BANDWIDTH=212345,RESOLUTION=1920x1080,CODECS="avc1.640029",AUDIO="sound",STABLE-VARIANT-ID="ordinary"
            normal.m3u8
            #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=0,URI="http://play-edge.itunes.apple.com/bad.m3u8"
            #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=18446744073709551616
        """.trimIndent()
        val model = parseHlsManifest(text, base)
        val (first, invalid, incomplete) = model.iFrames
        val ordinary = model.variants.single()

        assertEquals(listOf(first.ordinal, model.audio.single().ordinal, ordinary.ordinal, invalid.ordinal, incomplete.ordinal),
            (model.iFrames.map { it.ordinal } + model.audio.single().ordinal + ordinary.ordinal).sorted())
        assertEquals("trick", first.stableId.value)
        assertEquals("ap", first.pathway.value)
        assertEquals("picture", first.videoGroup.value)
        assertEquals("TYPE-0", first.originalAttributes["HDCP-LEVEL"])
        assertEquals(ULong.MAX_VALUE, first.bandwidth.value)
        assertEquals(12_345_678_999uL, first.averageBandwidth.value)
        assertEquals(base.resolve("trick.m3u8?example=signed%2Bvalue"), first.uri.effectiveUri)
        assertFalse(first.toString().contains("example="))
        assertEquals(HlsAttributeState.INVALID, invalid.uri.state)
        assertEquals(HlsAttributeState.INVALID, invalid.bandwidth.state)
        assertEquals(HlsAttributeState.MISSING, incomplete.uri.state)
        assertEquals(HlsAttributeState.MISSING, incomplete.averageBandwidth.state)
        assertEquals("18446744073709551616", incomplete.bandwidth.raw)
        assertEquals(HlsAttributeState.INVALID, incomplete.bandwidth.state)
        assertEquals(listOf(ordinary), model.logicalVideos.single().declarations)
        assertEquals(ordinary.uri.effectiveUri, masterRenditions(text, base).single().url)
    }

    @Test fun videoIdentityRequiresResourceEvidenceAndHandlesExplicitConflicts() {
        val model = parse("""
            #EXT-X-STREAM-INF:RESOLUTION=1920x800,FRAME-RATE=24.000,CODECS="hvc1.2.4,ec-3",BANDWIDTH=1000,AVERAGE-BANDWIDTH=10,STABLE-VARIANT-ID="video",PATHWAY-ID="ap",AUDIO="main"
            https://vod-ap-aoc.tv.apple.com/a/video.m3u8?example=first
            #EXT-X-STREAM-INF:RESOLUTION=1920x800,FRAME-RATE=24,CODECS="mp4a.40.2,hvc1.2.4",BANDWIDTH=9000,AVERAGE-BANDWIDTH=20,STABLE-VARIANT-ID="video",PATHWAY-ID="fa",AUDIO="stereo"
            https://vod-fa-aoc.tv.apple.com/a/video.m3u8?example=first
            #EXT-X-STREAM-INF:RESOLUTION=1920x800,FRAME-RATE=24,BANDWIDTH=2000,AVERAGE-BANDWIDTH=10,STABLE-VARIANT-ID="video",PATHWAY-ID="ap"
            https://vod-ap-aoc.tv.apple.com/a/video.m3u8?example=first
            #EXT-X-STREAM-INF:RESOLUTION=1920x800,FRAME-RATE=60,BANDWIDTH=1000,STABLE-VARIANT-ID="video",PATHWAY-ID="ap"
            https://vod-ap-aoc.tv.apple.com/a/video.m3u8?example=first
            #EXT-X-STREAM-INF:RESOLUTION=1920x800,FRAME-RATE=24,BANDWIDTH=1000,STABLE-VARIANT-ID="other",PATHWAY-ID="ap"
            https://vod-ap-aoc.tv.apple.com/a/video.m3u8?example=first
            #EXT-X-STREAM-INF:RESOLUTION=1920x800,FRAME-RATE=24,BANDWIDTH=1000,STABLE-VARIANT-ID="video",PATHWAY-ID="fa"
            https://vod-fa-aoc.tv.apple.com/different/video.m3u8?example=first
            #EXT-X-STREAM-INF:RESOLUTION=1920x800,FRAME-RATE=24,BANDWIDTH=1000,STABLE-VARIANT-ID="video",PATHWAY-ID="fa"
            https://vod-fa-aoc.tv.apple.com/a/video.m3u8?example=other
            #EXT-X-STREAM-INF:RESOLUTION=1920x800,BANDWIDTH=1000
            same.m3u8?example=one
            #EXT-X-STREAM-INF:RESOLUTION=1920x800,BANDWIDTH=7000
            ./same.m3u8?example=one
            #EXT-X-STREAM-INF:RESOLUTION=1920x800,BANDWIDTH=1000
            same.m3u8?example=two
        """)
        val indices = model.logicalVideos.map { video -> video.declarations.map(model.variants::indexOf) }
        assertEquals(listOf(listOf(0, 1, 2), listOf(3), listOf(4), listOf(5), listOf(6), listOf(7, 8), listOf(9)), indices)
        val video = model.logicalVideos.first()
        assertEquals(HlsDeclaredAverage(HlsAverageEvidence.UNKNOWN), video.declaredAverage())
        assertEquals(HlsDeclaredAverage(HlsAverageEvidence.UNIQUE, 20u), video.declaredAverage(listOf(model.variants[1])))
        assertEquals(HlsDeclaredAverage(HlsAverageEvidence.COMMON, 10u), video.declaredAverage(listOf(model.variants[0], model.variants[2])))
        assertEquals(HlsDeclaredAverage(HlsAverageEvidence.UNKNOWN), model.logicalVideos[5].declaredAverage())
    }

    @Test fun incompleteDeclarationKeepsItsAmbiguityBetweenDistinctVideoIdentities() {
        val model = parse("""
            #EXT-X-STREAM-INF:RESOLUTION=1920x1080,BANDWIDTH=1000,FRAME-RATE=24
            video.m3u8
            #EXT-X-STREAM-INF:RESOLUTION=1920x1080,BANDWIDTH=2000,FRAME-RATE=60
            video.m3u8
            #EXT-X-STREAM-INF:RESOLUTION=1920x1080,BANDWIDTH=3000
            video.m3u8
        """)
        val (first, second, unresolved) = model.logicalVideos

        assertEquals(model.variants.map(::listOf), model.logicalVideos.map { it.declarations })
        assertNotNull(first.identity)
        assertNotNull(second.identity)
        assertFalse(first.ambiguous || second.ambiguous)
        assertTrue(unresolved.ambiguous)
        assertNull(unresolved.identity)
    }

    @Test fun audioIdentityPreservesRolesFormatsAndTwoWayGroupAssociations() {
        val model = parse("""
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="main-ap",STABLE-RENDITION-ID="original",NAME="English",LANGUAGE="en-GB",ASSOC-LANGUAGE="en-US",DEFAULT=YES,AUTOSELECT=YES,CHARACTERISTICS="com.apple.amp.tv.is-default,public.original-content",CHANNELS="16/JOC",URI="https://vod-ap-aoc.tv.apple.com/audio.m3u8?example=one",PATHWAY-ID="ap"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="main-fa",STABLE-RENDITION-ID="original",NAME="English",LANGUAGE="en-GB",ASSOC-LANGUAGE="en-US",DEFAULT=NO,AUTOSELECT=YES,CHARACTERISTICS="public.original-content",CHANNELS="16/JOC",URI="https://vod-fa-aoc.tv.apple.com/audio.m3u8?example=one",PATHWAY-ID="ap"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="main-ap",STABLE-RENDITION-ID="original",NAME="English AD",LANGUAGE="en-GB",DEFAULT=NO,AUTOSELECT=YES,CHARACTERISTICS="public.accessibility.describes-video",CHANNELS="16/JOC",URI="https://vod-ap-aoc.tv.apple.com/audio.m3u8?example=one"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="stereo",STABLE-RENDITION-ID="original",NAME="English",LANGUAGE="en-GB",ASSOC-LANGUAGE="en-US",CHARACTERISTICS="public.original-content",CHANNELS="16/JOC",URI="https://vod-ap-aoc.tv.apple.com/audio.m3u8?example=one"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="mux",NAME="English",LANGUAGE="en",DEFAULT=YES,AUTOSELECT=YES,CHANNELS="6"
            #EXT-X-STREAM-INF:RESOLUTION=1920x800,CODECS="hvc1.2.4,ec-3",BANDWIDTH=1000,STABLE-VARIANT-ID="v",PATHWAY-ID="ap",AUDIO="main-ap"
            https://vod-ap-aoc.tv.apple.com/video.m3u8
            #EXT-X-STREAM-INF:RESOLUTION=1920x800,CODECS="hvc1.2.4,ec-3",BANDWIDTH=2000,STABLE-VARIANT-ID="v",PATHWAY-ID="fa",AUDIO="main-fa"
            https://vod-fa-aoc.tv.apple.com/video.m3u8
            #EXT-X-STREAM-INF:RESOLUTION=1280x532,CODECS="hvc1.2.4,mp4a.40.2",BANDWIDTH=1000,AUDIO="stereo"
            other.m3u8
            #EXT-X-STREAM-INF:RESOLUTION=640x266,CODECS="hvc1.2.4,ec-3",BANDWIDTH=1000,AUDIO="mux"
            muxed.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1000,AUDIO="missing"
            absent.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1000
            unspecified.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=1000,AUDIO=""
            invalid.m3u8
        """)
        val (original, alternate, ad, differentCodec, muxed) = model.audio
        assertEquals("main-ap", original.group.value)
        assertEquals("original", original.stableId.value)
        assertEquals("English", original.name.value)
        assertEquals("en-GB", original.language.value)
        assertEquals("en-US", original.associatedLanguage.value)
        assertEquals(true, original.default.value)
        assertEquals(true, original.autoselect.value)
        assertEquals(listOf("com.apple.amp.tv.is-default", "public.original-content"), original.characteristics.value)
        assertEquals(HlsChannels(16, listOf("JOC"), emptyList()), original.channels.value)
        assertEquals("ec-3", model.declaredCodec(original))
        assertEquals("mp4a.40.2", model.declaredCodec(differentCodec))
        assertTrue(original.declaresOriginal && original.declaresJoc)
        assertTrue(ad.declaresAudioDescription)
        assertFalse(muxed.declaresOriginal || muxed.declaresAudioDescription || muxed.declaresJoc)
        assertEquals("ec-3", model.declaredCodec(muxed))
        assertEquals(HlsAttributeState.MISSING, muxed.uri.state)

        val audio = model.logicalAudio.first()
        assertEquals(listOf(original, alternate), audio.declarations)
        assertEquals(listOf(listOf(original, alternate), listOf(ad), listOf(differentCodec), listOf(muxed)),
            model.logicalAudio.map { it.declarations })
        assertEquals(listOf(model.variants.first()), model.variantsFor(original))
        assertEquals(listOf(model.variants[1]), model.variantsFor(alternate))
        assertEquals(listOf(model.logicalVideos.first()), model.compatibleVideo(audio))
        assertEquals(model.logicalAudio.take(2), model.compatibleAudio(model.logicalVideos.first()))
        assertEquals(listOf(muxed), (model.audioFor(model.variants[3]) as HlsAudioAssociation.Declared).declarations)
        assertSame(HlsAudioAssociation.Unknown, model.audioFor(model.variants[4]))
        assertSame(HlsAudioAssociation.Unspecified, model.audioFor(model.variants[5]))
        assertSame(HlsAudioAssociation.Unknown, model.audioFor(model.variants[6]))
    }

    @Test fun missingGroupCodecEvidenceDoesNotHideAnExplicitAudioConflict() {
        val model = parse("""
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="surround",NAME="English",LANGUAGE="en-GB",STABLE-RENDITION-ID="audio",URI="shared-audio.m3u8"
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="stereo",NAME="English",LANGUAGE="en-GB",STABLE-RENDITION-ID="audio",URI="shared-audio.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=1000,CODECS="hvc1.2.4,ec-3",AUDIO="surround"
            first.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000,AUDIO="surround"
            second.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3000,CODECS="hvc1.2.4,mp4a.40.2",AUDIO="stereo"
            third.m3u8
        """)

        assertEquals(listOf(listOf(model.audio[0]), listOf(model.audio[1])), model.logicalAudio.map { it.declarations })
        assertEquals("ec-3", model.declaredCodec(model.audio[0]))
        assertEquals("mp4a.40.2", model.declaredCodec(model.audio[1]))
    }

    @Test fun missingInvalidAndUnknownEvidenceStaysVisibleWithoutFallbackValues() {
        val model = parse("""
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="g",NAME="Mystery",LANGUAGE="und",ASSOC-LANGUAGE="en_GB",DEFAULT=MAYBE,CHANNELS="0"
            #EXT-X-STREAM-INF:RESOLUTION=640xx360,FRAME-RATE=1e2,CODECS="avc1.64001f,future",AVERAGE-BANDWIDTH=0,BANDWIDTH=74000,VIDEO-RANGE=FUTURE,STABLE-VARIANT-ID="",AUDIO="g"
            bad.m3u8?example=good
            #EXT-X-STREAM-INF:BANDWIDTH=18446744073709551616,AVERAGE-BANDWIDTH=18446744073709551615
            http://play-edge.itunes.apple.com/future.m3u8
        """)
        val variant = model.variants.first()
        val track = model.audio.single()
        assertEquals(HlsAttributeState.INVALID, variant.stableId.state)
        assertEquals("640xx360", variant.resolution.raw)
        assertEquals(HlsAttributeState.INVALID, variant.resolution.state)
        assertEquals(HlsAttributeState.INVALID, variant.frameRate.state)
        assertEquals(HlsAttributeState.UNKNOWN, variant.videoRange.state)
        assertEquals("FUTURE", variant.videoRange.raw)
        assertEquals(listOf("avc1.64001f", "future"), variant.codecs.value)
        assertEquals(HlsAttributeState.MISSING, variant.supplementalCodecs.state)
        assertEquals(HlsAttributeState.INVALID, variant.averageBandwidth.state)
        assertEquals(74_000uL, variant.bandwidth.value)
        assertEquals(HlsDeclaredAverage(HlsAverageEvidence.UNKNOWN), model.logicalVideos.first().declaredAverage())
        assertEquals(HlsAttributeState.INVALID, model.variants.last().bandwidth.state)
        assertEquals(ULong.MAX_VALUE, model.variants.last().averageBandwidth.value)
        assertEquals(HlsAttributeState.INVALID, model.variants.last().uri.state)
        assertEquals(HlsAttributeState.UNKNOWN, track.language.state)
        assertEquals("und", track.language.raw)
        assertEquals(HlsAttributeState.INVALID, track.associatedLanguage.state)
        assertEquals(HlsAttributeState.INVALID, track.default.state)
        assertEquals(HlsAttributeState.MISSING, track.autoselect.state)
        assertEquals(HlsAttributeState.INVALID, track.channels.state)
        assertNull(model.declaredCodec(track))
    }

    private fun parse(body: String) = parseHlsManifest("#EXTM3U\n" + body.trimIndent(), base)
}
