package io.github.aud_sin.presto.tv.cdn

import java.io.IOException
import java.util.Locale
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal enum class PopNamespace(
    val provider: CdnProvider,
    val id: String,
    val assetPath: String,
    private val codePattern: Regex,
) {
    FASTLY(CdnProvider.FASTLY, "fastly_pop", "cdn/fastly-pops.json", Regex("[A-Za-z]{3}")),
    APPLE(CdnProvider.APPLE, "apple_location", "cdn/apple-locations.json", Regex("[A-Za-z]{5}"));

    fun code(value: String): PopCode? {
        if (!codePattern.matches(value)) return null
        val canonical = when (this) {
            FASTLY -> value.uppercase(Locale.ROOT)
            APPLE -> value.lowercase(Locale.ROOT)
        }
        return PopCode(this, canonical)
    }
}

internal data class PopCode(val namespace: PopNamespace, val value: String)
internal data class PopMappingVersion(val schemaVersion: Int, val dataRevision: Int)
internal data class PopName(val en: String, val zhCn: String)
internal enum class PopGranularity { CITY, REGION }

internal data class MappedPop(
    val city: PopName?,
    val region: PopName?,
    val countryCode: String,
    val country: PopName,
    val granularity: PopGranularity,
    val sourceRefs: List<String>,
    val mediaNamespaceUnverified: Boolean,
    val sourceQualified: Boolean,
)

internal class PopMappings private constructor(private val datasets: Map<PopNamespace, Dataset>) {

    fun version(namespace: PopNamespace): PopMappingVersion? = datasets[namespace]?.version

    fun lookup(code: PopCode): MappedPop? = datasets[code.namespace]?.locations?.get(code.value)

    private data class Dataset(val version: PopMappingVersion, val locations: Map<String, MappedPop>)

    companion object {
        private const val SCHEMA_VERSION = 1
        private val countryCode = Regex("[A-Z]{2}")

        /** Read each bundled snapshot independently. Read and parse errors affect that namespace only. */
        fun load(readAsset: (String) -> String): PopMappings = PopMappings(buildMap {
            for (namespace in PopNamespace.entries) {
                readDataset(namespace, readAsset)?.let { put(namespace, it) }
            }
        })

        private fun readDataset(namespace: PopNamespace, readAsset: (String) -> String): Dataset? = try {
            parse(namespace, readAsset(namespace.assetPath))
        } catch (_: IOException) {
            null
        } catch (_: JSONException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun parse(namespace: PopNamespace, text: String): Dataset {
            val tokens = JSONTokener(text)
            val root = tokens.nextValue() as? JSONObject ?: throw JSONException("Invalid POP resource.")
            require(tokens.nextClean() == '\u0000')
            require(root.opt("schema_version") == SCHEMA_VERSION)
            val revision = root.opt("data_revision") as? Int ?: throw JSONException("Invalid data revision.")
            require(revision > 0)
            require(root.opt("provider") == namespace.provider.name.lowercase(Locale.ROOT))
            require(root.opt("code_namespace") == namespace.id)
            require(root.text("review_date").matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")))
            root.getJSONObject("rights_review").text("basis")
            val sources = root.getJSONObject("sources")
            val bases = root.getJSONArray("evidence_bases")
            val rows = root.getJSONArray("entries")
            require(rows.length() > 0)
            val locations = buildMap {
                for (index in 0 until rows.length()) {
                    val row = rows.getJSONObject(index)
                    val code = row.text("code")
                    require(namespace.code(code)?.value == code)
                    require(code !in this)
                    put(code, parseRow(row, namespace, sources, bases))
                }
            }
            return Dataset(PopMappingVersion(SCHEMA_VERSION, revision), locations)
        }

        private fun parseRow(
            row: JSONObject,
            namespace: PopNamespace,
            sources: JSONObject,
            bases: JSONArray,
        ): MappedPop {
            val granularity = when (row.text("granularity")) {
                "city" -> PopGranularity.CITY
                "region" -> PopGranularity.REGION
                else -> throw JSONException("Unsupported POP granularity.")
            }
            val city = row.readName("city")
            val region = row.readName("region")
            require(if (granularity == PopGranularity.CITY) city != null else city == null && region != null)
            val country = requireNotNull(row.readName("country"))
            val isoCode = row.text("country_code")
            require(countryCode.matches(isoCode))
            val refs = row.getJSONArray("source_refs").strings()
            require(refs.isNotEmpty() && refs.distinct().size == refs.size)
            require(refs.all { sources.optJSONObject(it) != null })
            val basis = row.opt("evidence_basis") as? Int ?: throw JSONException("Invalid evidence reference.")
            require((bases.get(basis) as? String)?.isNotBlank() == true)
            val qualifiers = row.optJSONArray("qualifications")?.strings().orEmpty()
            require(!row.has("qualifications") || row.optJSONArray("qualifications") != null)
            require(qualifiers.all { it == "media_namespace_unverified" || it == "source_qualified" })
            require(qualifiers.isEmpty() || namespace == PopNamespace.APPLE)
            return MappedPop(city, region, isoCode, country, granularity, refs,
                "media_namespace_unverified" in qualifiers, "source_qualified" in qualifiers)
        }

        private fun JSONObject.text(key: String): String =
            (opt(key) as? String)?.takeIf(String::isNotBlank) ?: throw JSONException("Missing POP field.")

        private fun JSONObject.readName(key: String): PopName? {
            if (get(key) == JSONObject.NULL) return null
            val name = getJSONObject(key)
            return PopName(name.text("en"), name.text("zh_cn"))
        }

        private fun JSONArray.strings(): List<String> = List(length()) {
            (get(it) as? String)?.takeIf(String::isNotBlank) ?: throw JSONException("Invalid POP metadata.")
        }
    }
}
