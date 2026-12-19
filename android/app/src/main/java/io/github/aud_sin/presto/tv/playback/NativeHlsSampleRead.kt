package io.github.aud_sin.presto.tv.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaLibraryInfo
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.source.SampleQueue
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.chunk.MediaChunk
import androidx.media3.datasource.DataSpec
import java.lang.reflect.Field

/** Reads the pinned HLS queue's per-sample source ID without modifying its cursor or sample data. */
@OptIn(UnstableApi::class)
internal class NativeHlsSampleRead private constructor(
    private val stream: SampleStream,
    private val fields: Fields,
) {
    internal class Cursor(val queue: SampleQueue, val index: Int, val source: Long?)
    internal class Consumed(val playlist: Uri, val chunk: MediaChunk)

    fun before(): Cursor? = readOnly {
        val wrapper = fields.wrapper.get(stream) ?: return@readOnly null
        val queue = queue(wrapper) ?: return@readOnly null
        synchronized(queue) {
            val index = queue.readIndex
            Cursor(queue, index, queue.peekSourceId().takeIf { index < queue.writeIndex })
        }
    }

    fun consumed(before: Cursor?): Consumed? = readOnly {
        val cursor = before ?: return@readOnly null
        val source = cursor.source ?: return@readOnly null
        val wrapper = fields.wrapper.get(stream) ?: return@readOnly null
        val queue = queue(wrapper)?.takeIf { it === cursor.queue } ?: return@readOnly null
        val consumed = synchronized(queue) {
            // Confirm the same metadata slot after the unmodified delegate read. A concurrent
            // splice or an empty queue at the first observation leaves the sample Unknown.
            if (queue.readIndex.toLong() != cursor.index.toLong() + 1 || cursor.index < queue.firstIndex) false
            else {
                val slot = fields.relativeIndex.invoke(queue, cursor.index - queue.firstIndex) as Int
                (fields.sourceIds.get(queue) as LongArray).getOrNull(slot) == source
            }
        }
        if (!consumed) return@readOnly null
        val chunks = fields.chunks.get(wrapper) as List<*>
        val chunk = chunks.singleOrNull { it != null && fields.chunkId.getInt(it).toLong() == source } ?: return@readOnly null
        val playlist = fields.playlist.get(chunk) as? Uri ?: return@readOnly null
        val media = chunk as? MediaChunk ?: return@readOnly null
        Consumed(playlist, media)
    }

    fun segment(consumed: Consumed): NativeHlsConsumedChunk? = readOnly {
        val native = fields.segmentFields ?: return@readOnly null
        val chunk = consumed.chunk
        NativeHlsConsumedChunk(consumed.playlist, chunk, native.part.getInt(chunk), native.discontinuity.getInt(chunk),
            native.initSpec.get(chunk) as? DataSpec,
            (native.extractor.get(chunk) as? NativeHlsExtractorEvidence.Observed)?.composition())
    }

    private fun queue(wrapper: Any): SampleQueue? =
        (fields.queues.get(wrapper) as Array<*>).getOrNull(fields.queueIndex.getInt(stream)) as? SampleQueue

    private class Fields(streamClass: Class<*>) {
        val wrapper = streamClass.field("sampleStreamWrapper")
        val queueIndex = streamClass.field("sampleQueueIndex")
        val queues = wrapper.type.field("sampleQueues")
        val chunks = wrapper.type.field("mediaChunks")
        val trackGroupIndex = streamClass.field("trackGroupIndex")
        val trackGroups = wrapper.type.getDeclaredMethod("getTrackGroups").apply { isAccessible = true }
        val sourceIds = SampleQueue::class.java.field("sourceIds")
        val relativeIndex = SampleQueue::class.java.getDeclaredMethod("getRelativeIndex", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        private val chunk = Class.forName("androidx.media3.exoplayer.hls.HlsMediaChunk", false, streamClass.classLoader)
        val chunkId = chunk.field("uid")
        val playlist = chunk.field("playlistUrl")
        val segmentFields by lazy { readOnly { SegmentFields(chunk) } }
    }

    private class SegmentFields(type: Class<*>) {
        val part = type.field("partIndex")
        val discontinuity = type.field("discontinuitySequenceNumber")
        val initSpec = type.field("initDataSpec")
        val extractor = type.field("extractor")
    }

    companion object {
        private val fields by lazy {
            if (MediaLibraryInfo.VERSION != "1.11.1") null else readOnly {
                Fields(Class.forName("androidx.media3.exoplayer.hls.HlsSampleStream", false,
                    NativeHlsSampleRead::class.java.classLoader))
            }
        }

        fun open(stream: SampleStream, group: TrackGroup): NativeHlsSampleRead? = readOnly {
            val access = fields?.takeIf { stream.javaClass == it.wrapper.declaringClass } ?: return@readOnly null
            val groups = access.trackGroups.invoke(access.wrapper.get(stream)) as TrackGroupArray
            if (groups.get(access.trackGroupIndex.getInt(stream)) !== group) return@readOnly null
            NativeHlsSampleRead(stream, access)
        }
    }
}

internal fun Class<*>.field(name: String): Field = getDeclaredField(name).apply { isAccessible = true }

internal inline fun <T> readOnly(block: () -> T): T? = try {
    block()
} catch (_: ReflectiveOperationException) {
    null
} catch (_: RuntimeException) {
    null
} catch (_: LinkageError) {
    null
}

/** Preserves the child stream's behaviour and reports only advancing, payload-bearing reads. */
@OptIn(UnstableApi::class)
internal class NativeHlsObservedStream(val child: SampleStream, val group: TrackGroup) : SampleStream by child {
    private val read = NativeHlsSampleRead.open(child, group)
    var receive: ((Uri?, Long?) -> Unit)? = null
    var receiveChunk: ((NativeHlsConsumedChunk) -> Unit)? = null
    private var lastComplete: MediaChunk? = null
    // A format read establishes the format of subsequent sample reads on this child stream.
    var videoColour: VideoColourEvidence? = null
        private set

    fun detach() {
        receive = null
        receiveChunk = null
        lastComplete = null
        videoColour = null
    }

    override fun getFlags(): Int = child.flags

    override fun readData(holder: FormatHolder, buffer: DecoderInputBuffer, flags: Int): Int {
        val listener = receive
        val peeking = flags and SampleStream.FLAG_PEEK != 0
        val omitted = flags and SampleStream.FLAG_OMIT_SAMPLE_DATA != 0
        val before = if (listener != null && !peeking && !omitted) read?.before() else null
        val result = child.readData(holder, buffer, flags)
        if (listener != null && !peeking && result == C.RESULT_FORMAT_READ && group.type == C.TRACK_TYPE_VIDEO) {
            videoColour = holder.format?.videoColourEvidence()
        }
        if (listener != null && listener === receive && !peeking && result == C.RESULT_BUFFER_READ) {
            if (omitted || buffer.isEndOfStream) listener(null, null)
            else {
                val consumed = read?.consumed(before)
                listener(consumed?.playlist, buffer.timeUs)
                val segment = receiveChunk
                if (segment != null && consumed != null && consumed.chunk !== lastComplete && consumed.chunk.isLoadCompleted) {
                    lastComplete = consumed.chunk
                    read?.segment(consumed)?.let(segment)
                }
            }
        }
        return result
    }

    override fun skipData(positionUs: Long): Int {
        val listener = receive
        val skipped = child.skipData(positionUs)
        if (skipped > 0 && listener === receive) listener?.invoke(null, null)
        return skipped
    }
}
