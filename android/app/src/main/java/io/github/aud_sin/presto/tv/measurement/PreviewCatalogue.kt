package io.github.aud_sin.presto.tv.measurement

import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

internal enum class PreviewAvailability { UNCHECKED, AVAILABLE, UNAVAILABLE }

internal data class PreviewMetadata(
    val id: String,
    val programmeId: String,
    val title: String,
    val officialChineseTitle: String?,
    val approvedChineseTitle: String?,
    val chineseTitleSource: String?,
    val durationSeconds: Long?,
    val shelfBackground: ArtworkMetadata = ArtworkMetadata.Missing,
) {
    init {
        require(stableId(id) != null && stableId(programmeId) != null && id != programmeId)
        require(listOfNotNull(title, officialChineseTitle, approvedChineseTitle).all(::safePreviewTitle))
        require((approvedChineseTitle == null) == (chineseTitleSource == null))
        require(chineseTitleSource == null || stableId(chineseTitleSource) != null)
        require(durationSeconds == null || durationSeconds > 0)
    }
}

internal data class CataloguePreview(
    val metadata: PreviewMetadata,
    val availability: PreviewAvailability,
    val observedOfficialChineseTitle: String? = null,
) {
    fun displayTitle(simplifiedChinese: Boolean): String {
        if (!simplifiedChinese) return metadata.title
        val observed = observedOfficialChineseTitle?.takeIf(::safePreviewTitle)
        if (observed != null && observed != metadata.officialChineseTitle) return observed
        return metadata.approvedChineseTitle ?: observed ?: metadata.title
    }
}

internal data class PreviewCatalogueView(
    val programmeId: String,
    val previews: List<CataloguePreview>,
    val lastCompleteSuccess: Instant?,
    val poster: ArtworkMetadata = ArtworkMetadata.Missing,
) {
    val selectable get() = previews.filter { it.availability != PreviewAvailability.UNAVAILABLE }
}

internal class BundledPreviewCatalogue private constructor(
    val revision: Int,
    val records: Map<String, PreviewMetadata>,
) {
    companion object {
        const val ASSET_PATH = "previews.json"

        fun load(programmes: ProgrammeCatalogue, readAsset: (String) -> String): BundledPreviewCatalogue {
            val root = JSONObject(readAsset(ASSET_PATH))
            require(root.positiveInteger("schema_version") == 1L) { "Unsupported bundled Preview catalogue schema." }
            val revision = root.readRevision("catalogue_revision")
            val source = root.getJSONObject("source")
            require(stableId(source.readText("id")) != null &&
                source.readText("storefront") == PUBLIC_CATALOGUE_STOREFRONT &&
                source.readText("locale") == PUBLIC_CATALOGUE_LOCALE) { "Invalid bundled Preview catalogue source." }
            val records = root.getJSONArray("previews").objects().map {
                readPreviewMetadata(it).copy(shelfBackground =
                    catalogueArtwork(it.opt("artwork"), ArtworkSource.SHELF_BACKGROUND))
            }
            require(records.all { programmes.find(it.programmeId) != null && programmes.find(it.id) == null &&
                it.approvedChineseTitle != null }) { "Invalid bundled Preview association or display metadata." }
            return BundledPreviewCatalogue(revision, records.uniqueBy(PreviewMetadata::id))
        }
    }
}

internal data class PreviewObservation(
    val metadata: PreviewMetadata,
    val bundledRevision: Int,
    val availability: PreviewAvailability,
    val officialChineseTitle: String?,
) {
    init {
        require(bundledRevision > 0 && availability != PreviewAvailability.UNCHECKED)
        require(officialChineseTitle == null || safePreviewTitle(officialChineseTitle))
    }

    fun merge(bundled: PreviewMetadata?, revision: Int): CataloguePreview {
        val names = bundled ?: metadata
        val currentBundle = bundled != null && revision > bundledRevision
        return CataloguePreview(
            names.copy(
                title = if (currentBundle) names.title else metadata.title,
                durationSeconds = if (currentBundle) names.durationSeconds ?: metadata.durationSeconds
                    else metadata.durationSeconds ?: names.durationSeconds,
                shelfBackground = names.shelfBackground.receive(metadata.shelfBackground),
            ),
            availability,
            officialChineseTitle,
        )
    }
}

