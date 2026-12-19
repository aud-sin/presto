package io.github.aud_sin.presto.tv.playback.setup

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.extractor.AacUtil
import androidx.media3.extractor.Ac3Util
import io.github.aud_sin.presto.tv.measurement.ByteSpan
import io.github.aud_sin.presto.tv.measurement.HlsAudioDeclaration
import io.github.aud_sin.presto.tv.measurement.HlsLogicalIdentity
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.appleAsset
import java.io.IOException
import java.nio.ByteBuffer
import okhttp3.HttpUrl

internal const val SETUP_AUDIO_PLAYLIST = "setup_audio_playlist"
internal const val SETUP_AUDIO_MAP = "setup_audio_initialisation"
internal const val SETUP_AUDIO_PLAYLIST_CAP = 512L * 1024
internal const val SETUP_AUDIO_MAP_CAP = 512L * 1024
internal val setupAudioCodecs = setOf("mp4a.40.2", "ac-3", "ec-3", "ec+3")

internal class SetupAudioMap(val url: HttpUrl, val span: ByteSpan?, val bytes: ByteArray)

/** Every byte belongs to this material generation and this original rendition declaration. */
internal class SetupAudioMetadata(
    val material: SetupMaterialEvidence,
    val identity: HlsLogicalIdentity,
    val declaration: HlsAudioDeclaration,
    val pathway: String?,
    val playlist: HttpUrl,
    val playlistBytes: ByteArray,
    val maps: List<SetupAudioMap>,
    val sampleRate: Int,
    val channelCount: Int,
    val codec: String,
)

@OptIn(UnstableApi::class)
internal suspend fun readSetupAudioMetadata(material: SetupMaterialEvidence, declaration: HlsAudioDeclaration,
    original: Format, read: suspend (HttpTask) -> HttpReply): SetupAudioMetadata? {
    val codec = original.codecs?.takeIf { it in setupAudioCodecs } ?: return null
    val manifest = material.declarations
    val identity = manifest.logicalAudioFor(declaration).identity ?: return null
    val paths = manifest.variantsFor(declaration).map { it.pathway.value }.distinct()
    if (paths.size != 1) return null
    val url = declaration.uri.effectiveUri?.takeIf { appleAsset(it) != null } ?: return null
    val response = read(HttpTask(url, SETUP_AUDIO_PLAYLIST, SETUP_AUDIO_PLAYLIST_CAP, keepBody = true))
    if (response.transfer.outcome != Outcome.COMPLETE) return null
    if (response.body.decodeToString().lineSequence().map(String::trimStart).any {
            it.startsWith("#EXT-X-KEY:") && it != "#EXT-X-KEY:METHOD=NONE" || it.startsWith("#EXT-X-SESSION-KEY:")
        }
    ) return null
    val playlist = try {
        HlsPlaylistParser().parse(Uri.parse(url.toString()), response.body.inputStream()) as? HlsMediaPlaylist
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    } ?: return null
    if (playlist.baseUri != url.toString() || !playlist.hasEndTag || playlist.segments.isEmpty() ||
        playlist.trailingParts.isNotEmpty() || playlist.protectionSchemes != null
    ) return null
    val resources = linkedSetOf<Pair<HttpUrl, ByteSpan?>>()
    for (segment in playlist.segments) {
        val map = segment.initializationSegment ?: return null
        if (segment.drmInitData != null || segment.fullSegmentEncryptionKeyUri != null ||
            map.drmInitData != null || map.fullSegmentEncryptionKeyUri != null || segment.parts.isNotEmpty()
        ) return null
        val mapUrl = url.resolve(map.url)?.takeIf { appleAsset(it) != null } ?: return null
        val span = if (map.byteRangeLength == C.LENGTH_UNSET.toLong()) {
            if (map.byteRangeOffset != 0L) return null
            null
        } else {
            val start = map.byteRangeOffset
            val length = map.byteRangeLength
            if (start < 0 || length !in 1..SETUP_AUDIO_MAP_CAP || length - 1 > Long.MAX_VALUE - start) return null
            ByteSpan(start, length)
        }
        // A shared object is eligible only when the declared initialisation range is disjoint.
        if (playlist.segments.any { media ->
                url.resolve(media.url) == mapUrl && (span == null || media.byteRangeLength <= 0 ||
                    media.byteRangeOffset < 0 || media.byteRangeOffset > Long.MAX_VALUE - media.byteRangeLength ||
                    span.start < media.byteRangeOffset + media.byteRangeLength && media.byteRangeOffset <= span.end)
            }) return null
        resources += mapUrl to span
    }
    // Bound retained resources per rendition. A multi-map rendition is qualified only as a whole.
    if (resources.size > 8) return null
    val maps = mutableListOf<SetupAudioMap>()
    var parameters: AudioParameters? = null
    for ((mapUrl, span) in resources) {
        val reply = read(HttpTask(mapUrl, SETUP_AUDIO_MAP, SETUP_AUDIO_MAP_CAP, span = span, keepBody = true))
        if (reply.transfer.outcome != Outcome.COMPLETE ||
            (span != null && reply.body.size.toLong() != span.length)) return null
        val parsed = parseAudioInitialisation(reply.body, codec) ?: return null
        if (parsed.codec != codec || (parsed.jocObjects ?: parsed.channelCount) != original.channelCount ||
            (original.sampleRate != Format.NO_VALUE && parsed.sampleRate != original.sampleRate) ||
            (parameters != null && parameters != parsed)
        ) return null
        parameters = parsed
        maps.add(SetupAudioMap(mapUrl, span, reply.body))
    }
    val verified = parameters ?: return null
    return SetupAudioMetadata(material, identity, declaration, paths.single(), url, response.body, maps,
        verified.sampleRate, verified.channelCount, verified.codec)
}

