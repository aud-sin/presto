package io.github.aud_sin.presto.tv.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.exoplayer.hls.HlsTrackMetadataEntry
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist.Variant
import io.github.aud_sin.presto.tv.measurement.DiscoveryFailure
import io.github.aud_sin.presto.tv.measurement.attributes
import io.github.aud_sin.presto.tv.measurement.readMasterDeclarations
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream

/** Captures an original master for declaration matching. Larger inputs still reach the native parser. */
internal class MasterDeclarationCapture(source: InputStream) : FilterInputStream(source) {
    private var captured: ByteArrayOutputStream? = ByteArrayOutputStream()
    val text get() = captured?.toString(Charsets.UTF_8.name())

    override fun read(): Int {
        val result = super.read()
        if (result >= 0) reserve(1)?.write(result)
        return result
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        val count = super.read(bytes, offset, length)
        if (count > 0) reserve(count)?.write(bytes, offset, count)
        return count
    }

    private fun reserve(count: Int): ByteArrayOutputStream? {
        val output = captured ?: return null
        if (output.size() + count <= 2 * 1024 * 1024) return output
        captured = null
        return null
    }
}

/** Only the engine's matching key may change. Native Metadata and original declaration tags carry the raw values. */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun compatiblePathwayVariants(playlist: HlsMultivariantPlaylist, original: String): List<Variant> {
    if (playlist.contentSteeringInfo == null) return playlist.variants
    return try {
        PathwayDeclarations(playlist.baseUri, original).adapt(playlist.variants)
    } catch (_: UncertainPathwayDeclaration) {
        playlist.variants
    } catch (_: DiscoveryFailure) {
        playlist.variants
    }
}

private class UncertainPathwayDeclaration : RuntimeException()

private fun proven(condition: Boolean) {
    if (!condition) throw UncertainPathwayDeclaration()
}

@androidx.annotation.OptIn(UnstableApi::class)
private class PathwayDeclarations(private val base: String, original: String) {
    private class Row(val attrs: Map<String, String>, val uri: Uri, val iframe: Boolean) {
        val pathway = attrs["PATHWAY-ID"] ?: throw UncertainPathwayDeclaration()
        val stable = attrs["STABLE-VARIANT-ID"]
        val native = NativeDeclaration(positive(attrs["AVERAGE-BANDWIDTH"]), positive(attrs["BANDWIDTH"]),
            attrs["VIDEO"], attrs["AUDIO"], attrs["SUBTITLES"], attrs["CLOSED-CAPTIONS"]?.takeUnless { it == "NONE" })
    }

    private data class Resource(val port: Int, val path: String?, val query: String?)
    private data class Rendition(val attrs: Map<String, String>, val resource: Resource?)
    private data class Group(val explicitNone: Boolean = false, val members: Set<Rendition> = emptySet())
    private data class Cohort(val iframe: Boolean, val attrs: Map<String, String>, val resource: Resource, val groups: List<Group?>)
    private data class NativeDeclaration(val average: Int, val peak: Int, val video: String?, val audio: String?, val subtitles: String?, val captions: String?)

    private val rows = mutableListOf<Row>()
    private val renditions = mutableMapOf<Pair<String, String>, MutableList<Map<String, String>>>()
    private val authorities: Map<String, String>

    init {
        readMasterDeclarations(original, onMedia = { _, attrs ->
            val type = attrs["TYPE"] ?: throw UncertainPathwayDeclaration()
            val group = attrs["GROUP-ID"] ?: throw UncertainPathwayDeclaration()
            renditions.getOrPut(type to group) { mutableListOf() } += attrs
        }) { _, attrs, reference -> rows += Row(attrs, resolved(reference), false) }
        authorities = rows.groupBy { it.pathway }.mapValues { (_, members) ->
            members.map { it.uri.encodedAuthority }.distinct().singleOrNull() ?: throw UncertainPathwayDeclaration()
        }
        proven(authorities.size >= 2 && authorities.values.toSet().size == authorities.size)
        original.lineSequence().map(String::trim).filter { it.startsWith("#EXT-X-I-FRAME-STREAM-INF:") }.forEach { line ->
            val attrs = attributes(line)
            val uri = attrs["URI"] ?: throw UncertainPathwayDeclaration()
            rows += Row(attrs, resolved(uri), true)
        }
    }

