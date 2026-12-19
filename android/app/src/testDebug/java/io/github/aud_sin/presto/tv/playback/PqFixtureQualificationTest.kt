package io.github.aud_sin.presto.tv.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsRedundantGroup
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import io.github.aud_sin.presto.tv.measurement.parseHlsManifest
import io.github.aud_sin.presto.tv.measurement.parseIpv4
import io.github.aud_sin.presto.tv.playback.setup.At2Capabilities
import io.github.aud_sin.presto.tv.playback.setup.At2Compatibility
import io.github.aud_sin.presto.tv.playback.setup.At2Initialisation
import io.github.aud_sin.presto.tv.playback.setup.AutomaticSetupVideo
import io.github.aud_sin.presto.tv.playback.setup.ExactSetupAudio
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence
import io.github.aud_sin.presto.tv.playback.setup.SetupMediaValidity
import io.github.aud_sin.presto.tv.playback.setup.assessPlaybackCompatibility
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class PqFixtureQualificationTest {
    @Test fun liveProvenanceIsOptInToOneNamedControlledAuthority() {
        val fields = "umc.cmc.programme umc.cmc.preview 120 current-network-dns"
        val id = "92b68d22-1154-4f8f-8599-95fda351a2c9"
        assertNull(ControlledPlaybackAuthority.read(fields, 100).provenanceAttempt)
        assertEquals(id, ControlledPlaybackAuthority.read("$fields live-pq:$id", 100).provenanceAttempt)
        assertThrows(IllegalArgumentException::class.java) {
            ControlledPlaybackAuthority.read("$fields live-pq:not-an-attempt", 100)
        }
    }

    @Test fun mixedMasterReceivesAllDeclarationsForACollapsedNativeVideoKey() {
        val first = masterText.substringBefore("pattern/index.m3u8").lineSequence()
            .last { it.startsWith("#EXT-X-STREAM-INF") }
        val repeated = first.replace("AUDIO=\"tone\"", "AUDIO=\"other\"")
        val mixed = masterText.replace("pattern/index.m3u8\n",
            "pattern/index.m3u8\n$repeated\npattern/index.m3u8\n")
        fun receipt(text: String): PreparedHlsMaster {
            val material = SetupMaterialEvidence(master, parseHlsManifest(text, master), text)
            var prepared: PreparedHlsMaster? = null
            InlineSteeringPayloads().use { payloads ->
                InlineSteeringPlaylistParsers(payloads) { captured, original, adapted ->
                    prepared = PreparedHlsMaster.receive(material, captured, original, adapted)
                }.createPlaylistParser().parse(Uri.parse(master.toString()), text.byteInputStream())
            }
            return requireNotNull(prepared)
        }
        val duplicateKey = StreamKey(0, 0)
        val prepared = receipt(mixed)
        assertNull(prepared.variantOrigin(duplicateKey))
        val origin = requireNotNull(prepared.variantOriginWithAliases(duplicateKey))
        assertEquals(listOf("pattern/index.m3u8", "pattern/index.m3u8"), origin.declarations.map { it.raw })
        assertNull(receipt(mixed.replace(repeated, repeated.replace("pattern\"", "different\"")))
            .variantOriginWithAliases(duplicateKey))
    }

    @Test fun firstLoadErrorClosesPqAdmissionAndRejectsRetryAndBothFallbackTypes() {
        val candidates = LoadErrorHandlingPolicy.FallbackOptions(2, 0, 2, 0)
        for (role in listOf(C.DATA_TYPE_MANIFEST, C.DATA_TYPE_MEDIA, C.DATA_TYPE_MEDIA_INITIALIZATION)) {
            val error = LoadErrorHandlingPolicy.LoadErrorInfo(
                LoadEventInfo(1, DataSpec(Uri.parse(master.toString())), 0), MediaLoadData(role), IOException(), 1)
            for (fallbackFirst in listOf(false, true)) {
                val admission = freshAdmission()
                val failures = mutableListOf<LoadErrorHandlingPolicy.LoadErrorInfo>()
                val policy = PqFailFastLoadPolicy { failure ->
                    if (admission.reportPqLoadFailure()) failures += failure
                }
                if (fallbackFirst) assertNull(policy.getFallbackSelectionFor(candidates, error))
                else assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(error))
                assertEquals(0L, admission.cutOffAt())
                assertThrows(IOException::class.java) { admission.register(master, true) }
                assertNull(policy.getFallbackSelectionFor(candidates, error))
                assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(error))
                assertEquals(listOf(error), failures)
            }
        }
    }

    @Test fun transportRefusesASecondConnectOrHttpExchangeOnTheSamePqCall() {
        val peer = requireNotNull(parseIpv4("192.168.1.20"))
        val address = InetSocketAddress(peer, 443)
        freshAdmission().register(master, true).also { permit ->
            permit.connect(address)
            permit.connectFinished(false)
            assertThrows(IOException::class.java) { permit.connect(address) }
        }
        freshAdmission().register(master, true).also { permit ->
            permit.exchange(master)
            assertThrows(IOException::class.java) { permit.exchange(master) }
        }
    }

    private fun freshAdmission() = CheckpointAdmission(CheckpointScenario.BASIC, requireNotNull(parseIpv4("192.168.1.20")),
        24, 2 * 1024 * 1024, 25_000, clock = { 0L }, pq = PqFixtureRoute(mapOf(master.encodedPath to 600L))) { _, _, _ -> }

    @Test fun actualParserPreservesTheFixtureMembersWithEqualNativeGroupFormats() = runBlocking {
        val text = System.getenv("PRESTO_PQ_FIXTURE")?.let { File(it, "master.m3u8").readText() } ?: masterText
        val original = parseHlsManifest(text, master)
        val material = SetupMaterialEvidence(master, original, text)
        var receipt: PreparedHlsMaster? = null
        val parsed = InlineSteeringPayloads().use { payloads ->
            InlineSteeringPlaylistParsers(payloads) { captured, raw, adapted ->
                receipt = PreparedHlsMaster.receive(material, captured, raw, adapted)
            }.createPlaylistParser().parse(Uri.parse(master.toString()), text.byteInputStream()) as HlsMultivariantPlaylist
        }
        val factory = HlsRedundantGroup.Factory(parsed)
        val variants = factory.createVariantRedundantGroupList()
        val audios = factory.createRenditionRedundantGroupList(HlsRedundantGroup.AUDIO_RENDITION)
        val prepared = requireNotNull(receipt)
        assertSame(parsed, prepared.adapted)
        assertTrue(prepared.supportsChunklessMembers(variants, audios))
        assertEquals(listOf(listOf(0), listOf(1)), variants.map { it.indicesInMultivariantPlaylist })
        assertEquals(variants[0].groupKey.format, variants[1].groupKey.format)
        val first = requireNotNull(prepared.variantOrigin(StreamKey(0, 0)))
        val second = requireNotNull(prepared.variantOrigin(StreamKey(0, 1)))
        assertNotSame(first.identity, second.identity)
        assertEquals(listOf("pattern/index.m3u8", "alternate/index.m3u8"), listOf(first.reference.raw, second.reference.raw))
        val audio = requireNotNull(prepared.audioOrigin(StreamKey(1, audios.single().indicesInMultivariantPlaylist.single())))
        val compatibility = assessPlaybackCompatibility(text, original) { video, sound ->
            At2Capabilities(video.associateWith { At2Compatibility.SUPPORTED }, sound.associateWith { At2Compatibility.SUPPORTED })
        }
        val exact = compatibility.initialAudio() as At2Initialisation.ExactRequest
        assertSame(audio.identity, exact.identity)
        val options = compatibility.options(AutomaticSetupVideo, ExactSetupAudio(exact.identity))
        assertEquals(SetupMediaValidity.SUPPORTED, options.validity)
        assertEquals(2, options.video.size)
        assertEquals(1, options.audio.size)
    }

    @Test fun admissionPinsTheLocalPeerAndRejectsOtherOriginsAndUnlistedObjects() {
        val peer = requireNotNull(parseIpv4("192.168.1.20"))
        fun admission() = CheckpointAdmission(CheckpointScenario.BASIC, peer, 24, 2 * 1024 * 1024, 25_000,
            clock = { 0L }, pq = PqFixtureRoute(mapOf(master.encodedPath to 600L))) { _, _, _ -> }
        val allowed = admission()
        assertEquals(listOf(peer), allowed.resolve(PQ_HOST).addresses)
        allowed.register(master, false).also { it.connect(InetSocketAddress(peer, 443)); it.connectFinished(true); it.finish() }
        assertThrows(IOException::class.java) { admission().register(master.newBuilder().encodedPath("/basic/entry.m3u8").build(), false) }
        assertThrows(IOException::class.java) { admission().register(master.newBuilder().port(18443).build(), false) }
        assertThrows(IOException::class.java) { admission().register(master.newBuilder().host("other.apple.com").build(), false) }
        assertThrows(IOException::class.java) { admission().register(master.newBuilder().query("extra=1").build(), false) }
        assertThrows(IOException::class.java) {
            admission().register(master, false).connect(InetSocketAddress(requireNotNull(parseIpv4("192.168.1.21")), 443))
        }
    }

    private val master = "https://$PQ_HOST/$PQ_VERSION/master.m3u8".toHttpUrl()
    private val masterText = """
        #EXTM3U
        #EXT-X-VERSION:7
        #EXT-X-INDEPENDENT-SEGMENTS
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="tone",NAME="Fixture tone",LANGUAGE="en-GB",DEFAULT=YES,AUTOSELECT=YES,CHANNELS="2",SAMPLE-RATE=48000,STABLE-RENDITION-ID="tone",URI="audio/index.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=600000,CODECS="avc1.42C01E,mp4a.40.2",RESOLUTION=640x288,FRAME-RATE=24.000,VIDEO-RANGE=SDR,STABLE-VARIANT-ID="pattern",AUDIO="tone"
        pattern/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=600000,CODECS="avc1.42C01E,mp4a.40.2",RESOLUTION=640x288,FRAME-RATE=24.000,VIDEO-RANGE=SDR,STABLE-VARIANT-ID="alternate",AUDIO="tone"
        alternate/index.m3u8
    """.trimIndent() + "\n"
}
