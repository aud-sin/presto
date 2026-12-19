package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.network.ProbeControl
import java.nio.ByteBuffer
import java.time.Instant
import java.nio.charset.CharacterCodingException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONException
import org.json.JSONObject

internal const val PUBLIC_CATALOGUE_ORIGIN = "https://tv.apple.com"
internal const val PUBLIC_CATALOGUE_STOREFRONT = "143441"
internal const val PUBLIC_CATALOGUE_LOCALE = "en-US"
private const val CATALOGUE_PARAMETERS =
    "caller=web&pfm=web&locale=$PUBLIC_CATALOGUE_LOCALE&sf=$PUBLIC_CATALOGUE_STOREFRONT&v=100&utscf=OjAAAAAAAAA~&utsk=6e3013c6d6fae3c2::::::235656c069bb0efb"
private val metadataRedirects = setOf(301, 302, 303, 307, 308)
private val queryInTitle = Regex("""\?[A-Za-z0-9_.~-]+=""")

internal fun safePreviewTitle(title: String): Boolean =
    title.isNotBlank() && title.length <= 512 && title.none(Char::isISOControl) &&
        !queryInTitle.containsMatchIn(title) && !containsPrivateReportText(title.replace("?", ""))

internal fun publicCatalogueUrl(programme: Programme): HttpUrl {
    require(stableId(programme.id) != null) { "Invalid programme identity." }
    return "https://uts-api.itunes.apple.com/uts/v3/${programme.type.path}s/${programme.id}?$CATALOGUE_PARAMETERS".toHttpUrl()
}

internal enum class PublicRequestFailure {
    CANDIDATE, ACCESS_DENIED, AUTHENTICATION, RATE_LIMITED, GLOBAL,
}

internal inline fun readPublicMetadata(
    initial: HttpUrl, kind: String, origin: String? = null, request: (HttpTask) -> HttpReply,
): Pair<String, HttpUrl> {
    var url = initial
    repeat(4) {
        val reply = request(HttpTask(url, kind, DISCOVERY_LIMIT, keepBody = true, origin = origin))
        if (reply.transfer.outcome == Outcome.COMPLETE) {
            val text = try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(reply.body)).toString()
            } catch (_: CharacterCodingException) {
                throw DiscoveryFailure("The metadata response is not UTF-8 text.", requestFailure = PublicRequestFailure.CANDIDATE)
            }
            return text to url
        }
        val location = reply.location
        if (reply.transfer.outcome == Outcome.HTTP_ERROR && reply.transfer.status in metadataRedirects && location != null) {
            url = appleAsset(url.resolve(location))
                ?: throw DiscoveryFailure("The discovery redirect was outside Apple HTTPS assets.")
        } else {
            val failure = when (reply.transfer.status) {
                401, 407 -> PublicRequestFailure.AUTHENTICATION
                403, 451 -> PublicRequestFailure.ACCESS_DENIED
                429 -> PublicRequestFailure.RATE_LIMITED
                503 -> if (reply.retryAfter != null) PublicRequestFailure.RATE_LIMITED else PublicRequestFailure.GLOBAL
                404, 410 -> PublicRequestFailure.CANDIDATE
                else -> when (reply.transfer.outcome) {
                    Outcome.PAYLOAD_LIMIT -> PublicRequestFailure.CANDIDATE
                    Outcome.INVALID_RESPONSE -> if (reply.transfer.status == null) PublicRequestFailure.GLOBAL
                        else PublicRequestFailure.CANDIDATE
                    else -> PublicRequestFailure.GLOBAL
                }
            }
            throw DiscoveryFailure(reply.transfer.detail ?: "Discovery failed on ${url.host}.", reply.retryAfter, failure)
        }
    }
    throw DiscoveryFailure("The metadata redirect limit was reached.")
}

internal data class DiscoveredPreview(
    val id: String,
    val programmeId: String,
    val title: String?,
    val officialChineseTitle: String?,
    val durationSeconds: Long?,
    val shelfBackground: ArtworkMetadata = ArtworkMetadata.Missing,
)

internal class PreviewDiscoveryResult(
    val programmeId: String,
    val complete: Boolean,
    val previews: List<DiscoveredPreview>,
    val assets: Map<String, PreviewMediaAssets>,
    val poster: ArtworkMetadata = ArtworkMetadata.Missing,
    val assetsFreshUntil: Instant? = null,
)

// Transport addresses belong to the discovery result and have no persistence representation.
internal class PreviewMediaAssets(val hlsMasters: List<HttpUrl>)

internal class PublicPreviewDiscovery(private val request: (HttpTask, ProbeControl) -> HttpReply) {
    fun discover(programme: Programme, control: ProbeControl): PreviewDiscoveryResult {
        var freshUntil: Instant? = null
        val url = publicCatalogueUrl(programme)
        val (body, effective) = readPublicMetadata(url, "catalogue", PUBLIC_CATALOGUE_ORIGIN) {
            control.stopReason?.let { throw DiscoveryFailure(it) }
            request(it, control).also { reply -> freshUntil = reply.freshUntilUtc }
        }
        control.stopReason?.let { throw DiscoveryFailure(it) }
        return try {
            val result = previewCollection(JSONObject(body), programme)
            PreviewDiscoveryResult(result.programmeId, result.complete, result.previews, result.assets,
                result.poster, freshUntil.takeIf { effective == url })
        } catch (_: JSONException) {
            throw DiscoveryFailure("The public catalogue response could not be parsed.")
        }
    }
}

