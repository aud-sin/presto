package io.github.aud_sin.presto.tv.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSchemeDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.ParsingLoadable
import androidx.media3.exoplayer.upstream.contentsteering.SteeringManifestParser
import java.io.Closeable
import java.io.IOException
import java.util.UUID

private const val INLINE_SCHEME = "presto-inline-steering"
private const val INLINE_AUTHORITY = "local"
private const val MAX_INLINE_BYTES = 64 * 1024

/** The transport owns this store and closes it when its Session or Network context is invalidated. */
internal class InlineSteeringPayloads : Closeable {
    private class Entry(val original: ByteArray, var parserView: ByteArray? = null)

    private val entries = mutableMapOf<String, Entry>()
    private var active = true

    @Synchronized
    fun register(bytes: ByteArray): String {
        requireActive()
        if (bytes.isEmpty() || bytes.size > MAX_INLINE_BYTES) throw IOException("Invalid inline steering payload size.")
        entries.entries.firstOrNull { it.value.original.contentEquals(bytes) }?.let { return it.key }
        if (entries.size >= 4) throw IOException("The Session inline steering store is full.")
        return UUID.randomUUID().toString().also { entries[it] = Entry(bytes.copyOf()) }
    }

    @Synchronized
    fun size(key: String): Int = payload(key).original.size

    @Synchronized
    fun retainParserView(key: String, bytes: ByteArray) {
        val entry = payload(key)
        entry.parserView = bytes.takeUnless { it.contentEquals(entry.original) }
    }

    @Synchronized
    fun read(key: String, position: Int, target: ByteArray, offset: Int, length: Int, parser: Boolean = false): Int {
        val entry = payload(key)
        val bytes = if (parser) entry.parserView ?: entry.original else entry.original
        val count = minOf(length, bytes.size - position)
        bytes.copyInto(target, offset, position, position + count)
        return count
    }

    @Synchronized
    override fun close() {
        active = false
        entries.clear()
    }

    private fun payload(key: String): Entry {
        requireActive()
        return entries[key] ?: throw IOException("Unknown inline steering resource.")
    }

    private fun requireActive() {
        if (!active) throw IOException("The inline steering Session has ended.")
    }
}

