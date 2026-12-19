package io.github.aud_sin.presto.tv.playback

import androidx.annotation.OptIn
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist.Variant
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence

/**
 * The pinned factory uses the Variant field to register an Audio Group's pathway. Its original
 * VariantInfo list still carries every association after identical Video URLs collapse.
 */
@OptIn(UnstableApi::class)
internal fun preserveSteeringAudioGroups(material: SetupMaterialEvidence, original: HlsMultivariantPlaylist,
    adapted: HlsMultivariantPlaylist): HlsMultivariantPlaylist {
    if (adapted.contentSteeringInfo == null) return adapted
    val receipt = PreparedHlsMaster.receive(material, material.original, original, adapted) ?: return adapted
    val variants = adapted.variants
    val rows = material.declarations.variants.associateBy { it.uri }
    val legal = variants.mapIndexed { index, variant ->
        val references = receipt.variantOriginWithAliases(StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_VARIANT, index))
            ?.declarations.orEmpty()
        references.mapNotNull { reference ->
            val row = rows.getValue(reference)
            row.audioGroup.value?.takeIf { row.pathway.value == variant.pathwayId }
        }.toSet()
    }
    val offered = material.declarations.variants.mapNotNull { row ->
        val group = row.audioGroup.value ?: return@mapNotNull null
        val pathway = row.pathway.value ?: return@mapNotNull null
        group to pathway
    }.distinct().groupBy({ it.first }, { it.second })
    val assigned = variants.map { it.audioGroupId }.toMutableList()
    val slots = legal.indices.flatMap { index ->
        legal[index].filter { offered[it]?.singleOrNull() == variants[index].pathwayId }.map { it to index }
    }.groupBy({ it.first }, { it.second })

    for (group in slots.keys.filterNot(assigned::contains)) {
        // Find a free reference without displacing the sole witness of an already represented group.
        val previous = mutableMapOf<String, Pair<Int, String>?>(group to null)
        val queue = ArrayDeque<String>().apply { add(group) }
        while (queue.isNotEmpty()) {
            val needed = queue.removeFirst()
            val candidate = slots[needed].orEmpty().firstOrNull { index ->
                val held = assigned[index]
                held == null || assigned.count { it == held } > 1
            }
            if (candidate != null) {
                var slot: Int = candidate
                var next = needed
                while (true) {
                    assigned[slot] = next
                    val parent = previous.getValue(next) ?: break
                    slot = parent.first
                    next = parent.second
                }
                break
            }
            for (index in slots[needed].orEmpty()) {
                val held = assigned[index] ?: continue
                if (held in slots && held !in previous) {
                    previous[held] = index to needed
                    queue.add(held)
                }
            }
        }
    }
    if (variants.indices.all { variants[it].audioGroupId == assigned[it] }) return adapted
    return adapted.withSteeringView(variants.mapIndexed { index, variant ->
        val group = assigned[index]
        if (group == variant.audioGroupId) variant else Variant(variant.url, variant.format, variant.videoGroupId,
            group, variant.subtitleGroupId, variant.captionGroupId, variant.pathwayId, variant.stableVariantId)
    })
}
