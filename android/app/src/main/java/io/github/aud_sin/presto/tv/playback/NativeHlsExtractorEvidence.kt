package io.github.aud_sin.presto.tv.playback

import android.net.Uri
import android.util.Log
import android.util.SparseArray
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaChunkExtractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.TrackSampleTable
import androidx.media3.extractor.text.SubtitleParser
import io.github.aud_sin.presto.tv.BuildConfig

/** Observe the native extractor's actual track discovery without changing its output. */
@OptIn(UnstableApi::class)
internal class NativeHlsExtractorEvidence : HlsExtractorFactory {
    private val native = DefaultHlsExtractorFactory()

    override fun createExtractor(uri: Uri, format: Format, captions: List<Format>?, adjuster: TimestampAdjuster,
        headers: Map<String, List<String>>, input: ExtractorInput, playerId: PlayerId): HlsMediaChunkExtractor =
        observe(native.createExtractor(uri, format, captions, adjuster, headers, input, playerId))

    override fun setSubtitleParserFactory(factory: SubtitleParser.Factory) = apply { native.setSubtitleParserFactory(factory) }

    override fun experimentalParseSubtitlesDuringExtraction(parse: Boolean) = apply {
        native.experimentalParseSubtitlesDuringExtraction(parse)
    }

    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: Int) = apply {
        native.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs)
    }

    override fun getOutputTextFormat(format: Format): Format = native.getOutputTextFormat(format)

    internal class Observed(private val child: HlsMediaChunkExtractor, private val mp4: FragmentedMp4Extractor) :
        HlsMediaChunkExtractor by child {
        private var tracks: Set<Int>? = null
        private var ambiguous = false

        override fun init(output: ExtractorOutput) {
            child.init(object : ExtractorOutput by output {
                override fun endTracks() {
                    output.endTracks()
                    receiveTracks()
                }
            })
        }

        override fun recreate() = observe(child.recreate())

        override fun read(input: ExtractorInput): Boolean {
            val more = child.read(input)
            if (!more) receiveTracks()
            return more
        }

        @Synchronized
        private fun receiveTracks() {
            if (ambiguous) return
            val types = mp4TrackTypes(mp4)
            val previous = tracks
            if (BuildConfig.DEBUG && previous != types) Log.i("PrestoFormal", "mp4TrackTypes=$types")
            if (previous != null && previous != types) ambiguous = true
            tracks = types
        }

        @Synchronized
        fun composition(): MediaTrackComposition? = if (ambiguous) null else tracks?.let(::extractedMediaComposition)
    }

    companion object {
        private val bundles by lazy { readOnly { FragmentedMp4Extractor::class.java.field("trackBundles") } }
        private val table by lazy { readOnly {
            Class.forName("androidx.media3.extractor.mp4.FragmentedMp4Extractor\$TrackBundle", false,
                FragmentedMp4Extractor::class.java.classLoader).field("moovSampleTable")
        } }

        /** Read on the extractor's loader thread. Caption outputs derived from Video are outside the MP4 track table. */
        private fun mp4TrackTypes(extractor: FragmentedMp4Extractor): Set<Int>? = readOnly {
            val tracks = bundles?.get(extractor) as? SparseArray<*> ?: return@readOnly null
            val type = table ?: return@readOnly null
            (0 until tracks.size()).map { index ->
                val samples = type.get(tracks.valueAt(index)) as? TrackSampleTable ?: return@readOnly null
                samples.track.type
            }.toSet().takeIf { it.isNotEmpty() }
        }

        private fun observe(extractor: HlsMediaChunkExtractor): HlsMediaChunkExtractor {
            // Pinned bundled fMP4 extraction declares its tracks from the movie metadata.
            val delegate = readOnly {
                if (extractor.javaClass.name != "androidx.media3.exoplayer.hls.BundledHlsMediaChunkExtractor") null
                else extractor.javaClass.field("extractor").get(extractor)
            }
            if (BuildConfig.DEBUG && delegate !is FragmentedMp4Extractor)
                Log.i("PrestoFormal", "chunkExtractor=${extractor.javaClass.simpleName} underlying=${delegate?.javaClass?.simpleName}")
            return if (delegate is FragmentedMp4Extractor) Observed(extractor, delegate) else extractor
        }
    }
}

internal fun extractedMediaComposition(tracks: Set<Int>): MediaTrackComposition? = when (tracks) {
    setOf(C.TRACK_TYPE_VIDEO) -> MediaTrackComposition.VIDEO
    setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_TEXT) -> MediaTrackComposition.VIDEO_TEXT
    setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO) -> MediaTrackComposition.VIDEO_AUDIO
    setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT) -> MediaTrackComposition.VIDEO_AUDIO_TEXT
    setOf(C.TRACK_TYPE_AUDIO) -> MediaTrackComposition.AUDIO
    else -> null
}
