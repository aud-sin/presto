package io.github.aud_sin.presto.tv.measurement

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal enum class ProgrammeType(val path: String, val identity: String) {
    SHOW("show", "Show"), MOVIE("movie", "Movie"),
}

internal enum class ProgrammeStatus { ACTIVE, LEGACY }

internal data class Programme(
    val id: String,
    val title: String,
    val type: ProgrammeType = ProgrammeType.SHOW,
    val canonicalUrl: String? = null,
    val simplifiedChineseTitle: String? = null,
    val status: ProgrammeStatus = ProgrammeStatus.ACTIVE,
    val poster: ArtworkMetadata = ArtworkMetadata.Missing,
) {
    fun displayTitle(simplifiedChinese: Boolean) = simplifiedChineseTitle?.takeIf { simplifiedChinese } ?: title

    fun canonicalDetailUrl() = canonicalUrl?.toHttpUrlOrNull()?.takeIf { url ->
        url.isHttps && url.host == "tv.apple.com" && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null &&
            url.pathSegments.size == 4 && url.pathSegments.take(2) == listOf("us", type.path) &&
            url.pathSegments[2].isNotBlank() && url.pathSegments.last() == id
    }
}

internal data class ProgrammeCatalogue(
    val revision: Int,
    val programmes: List<Programme>,
    val displayOrder: Map<String, List<String>>,
    val automaticPriority: List<String>,
) {
    private val byId = programmes.associateBy(Programme::id)
    private val activeIds = programmes.filter { it.status == ProgrammeStatus.ACTIVE }.map(Programme::id).toSet()

    init {
        require(revision > 0 && byId.size == programmes.size) { "Invalid programme catalogue revision or IDs." }
        require(displayOrder.keys == setOf("zh-CN", "en-GB") &&
            displayOrder.values.all { it.size == activeIds.size && it.toSet() == activeIds }) {
            "Each programme display order must contain all Active IDs exactly once."
        }
        require(automaticPriority.size in 1..3 && automaticPriority.distinct() == automaticPriority &&
            automaticPriority.all { it in activeIds }) { "Invalid Automatic programme priorities." }
    }

    fun find(id: String?): Programme? = byId[id]

    fun isActive(id: String) = id in activeIds

    fun displayed(simplifiedChinese: Boolean) =
        displayOrder.getValue(if (simplifiedChinese) "zh-CN" else "en-GB").map(byId::getValue)

    fun automaticCandidates() = automaticPriority.map(byId::getValue)

    fun displayTitle(id: String?, simplifiedChinese: Boolean, savedTitle: String? = null): String? =
        find(id)?.displayTitle(simplifiedChinese) ?: savedTitle?.takeIf(String::isNotBlank) ?: id

    companion object {
        const val ASSET_PATH = "programmes.json"

        fun load(readAsset: (String) -> String): ProgrammeCatalogue {
            val root = JSONObject(readAsset(ASSET_PATH))
            require(root.getInt("schema_version") == 1) { "Unsupported programme catalogue schema." }
            val order = root.getJSONObject("display_order")
            return ProgrammeCatalogue(
                root.getInt("catalogue_revision"),
                root.getJSONArray("programmes").objects().map(::readProgramme),
                order.keys().asSequence().associateWith { order.getJSONArray(it).strings() },
                root.getJSONArray("automatic_priority").strings(),
            )
        }

        private fun readProgramme(record: JSONObject): Programme {
            val id = requireNotNull(stableId(record.getString("id")))
            val type = ProgrammeType.entries.single { it.path == record.getString("type") }
            val url = record.getString("canonical_url")
            val title = record.getString("title")
            val chineseTitle = record.optionalString("display_title_zh_cn")
            val source = record.optionalString("display_title_zh_cn_source")
            val status = ProgrammeStatus.valueOf(record.getString("status").uppercase())
            require(title.isNotBlank() && (chineseTitle == null && source == null && status == ProgrammeStatus.LEGACY ||
                !chineseTitle.isNullOrBlank() && source == "douban_user_provided") &&
                record.has("official_title_zh_cn") && record.isNull("official_title_zh_cn")) {
                "Invalid programme display metadata."
            }
            val programme = Programme(id, title, type, url, chineseTitle, status,
                catalogueArtwork(record.opt("artwork"), ArtworkSource.POSTER))
            val canonical = requireNotNull(programme.canonicalDetailUrl()) { "Invalid canonical programme URL." }
            return programme.copy(canonicalUrl = canonical.toString())
        }
    }
}