internal data class AudioParameters(val sampleRate: Int, val channelCount: Int, val codec: String, val jocObjects: Int? = null)

/** Clear, version-zero audio entry with its matching codec configuration. */
@OptIn(UnstableApi::class)
internal fun parseAudioInitialisation(bytes: ByteArray, codec: String): AudioParameters? = try {
    val root = ByteBuffer.wrap(bytes)
    val media = root.box("moov").box("trak").box("mdia")
    require(media.box("hdlr").getInt(8) == 0x736f756e) // soun
    val descriptions = media.box("minf").box("stbl").box("stsd")
    require(descriptions.getInt() == 0 && descriptions.getInt() == 1)
    val entry = descriptions.slice().box(when (codec) {
        "mp4a.40.2" -> "mp4a"
        "ac-3" -> "ac-3"
        "ec-3", "ec+3" -> "ec-3"
        else -> error("Unsupported audio sample entry.")
    })
    require(entry.getShort(8).toInt() == 0)
    val channels = entry.getShort(16).toInt()
    val rate = entry.getInt(24)
    require(rate and 0xffff == 0)
    entry.position(28)
    val parameters = if (codec == "mp4a.40.2") aacParameters(entry.slice().box("esds"), channels)
        else dolbyParameters(entry.slice(), codec)
    require(parameters.sampleRate == rate ushr 16)
    parameters
} catch (_: IOException) {
    null
} catch (_: RuntimeException) {
    null
}

@OptIn(UnstableApi::class)
private fun aacParameters(esds: ByteBuffer, channels: Int): AudioParameters {
    require(esds.getInt() == 0)
    val es = esds.descriptor(3)
    es.getShort()
    val flags = es.get().toInt()
    if (flags and 0x80 != 0) es.getShort()
    if (flags and 0x40 != 0) {
        val length = es.u8()
        es.position(es.position() + length)
    }
    if (flags and 0x20 != 0) es.getShort()
    val decoder = es.descriptor(4)
    require(decoder.u8() == 0x40 && decoder.u8() ushr 2 == 5)
    decoder.position(13)
    val config = decoder.descriptor(5)
    val parsed = AacUtil.parseAudioSpecificConfig(ByteArray(config.remaining()).also(config::get))
    require(parsed.channelCount == channels)
    return AudioParameters(parsed.sampleRateHz, parsed.channelCount, parsed.codecs)
}

@OptIn(UnstableApi::class)
private fun dolbyParameters(entry: ByteBuffer, codec: String): AudioParameters {
    val box = entry.box(if (codec == "ac-3") "dac3" else "dec3")
    val data = ByteArray(box.remaining()).also(box::get)
    if (codec == "ac-3") {
        require(data.size == 3 && (data[0].toInt() and 0x3e) ushr 1 <= 8)
        val format = Ac3Util.parseAc3AnnexFFormat(ParsableByteArray(data), "", null, null)
        return AudioParameters(format.sampleRate, format.channelCount, codec)
    }
    // Limit evidence to one independent substream, without dependent channels.
    require(data.size in setOf(5, 7) && data[1].toInt() and 7 == 0 && data[4].toInt() and 0x1e == 0)
    val format = Ac3Util.parseEAc3AnnexFFormat(ParsableByteArray(data), "", null, null)
    val joc = format.sampleMimeType == MimeTypes.AUDIO_E_AC3_JOC
    require(joc == (codec == "ec+3"))
    val objects = if (joc) (data[6].toInt() and 0xff).also { require(it > 0) } else null
    return AudioParameters(format.sampleRate, format.channelCount, codec, objects)
}

private fun ByteBuffer.box(name: String): ByteBuffer = with(duplicate()) {
    var result: ByteBuffer? = null
    while (hasRemaining()) {
        val start = position()
        val length = int.toLong() and 0xffffffffL
        val type = ByteArray(4).also(::get).decodeToString()
        val size = when (length) {
            0L -> (limit() - start).toLong()
            1L -> long
            else -> length
        }
        require(size in (position() - start).toLong()..(limit() - start).toLong())
        val end = start + size.toInt()
        if (type == name) {
            require(result == null)
            val payloadSize = end - position()
            result = slice().apply { limit(payloadSize) }
        }
        position(end)
    }
    requireNotNull(result)
}

private fun ByteBuffer.descriptor(tag: Int): ByteBuffer {
    require(u8() == tag)
    var length = 0
    repeat(4) {
        val next = u8()
        length = (length shl 7) or (next and 0x7f)
        if (next and 0x80 == 0) {
            require(length <= remaining())
            return slice().apply { limit(length) }
        }
    }
    error("Invalid audio descriptor length.")
}

private fun ByteBuffer.u8() = get().toInt() and 0xff
