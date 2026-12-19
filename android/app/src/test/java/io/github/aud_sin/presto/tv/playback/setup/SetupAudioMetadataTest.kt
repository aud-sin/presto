package io.github.aud_sin.presto.tv.playback.setup

import androidx.media3.common.Format
import io.github.aud_sin.presto.tv.measurement.ByteSpan
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.SocketEvidence
import io.github.aud_sin.presto.tv.measurement.Transfer
import io.github.aud_sin.presto.tv.measurement.parseHlsManifest
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class SetupAudioMetadataTest {
    private val base = "https://fixture.apple.com/master.m3u8".toHttpUrl()
    private val master = """
        #EXTM3U
        #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="English",LANGUAGE="en",STABLE-RENDITION-ID="audio-1",CHANNELS="2",URI="audio.m3u8"
        #EXT-X-STREAM-INF:BANDWIDTH=100000,CODECS="avc1.640028,mp4a.40.2",AUDIO="audio"
        video.m3u8
    """.trimIndent()
    private val material = SetupMaterialEvidence(base, parseHlsManifest(master, base), master)
    private val declaration = material.declarations.audio.single()
    private val format = Format.Builder().setCodecs("mp4a.40.2").setChannelCount(2).build()

    @Test fun sampleEntryAndConfigurationMustAgree() {
        assertEquals(AudioParameters(44_100, 2, "mp4a.40.2"), parseAudioInitialisation(initialisation(), "mp4a.40.2"))
        assertNull(parseAudioInitialisation(initialisation(rate = 48_000), "mp4a.40.2"))
        assertNull(parseAudioInitialisation(initialisation(entryName = "enca"), "mp4a.40.2"))
        assertNull(parseAudioInitialisation(initialisation().copyOf(60), "mp4a.40.2"))
    }

    @Test fun retainsOnlyACompleteCurrentRenditionAndItsExactRanges() = runBlocking {
        val size = initialisation().size.toLong()
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:3
            #EXT-X-MAP:URI="first.mp4",BYTERANGE="${size}@25"
            #EXTINF:3,
            first.m4s
            #EXT-X-MAP:URI="second.mp4"
            #EXTINF:3,
            second.m4s
            #EXT-X-ENDLIST
        """.trimIndent().toByteArray()
        val tasks = mutableListOf<HttpTask>()
        val received = requireNotNull(readSetupAudioMetadata(material, declaration, format) {
            tasks.add(it)
            HttpReply(Transfer(it.url.host, Outcome.COMPLETE, route = SocketEvidence("fixture")),
                if (it.kind == SETUP_AUDIO_PLAYLIST) playlist else initialisation())
        })
        assertSame(material, received.material)
        assertSame(declaration, received.declaration)
        assertSame(material.declarations.logicalAudioFor(declaration).identity, received.identity)
        assertEquals(listOf(null, ByteSpan(25, size), null), tasks.map { it.span })
        assertEquals(listOf("/first.mp4", "/second.mp4"), received.maps.map { it.url.encodedPath })
        assertNull(readSetupAudioMetadata(material, declaration, format) {
            HttpReply(Transfer(it.url.host, Outcome.COMPLETE, route = SocketEvidence("fixture")), when (it.url.encodedPath) {
                "/audio.m3u8" -> playlist
                "/first.mp4" -> initialisation()
                else -> byteArrayOf()
            })
        })
    }

    @Test fun neverRequestsAnInitialisationRangeOverlappingMedia() = runBlocking {
        val playlist = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:3
            #EXT-X-MAP:URI="shared.mp4",BYTERANGE="400@0"
            #EXTINF:3,
            #EXT-X-BYTERANGE:700@399
            shared.mp4
            #EXT-X-ENDLIST
        """.trimIndent()
        val read = mutableListOf<String>()
        assertNull(readSetupAudioMetadata(material, declaration, format) {
            read += it.kind
            HttpReply(Transfer(it.url.host, Outcome.COMPLETE, route = SocketEvidence("fixture")), playlist.toByteArray())
        })
        assertEquals(listOf(SETUP_AUDIO_PLAYLIST), read)
    }

    private fun initialisation(rate: Int = 44_100, entryName: String = "mp4a"): ByteArray {
        val config = descriptor(5, byteArrayOf(0x12, 0x10))
        val decoder = descriptor(4, byteArrayOf(0x40, 0x15) + ByteArray(11) + config)
        val esds = box("esds", ByteArray(4) + descriptor(3, byteArrayOf(0, 1, 0) + decoder))
        val audio = ByteBuffer.allocate(28).apply {
            putShort(16, 2)
            putInt(24, rate shl 16)
        }.array()
        val stsd = box("stsd", integer(0) + integer(1) + box(entryName, audio + esds))
        val handler = box("hdlr", ByteArray(8) + "soun".toByteArray())
        return box("moov", box("trak", box("mdia", handler + box("minf", box("stbl", stsd)))))
    }

    private fun descriptor(tag: Int, payload: ByteArray) = byteArrayOf(tag.toByte(), payload.size.toByte()) + payload
    private fun box(type: String, payload: ByteArray) = integer(8 + payload.size) + type.toByteArray() + payload
    private fun integer(value: Int) = ByteBuffer.allocate(4).putInt(value).array()
}