internal data class PreviewCatalogueState(
    val observations: Map<String, PreviewObservation> = emptyMap(),
    val completeSuccess: Map<String, Instant> = emptyMap(),
    val posters: Map<String, ArtworkMetadata> = emptyMap(),
) {
    fun view(
        bundled: BundledPreviewCatalogue, programmeId: String, bundledPoster: ArtworkMetadata = ArtworkMetadata.Missing,
    ): PreviewCatalogueView {
        val previews = (bundled.records.keys + observations.keys).mapNotNull { id ->
            val initial = bundled.records[id]
            val observed = observations[id]
            if ((initial ?: observed?.metadata)?.programmeId != programmeId) null
            else observed?.merge(initial, bundled.revision) ?: CataloguePreview(checkNotNull(initial), PreviewAvailability.UNCHECKED)
        }
        return PreviewCatalogueView(programmeId, previews, completeSuccess[programmeId],
            bundledPoster.receive(posters[programmeId] ?: ArtworkMetadata.Missing))
    }

    fun reconcile(
        bundled: BundledPreviewCatalogue, programmes: ProgrammeCatalogue, result: PreviewDiscoveryResult, now: Instant,
    ): Pair<PreviewCatalogueState, Boolean> {
        val programmeId = result.programmeId
        val prior = view(bundled, programmeId).previews.associateBy { it.metadata.id }
        val verified = result.previews.filter { record ->
            val owner = (bundled.records[record.id] ?: observations[record.id]?.metadata)?.programmeId
            record.programmeId == programmeId && programmes.find(record.id) == null && (owner == null || owner == programmeId)
        }
        val complete = result.complete && verified.size == result.previews.size &&
            verified.all { it.title != null || it.id in prior }
        val updated = observations.toMutableMap()
        for (record in verified) {
            val existing = prior[record.id]?.metadata
            val title = record.title ?: existing?.title ?: continue
            val priorMetadata = existing ?: PreviewMetadata(record.id, programmeId, title, null, null, null, null)
            val metadata = priorMetadata.copy(title = title, durationSeconds = record.durationSeconds ?: priorMetadata.durationSeconds,
                shelfBackground = priorMetadata.shelfBackground.receive(record.shelfBackground))
            updated[record.id] = PreviewObservation(metadata, bundled.revision, PreviewAvailability.AVAILABLE,
                record.officialChineseTitle)
        }
        if (complete) {
            val present = verified.map(DiscoveredPreview::id).toSet()
            for ((id, entry) in prior) {
                if (id !in present) {
                    updated[id] = PreviewObservation(entry.metadata, bundled.revision, PreviewAvailability.UNAVAILABLE,
                        entry.observedOfficialChineseTitle)
                }
            }
        }
        val success = if (complete) completeSuccess + (programmeId to now) else completeSuccess
        val poster = (posters[programmeId] ?: ArtworkMetadata.Missing).receive(result.poster)
        val nextPosters = if (poster == ArtworkMetadata.Missing) posters else posters + (programmeId to poster)
        return PreviewCatalogueState(updated, success, nextPosters) to complete
    }

    fun encode(): String = JSONObject().put("schema_version", 1)
        .put("storefront", PUBLIC_CATALOGUE_STOREFRONT).put("locale", PUBLIC_CATALOGUE_LOCALE)
        .put("complete_success", JSONObject(completeSuccess.mapValues { it.value.toString() }))
        .put("observations", JSONArray(observations.values.map {
            it.metadata.encode().put("bundled_revision", it.bundledRevision)
                .put("availability", it.availability.name.lowercase())
                .put("observed_official_title_zh_cn", it.officialChineseTitle ?: JSONObject.NULL)
        })).toString()

    companion object {
        fun decode(text: String, bundled: BundledPreviewCatalogue, programmes: ProgrammeCatalogue): PreviewCatalogueState {
            val root = JSONObject(text)
            require(root.positiveInteger("schema_version") == 1L &&
                root.readText("storefront") == PUBLIC_CATALOGUE_STOREFRONT &&
                root.readText("locale") == PUBLIC_CATALOGUE_LOCALE) { "Unsupported private Preview catalogue schema or context." }
            val records = root.getJSONArray("observations").objects().map {
                val metadata = readPreviewMetadata(it)
                val owner = bundled.records[metadata.id]?.programmeId
                require(programmes.find(metadata.programmeId) != null && programmes.find(metadata.id) == null &&
                    (owner == null || owner == metadata.programmeId)) { "Invalid private Preview association." }
                val availability = when (it.readText("availability")) {
                    "available" -> PreviewAvailability.AVAILABLE
                    "unavailable" -> PreviewAvailability.UNAVAILABLE
                    else -> throw IllegalArgumentException("Invalid private Preview availability.")
                }
                PreviewObservation(metadata, it.readRevision("bundled_revision"), availability,
                    it.readText("observed_official_title_zh_cn"))
            }
            val time = root.getJSONObject("complete_success")
            val success = time.keys().asSequence().associateWith {
                require(programmes.find(it) != null)
                Instant.parse(requireNotNull(time.readText(it)))
            }
            return PreviewCatalogueState(records.uniqueBy { it.metadata.id }, success)
        }
    }
}

private fun readPreviewMetadata(record: JSONObject): PreviewMetadata {
    val duration = record.positiveInteger("duration_seconds")
    require(record.isNull("duration_seconds") || duration != null) { "Invalid Preview duration." }
    return PreviewMetadata(
        requireNotNull(record.readText("id")), requireNotNull(record.readText("programme_id")),
        requireNotNull(record.readText("title")), record.readText("official_title_zh_cn"),
        record.readText("display_title_zh_cn"), record.readText("display_title_zh_cn_source"), duration,
    )
}

private fun JSONObject.readText(key: String): String? =
    if (isNull(key)) null else requireNotNull(opt(key) as? String) { "Invalid Preview catalogue text field." }

private fun JSONObject.readRevision(key: String): Int =
    requireNotNull(positiveInteger(key)?.takeIf { it <= Int.MAX_VALUE }) { "Invalid Preview catalogue revision." }.toInt()

private fun PreviewMetadata.encode() = JSONObject().put("id", id).put("programme_id", programmeId).put("title", title)
    .put("official_title_zh_cn", officialChineseTitle ?: JSONObject.NULL)
    .put("display_title_zh_cn", approvedChineseTitle ?: JSONObject.NULL)
    .put("display_title_zh_cn_source", chineseTitleSource ?: JSONObject.NULL)
    .put("duration_seconds", durationSeconds ?: JSONObject.NULL)

private fun <T> List<T>.uniqueBy(id: (T) -> String): Map<String, T> =
    associateBy(id).also { require(it.size == size) { "Duplicate Preview identity." } }
