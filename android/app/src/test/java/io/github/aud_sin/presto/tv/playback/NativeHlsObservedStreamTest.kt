package io.github.aud_sin.presto.tv.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class NativeHlsObservedStreamTest {
    @Test fun distinguishesPayloadReadsFromFormatPeekSkipOmissionAndEndOfStream() {
        val format = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build()
        val holder = FormatHolder()
        val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DISABLED)
        val child = ScriptedStream()
        val stream = NativeHlsObservedStream(child, TrackGroup("audio", format))
        val observations = mutableListOf<Pair<Uri?, Long?>>()
        stream.receive = { uri, timeUs -> observations.add(uri to timeUs) }

        assertTrue(stream.isReady)
        assertEquals(3, stream.flags)
        assertEquals(C.RESULT_FORMAT_READ, stream.readData(holder, buffer, SampleStream.FLAG_REQUIRE_FORMAT))
        child.result = C.RESULT_BUFFER_READ
        buffer.timeUs = 42L
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, SampleStream.FLAG_PEEK))
        assertTrue(observations.isEmpty())
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0))
        assertEquals(listOf(null to 42L), observations)

        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, SampleStream.FLAG_OMIT_SAMPLE_DATA))
        buffer.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
        assertEquals(C.RESULT_BUFFER_READ, stream.readData(holder, buffer, 0))
        assertEquals(0, stream.skipData(20L))
        child.skipped = 2
        assertEquals(2, stream.skipData(30L))
        assertEquals(listOf(null to 42L, null to null, null to null, null to null), observations)
        assertEquals(listOf(SampleStream.FLAG_REQUIRE_FORMAT, SampleStream.FLAG_PEEK, 0,
            SampleStream.FLAG_OMIT_SAMPLE_DATA, 0), child.readFlags)
        assertEquals(listOf(20L, 30L), child.skipPositions)

        stream.receive = null
        assertEquals(2, stream.skipData(40L))
        assertEquals(4, observations.size)
    }

    private class ScriptedStream : SampleStream {
        var result = C.RESULT_FORMAT_READ
        var skipped = 0
        val readFlags = mutableListOf<Int>()
        val skipPositions = mutableListOf<Long>()

        override fun isReady() = true
        override fun maybeThrowError() = Unit
        override fun getFlags() = 3

        override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
            this.readFlags.add(readFlags)
            return result
        }

        override fun skipData(positionUs: Long): Int {
            skipPositions.add(positionUs)
            return skipped
        }
    }
}
