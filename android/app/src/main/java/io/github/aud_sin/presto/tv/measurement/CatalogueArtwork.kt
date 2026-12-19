package io.github.aud_sin.presto.tv.measurement

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

internal enum class ArtworkSource(val field: String) {
    POSTER("posterArt"), SHELF_BACKGROUND("shelfImageBackground"),
}

internal enum class ArtworkRepresentation(val source: ArtworkSource, val width: Int, val height: Int) {
    POSTER(ArtworkSource.POSTER, 600, 900),
    HERO(ArtworkSource.SHELF_BACKGROUND, 1920, 1080),
    THUMBNAIL(ArtworkSource.SHELF_BACKGROUND, 640, 360),
}

internal sealed interface ArtworkMetadata {
    data object Missing : ArtworkMetadata
    data object Invalid : ArtworkMetadata
    data object Conflicting : ArtworkMetadata

    class Usable private constructor(val source: ArtworkSource, private val template: String) : ArtworkMetadata {
        fun url(representation: ArtworkRepresentation): HttpUrl? =
            if (representation.source != source) null else template
                .replace("{w}", representation.width.toString())
                .replace("{h}", representation.height.toString())
                .replace("{f}", "jpg").toHttpUrl()

        override fun equals(other: Any?) = other is Usable && source == other.source && template == other.template
        override fun hashCode() = 31 * source.hashCode() + template.hashCode()
        override fun toString() = "Usable Artwork"

        companion object {
            private const val ORIGIN = "https://is1-ssl.mzstatic.com/image/thumb/"
            private val poster = pattern("""CA\.TVA23C01""")
            private val shelf = pattern("(?:bb)?")

            private fun pattern(transform: String) =
                Regex(Regex.escape(ORIGIN) + """[a-zA-Z0-9_-]{1,128}/\{w\}x\{h\}""" + transform + """\.\{f\}""")

            fun parse(value: Any?, source: ArtworkSource): ArtworkMetadata {
                val pattern = if (source == ArtworkSource.POSTER) poster else shelf
                return when {
                    value == null || value === JSONObject.NULL -> Missing
                    value is String && pattern.matches(value) -> Usable(source, value)
                    else -> Invalid
                }
            }
        }
    }
}

internal fun catalogueArtwork(container: Any?, source: ArtworkSource, discovery: Boolean = false): ArtworkMetadata {
    if (container == null || container === JSONObject.NULL) return ArtworkMetadata.Missing
    val images = container as? JSONObject ?: return ArtworkMetadata.Invalid
    val field = images.opt(source.field) ?: return ArtworkMetadata.Missing
    return ArtworkMetadata.Usable.parse(
        if (!discovery || field === JSONObject.NULL) field
        else (field as? JSONObject)?.opt("url") ?: return ArtworkMetadata.Invalid, source,
    )
}

/** Keep a prior reference on omission. Contradictory evidence cannot authorise a request. */
internal fun ArtworkMetadata.receive(incoming: ArtworkMetadata): ArtworkMetadata = when {
    incoming == ArtworkMetadata.Missing || incoming == this -> this
    this == ArtworkMetadata.Missing -> incoming
    this == ArtworkMetadata.Conflicting || incoming == ArtworkMetadata.Conflicting -> ArtworkMetadata.Conflicting
    incoming == ArtworkMetadata.Invalid || this == ArtworkMetadata.Invalid -> ArtworkMetadata.Invalid
    else -> ArtworkMetadata.Conflicting
}