internal fun previewCollection(json: JSONObject, programme: Programme): PreviewDiscoveryResult {
    val data = json.optJSONObject("data") ?: throw DiscoveryFailure("The public catalogue returned no programme data.")
    val content = data.optJSONObject("content")
    if ((!data.isNull("content") && content == null) ||
        (content != null && (content.conflicts("id", programme.id) || content.conflicts("type", programme.type.identity)))) {
        throw DiscoveryFailure("The public catalogue returned a different programme identity or type.")
    }
    val canvas = data.optJSONObject("canvas")
    val shelves = canvas?.optJSONArray("shelves")
    val matching = (0 until (shelves?.length() ?: 0)).mapNotNull { shelves?.optJSONObject(it) }
        .filter { it.optionalString("id") == "uts.col.Trailers.${programme.id}" }
    if (matching.isEmpty()) throw DiscoveryFailure("The public catalogue returned no identifiable trailer collection.")
    val poster = if (content?.opt("id") == programme.id && content.opt("type") == programme.type.identity) {
        catalogueArtwork(content.opt("images"), ArtworkSource.POSTER, discovery = true)
    } else ArtworkMetadata.Missing

    var complete = matching.size == 1 && !json.hasContinuation() && !data.hasContinuation() &&
        (json.isNull("errors") || json.optJSONArray("errors")?.length() == 0) &&
        (data.isNull("errors") || data.optJSONArray("errors")?.length() == 0) &&
        canvas?.hasContinuation() == false && (0 until shelves!!.length()).all { shelves.optJSONObject(it) != null }
    val records = linkedMapOf<String, DiscoveredPreview>()
    val assets = mutableMapOf<String, PreviewMediaAssets>()
    val ambiguous = mutableSetOf<String>()
    for (shelf in matching) {
        if (shelf.conflictsWithParent(programme)) {
            complete = false
            continue
        }
        val items = shelf.optJSONArray("items")
        if (items == null) {
            complete = false
            continue
        }
        if (shelf.hasContinuation(items.length())) complete = false
        for (index in 0 until items.length()) {
            val item = items.optJSONObject(index)
            val id = stableId(item?.optionalString("id"))
            if (item == null || id == null || id == programme.id || item.opt("type") != "Preview" ||
                item.conflicts("previewId", id) || item.conflictsWithParent(programme)
            ) {
                complete = false
                id?.let(ambiguous::add)
                continue
            }
            val title = item.optionalString("title")?.takeIf(::safePreviewTitle)
            if (title == null) complete = false
            val record = DiscoveredPreview(id, programme.id, title,
                item.optionalString("title_zh_cn")?.takeIf(::safePreviewTitle),
                item.positiveInteger("duration"),
            )
            val previous = records.putIfAbsent(id, record)
            if (previous != null && previous.copy(shelfBackground = record.shelfBackground) != record) {
                complete = false
                ambiguous += id
            } else {
                val artwork = catalogueArtwork(item.opt("images"), ArtworkSource.SHELF_BACKGROUND, discovery = true)
                records[id] = record.copy(shelfBackground = (previous?.shelfBackground ?: ArtworkMetadata.Missing)
                    .receive(artwork))
            }
            val playables = item.optJSONArray("playables")
            val urls = (0 until (playables?.length() ?: 0)).mapNotNull { playables?.optJSONObject(it) }
                .mapNotNull(::publicPreviewHls)
            if (urls.isNotEmpty()) {
                assets[id] = PreviewMediaAssets((assets[id]?.hlsMasters.orEmpty() + urls).distinct())
            }
        }
    }
    ambiguous.forEach { id ->
        records.remove(id)
        assets.remove(id)
    }
    return PreviewDiscoveryResult(programme.id, complete, records.values.toList(), assets.toMap(), poster)
}

internal fun JSONObject.positiveInteger(key: String): Long? =
    when (val value = opt(key)) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }?.takeIf { it > 0 }

private fun JSONObject.hasContinuation(itemCount: Int? = null): Boolean {
    for (key in listOf("next", "nextPage", "nextPageToken", "nextToken", "nextCursor", "continuation", "continuationToken", "cursor")) {
        if (!isNull(key) && opt(key) != "") return true
    }
    for (key in listOf("hasMore", "hasNext", "hasNextPage")) {
        if (!isNull(key) && opt(key) != false) return true
    }
    for (key in listOf("pagination", "pageInfo", "paging")) {
        if (isNull(key)) continue
        val page = optJSONObject(key) ?: return true
        if (page.hasContinuation(itemCount)) return true
    }
    if (!isNull("offset") && opt("offset") != 0) return true
    if (itemCount == null) return false
    return listOf("total", "totalCount", "totalItemCount").any { key ->
        !isNull(key) && opt(key) != itemCount
    }
}