    fun adapt(variants: List<Variant>): List<Variant> {
        val byUri = rows.groupBy { it.uri }
        val cohorts = rows.groupBy(::cohort)
        val replacements = mutableMapOf<Row, Int>()
        for ((key, members) in cohorts) {
            val paths = members.map { it.pathway }
            if (members.size != authorities.size || paths.toSet() != authorities.keys) continue
            if (key.iframe && (members.any { it.stable != null } || members.any { byUri[it.uri]?.size != 1 })) continue
            if (!key.iframe && members.any { it.stable.isNullOrBlank() }) continue
            val minimum = members.minOf { it.native.average }
            val maximum = members.maxOf { it.native.average }
            if (maximum - minimum !in 1..2) continue
            members.forEach { replacements[it] = maximum }
        }
        val associations = variants.mapNotNull { v -> associate(v, byUri[v.url].orEmpty())?.let { it to v } }.toMap()
        // Every native participant must agree on all native grouping fields apart from average bitrate.
        val valid = cohorts.values.filter { members ->
            val representatives = members.mapNotNull(associations::get)
            representatives.size == members.size && representatives.map { v ->
                androidx.media3.exoplayer.hls.playlist.HlsRedundantGroup.GroupKey(
                    v.format.buildUpon().setAverageBitrate(0).build(), v.stableVariantId)
            }.distinct().size == 1
        }.flatten().toSet()
        return variants.map { variant ->
            val row = associate(variant, byUri[variant.url].orEmpty())
            val average = replacements[row]?.takeIf { row in valid && it != variant.format.averageBitrate }
            if (average == null) variant else variant.copyWithFormat(variant.format.buildUpon().setAverageBitrate(average).build())
        }
    }

    private fun associate(variant: Variant, rows: List<Row>): Row? {
        val iframe = variant.format.roleFlags and C.ROLE_FLAG_TRICK_PLAY != 0
        if (rows.any { it.iframe != iframe || it.pathway != variant.pathwayId }) return null
        val native = NativeDeclaration(variant.format.averageBitrate, variant.format.peakBitrate,
            variant.videoGroupId, variant.audioGroupId, variant.subtitleGroupId, variant.captionGroupId)
        val row = rows.singleOrNull { it.stable == variant.stableVariantId && it.native == native } ?: return null
        val metadata = variant.format.metadata ?: return null
        val hls = (0 until metadata.length()).mapNotNull { metadata.get(it) as? HlsTrackMetadataEntry }.singleOrNull() ?: return null
        val entries = hls.variantInfos.map { NativeDeclaration(it.averageBitrate, it.peakBitrate,
            it.videoGroupId, it.audioGroupId, it.subtitleGroupId, it.captionGroupId) }
        if (entries.groupingBy { it }.eachCount() != rows.map { it.native }.groupingBy { it }.eachCount()) return null
        return row
    }

    private fun cohort(row: Row): Cohort {
        val references = if (row.iframe) emptyList() else mediaTypes
        val attrs = row.attrs - (pathwayFields + references)
        return Cohort(row.iframe, attrs, resource(row.uri, row.pathway), references.map { group(row, it) })
    }

    private fun group(row: Row, type: String): Group? {
        val id = row.attrs[type] ?: return null
        if (type == "CLOSED-CAPTIONS" && id == "NONE") return Group(explicitNone = true)
        val group = renditions[type to id] ?: throw UncertainPathwayDeclaration()
        val members = group.map { attrs ->
            var signature = attrs - setOf("GROUP-ID", "URI")
            // Media3 obtains membership from the Variant's reference. A varying subtitle label
            // can only match when it corroborates that declared association.
            if (type == "SUBTITLES" && "PATHWAY-ID" in signature) {
                proven(signature["PATHWAY-ID"] == row.pathway)
                signature = signature - "PATHWAY-ID"
            }
            Rendition(signature, attrs["URI"]?.let { resource(resolved(it), row.pathway) })
        }.toSet()
        proven(members.size == group.size)
        return Group(members = members)
    }

    private fun resolved(reference: String): Uri {
        proven("{\$" !in reference)
        return UriUtil.resolveToUri(base, reference)
    }

    private fun resource(uri: Uri, pathway: String): Resource {
        proven(uri.isHierarchical && uri.scheme == "https" && uri.encodedUserInfo == null && uri.encodedFragment == null &&
            uri.encodedAuthority == authorities[pathway])
        return Resource(uri.port, uri.encodedPath, uri.encodedQuery)
    }

    companion object {
        private val pathwayFields = setOf("URI", "PATHWAY-ID", "AVERAGE-BANDWIDTH")
        private val mediaTypes = listOf("AUDIO", "VIDEO", "SUBTITLES", "CLOSED-CAPTIONS")

        private fun positive(value: String?): Int = value?.takeIf { it.all(Char::isDigit) }?.toIntOrNull()
            ?.takeIf { it > 0 } ?: throw UncertainPathwayDeclaration()
    }
}