/** Adapts a native parsed master using the original declarations from the same load. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class InlineSteeringPlaylistParsers(
    private val payloads: InlineSteeringPayloads,
    private val exactMaterial: io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence? = null,
    private val masterParsed: ((String?, HlsMultivariantPlaylist, HlsMultivariantPlaylist) -> Unit)? = null,
) : HlsPlaylistParserFactory {
    private val native = DefaultHlsPlaylistParserFactory()

    override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> {
        val parser = native.createPlaylistParser()
        return ParsingLoadable.Parser { uri, stream ->
            val capture = MasterDeclarationCapture(stream)
            val original = parseNative(parser, uri, capture)
            val text = capture.text
            val playlist = adapt(original, text)
            val adapted = if (exactMaterial != null && exactMaterial.original == text &&
                original is HlsMultivariantPlaylist && playlist is HlsMultivariantPlaylist
            ) {
                val associated = preserveSteeringAudioGroups(exactMaterial, original, playlist)
                // The pinned Period uses its first Video format to decide chunkless preparation.
                // Preserve every member while giving an ordinary variant precedence over trick play.
                val (regular, trickPlay) = associated.variants.partition { it.format.roleFlags and C.ROLE_FLAG_TRICK_PLAY == 0 }
                associated.withSteeringView(regular + trickPlay)
            } else playlist
            if (original is HlsMultivariantPlaylist && adapted is HlsMultivariantPlaylist) {
                masterParsed?.invoke(text, original, adapted)
            }
            adapted
        }
    }

    override fun createPlaylistParser(multivariantPlaylist: HlsMultivariantPlaylist, previousMediaPlaylist: HlsMediaPlaylist?): ParsingLoadable.Parser<HlsPlaylist> {
        val parser = native.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist)
        return ParsingLoadable.Parser { uri, stream -> parseNative(parser, uri, stream) }
    }

    private fun parseNative(parser: ParsingLoadable.Parser<HlsPlaylist>, uri: Uri, stream: java.io.InputStream): HlsPlaylist = try {
        parser.parse(uri, stream)
    } catch (failure: ParserException) {
        if (failure.contentIsMalformed) throw ParserException.createForMalformedManifest("The HLS playlist is malformed.", null)
        throw ParserException.createForManifestWithUnsupportedFeature("The HLS playlist contains an unsupported feature.", null)
    } catch (_: RuntimeException) {
        throw ParserException.createForMalformedManifest("The HLS playlist is malformed.", null)
    }

    private fun adapt(parsed: HlsPlaylist, original: String?): HlsPlaylist {
        if (parsed !is HlsMultivariantPlaylist) return parsed
        val steering = parsed.contentSteeringInfo ?: return parsed
        val variants = original?.let { compatiblePathwayVariants(parsed, it) } ?: parsed.variants
        val source = if (steering.serverUri.scheme == "data") {
            val bytes = decodeInlinePayload(steering.serverUri)
            val internal = Uri.Builder().scheme(INLINE_SCHEME).authority(INLINE_AUTHORITY)
                .appendPath(payloads.register(bytes)).build()
            HlsMultivariantPlaylist.ContentSteeringInfo(internal, steering.pathwayId)
        } else steering
        if (source === steering && variants == parsed.variants) return parsed
        return parsed.withSteeringView(variants, source)
    }

    private fun decodeInlinePayload(uri: Uri): ByteArray {
        val encodedLength = uri.encodedSchemeSpecificPart?.length ?: 0
        if (!uri.isOpaque || uri.fragment != null || encodedLength !in 1..(3 * MAX_INLINE_BYTES)) {
            throw IOException("Invalid inline steering URI.")
        }
        val source = DataSchemeDataSource()
        try {
            val size = source.open(DataSpec(uri))
            if (size !in 1..MAX_INLINE_BYTES.toLong()) throw IOException("Invalid inline steering payload size.")
            val bytes = ByteArray(size.toInt())
            var offset = 0
            while (offset < bytes.size) {
                val count = source.read(bytes, offset, bytes.size - offset)
                if (count <= 0) throw IOException("Incomplete inline steering payload.")
                offset += count
            }
            return bytes
        } catch (_: IOException) {
            throw IOException("Invalid inline steering payload.")
        } catch (_: IllegalArgumentException) {
            throw IOException("Invalid inline steering payload.")
        } finally {
            source.close()
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun HlsMultivariantPlaylist.withSteeringView(
    variants: List<HlsMultivariantPlaylist.Variant>,
    steering: HlsMultivariantPlaylist.ContentSteeringInfo? = contentSteeringInfo,
) = if (variants === this.variants && steering === contentSteeringInfo) this else HlsMultivariantPlaylist(
    baseUri, tags, variants, videos, audios, subtitles, closedCaptions, muxedAudioFormat, muxedCaptionFormats,
    hasIndependentSegments, variableDefinitions, sessionKeyDrmInitData, steering,
)

@androidx.annotation.OptIn(UnstableApi::class)
internal class SteeringAwareHlsDataSources(
    private val payloads: InlineSteeringPayloads,
    private val inlineRead: ((Int) -> Unit)? = null,
    private val prepared: ((Uri) -> DataSource?)? = null,
    private val retirement: PlaybackResourceObservation? = null,
    private val preparedMedia: ((Int, DataSpec) -> DataSource?)? = null,
    private val https: HlsDataSourceFactory,
) : HlsDataSourceFactory {
    override fun createDataSource(dataType: Int): DataSource = object : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private var selected: DataSource? = null
        private var preparedOpen = false

        override fun addTransferListener(transferListener: TransferListener) {
            if (transferListener in listeners) return
            listeners += transferListener
            selected?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            check(selected == null)
            val uri = dataSpec.uri
            val memory = (if (dataType == C.DATA_TYPE_MANIFEST) prepared?.invoke(uri) else null)
                ?: preparedMedia?.invoke(dataType, dataSpec)
            val source = when {
                memory != null -> memory
                uri.scheme == "https" && uri.isHierarchical && !uri.host.isNullOrEmpty() -> https.createDataSource(dataType)
                uri.scheme == INLINE_SCHEME && dataType == C.DATA_TYPE_STEERING_MANIFEST -> InlineSteeringSource(payloads)
                else -> throw IOException("Unsupported HLS resource scheme or role.")
            }
            selected = source
            listeners.forEach(source::addTransferListener)
            preparedOpen = memory != null
            if (preparedOpen) retirement?.sourceOpened(source, Thread.currentThread())
            return source.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val source = checkNotNull(selected)
            val count = source.read(buffer, offset, length)
            if (count > 0 && source is InlineSteeringSource) inlineRead?.invoke(count)
            return count
        }
        override fun getUri(): Uri? = selected?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = selected?.responseHeaders.orEmpty()

        override fun close() {
            val source = selected
            selected = null
            source?.close()
            if (source != null && preparedOpen) retirement?.sourceClosed(source)
            preparedOpen = false
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
private class InlineSteeringSource(private val payloads: InlineSteeringPayloads) : BaseDataSource(false) {
    private var uri: Uri? = null
    private var key: String? = null
    private var position = 0
    private var remaining = 0

    override fun open(dataSpec: DataSpec): Long {
        val requested = dataSpec.uri
        val resource = requested.lastPathSegment
        if (key != null || requested.encodedAuthority != INLINE_AUTHORITY || resource == null ||
            requested.encodedPath != "/$resource" || requested.encodedFragment != null ||
            requested.queryParameterNames.any { it != "_HLS_pathway" && it != "_HLS_throughput" }
        ) throw IOException("Invalid inline steering request.")
        val original = ByteArray(payloads.size(resource))
        payloads.read(resource, 0, original, 0, original.size)
        val compatible = inlineSteeringParserBytes(original)
        validateReload(requested, compatible)
        val size = compatible.size
        if (dataSpec.position > size) throw IOException("Inline steering position is out of range.")
        payloads.retainParserView(resource, compatible)
        position = dataSpec.position.toInt()
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) size - position
            else minOf(dataSpec.length, (size - position).toLong()).toInt()
        transferInitializing(dataSpec)
        uri = requested
        key = resource
        transferStarted(dataSpec)
        return remaining.toLong()
    }

    private fun validateReload(requested: Uri, bytes: ByteArray) {
        val reload = try {
            SteeringManifestParser().parse(requested, bytes.inputStream()).reloadUri
        } catch (_: IOException) {
            throw IOException("Malformed inline steering manifest.")
        } catch (_: RuntimeException) {
            throw IOException("Malformed inline steering manifest.")
        }
        if (reload != null && (reload.scheme != "https" || !reload.isHierarchical || reload.host.isNullOrEmpty())) {
            throw IOException("Inline steering requires an absolute HTTPS reload URI when a reload URI is supplied.")
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val resource = key ?: throw IOException("The inline steering read is closed.")
        val count = payloads.read(resource, position, buffer, offset, minOf(remaining, length), parser = true)
        if (count == 0) return if (length == 0) 0 else C.RESULT_END_OF_INPUT
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null
        if (key == null) return
        key = null
        transferEnded()
    }
}
