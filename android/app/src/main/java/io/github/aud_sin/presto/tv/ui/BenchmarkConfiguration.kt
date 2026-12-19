package io.github.aud_sin.presto.tv.ui

import android.content.Context
import io.github.aud_sin.presto.tv.measurement.AssetSelection
import io.github.aud_sin.presto.tv.measurement.BenchmarkMode
import io.github.aud_sin.presto.tv.measurement.BenchmarkSettings
import io.github.aud_sin.presto.tv.measurement.CandidateOrder
import io.github.aud_sin.presto.tv.measurement.Catalogues
import io.github.aud_sin.presto.tv.measurement.CurrentNetworkDns
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsRecordType
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.ExecutionPolicy
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.optionalString
import io.github.aud_sin.presto.tv.measurement.stableId
import io.github.aud_sin.presto.tv.measurement.strings
import io.github.aud_sin.presto.tv.measurement.entries
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal enum class MediaFamilies(val values: List<Int>) {
    IPV4(listOf(4)), IPV6(listOf(6)), BOTH(listOf(4, 6)),
}

internal enum class PhysicalPreference(val transport: String) {
    WIFI("Wi-Fi"), ETHERNET("Ethernet"),
}

internal data class BenchmarkConfiguration(
    val dns: Set<String> = setOf(CurrentNetworkDns.id),
    val network: PhysicalPreference? = null,
    val programme: String? = null,
    val preview: String? = null,
    val resolution: Pair<Int, Int>? = null,
    val media: MediaFamilies = MediaFamilies.IPV4,
    val extraRecords: Boolean = false,
    val rounds: Int = 1,
    val segments: Int = 1,
    val order: CandidateOrder = CandidateOrder.RANDOM,
    val paceMs: Int = 0,
) {
    fun settings() = BenchmarkSettings(
        BenchmarkMode.STANDARD, rounds, segments, ExecutionPolicy.Ordinary, order = order, paceMs = paceMs,
        families = media.values,
        recordTypes = DnsRecordType.entries.filter { extraRecords || it.family in media.values },
    )

    fun selection() = AssetSelection(preview = preview, resolution = resolution)

    fun selectProgramme(id: String?) = if (programme == id) this else copy(programme = id, preview = null)

    fun resolveDns(catalogues: Catalogues, history: Boolean = false): List<DnsSelection> {
        val available = listOf(CurrentNetworkDns) +
            if (history) catalogues.profiles else catalogues.activeProfiles.values.flatten()
        return if (history) {
            val byId = available.associateBy { it.id }
            dns.mapNotNull(byId::get)
        } else available.filter { it.id in dns }
    }

    fun unresolvedDns(catalogues: Catalogues): Set<String> =
        dns - resolveDns(catalogues).map { it.id }.toSet()

    fun unavailableProgramme(catalogues: Catalogues): String? =
        programme?.takeUnless(catalogues.programmeCatalogue::isActive)

    fun canStart(catalogues: Catalogues, history: Boolean = false): Boolean =
        unavailableProgramme(catalogues) == null &&
            dns.isNotEmpty() && resolveDns(catalogues, history).size == dns.size

    fun toggleDns(id: String) = copy(dns = if (id in dns) dns - id else dns + id)

    fun toggleService(profiles: List<ResolverProfile>): BenchmarkConfiguration {
        val serviceIds = profiles.map { it.id }.toSet()
        if (serviceIds.any { it in dns }) return copy(dns = dns - serviceIds)
        val default = profiles.defaultProfile() ?: return this
        return toggleDns(default.id)
    }

    fun encode(): String = JSONObject().apply {
        put("dns", JSONArray(dns.toList()))
        put("network", network?.name)
        put("programme", programme)
        put("preview", preview)
        resolution?.let { put("width", it.first); put("height", it.second) }
        put("media", media.name)
        put("extraRecords", extraRecords)
        put("rounds", rounds)
        put("segments", segments)
        put("order", order.name)
        put("paceMs", paceMs)
    }.toString()

    fun originalRecord(profiles: List<DnsSelection>): JSONObject =
        JSONObject(copy(dns = profiles.map { it.id }.toSet()).encode())

    companion object {
        fun restoreExact(saved: JSONObject): BenchmarkConfiguration? {
            val configuration = restore(saved.toString())
            val encoded = JSONObject(configuration.encode())
            val keys = encoded.keys().asSequence().toSet()
            if (saved.keys().asSequence().toSet() != keys) return null
            return configuration.takeIf {
                keys.all { key ->
                    val original = saved.get(key)
                    val restored = encoded.get(key)
                    if (original is JSONArray && restored is JSONArray) original.entries() == restored.entries()
                    else original == restored
                }
            }
        }

        fun restore(raw: String?): BenchmarkConfiguration {
            if (raw == null) return BenchmarkConfiguration()
            return try {
                val json = JSONObject(raw)
                val programme = stableId(json.optionalString("programme"))
                val dns = json.getJSONArray("dns").strings().toSet()
                val width = json.optInt("width")
                val height = json.optInt("height")
                BenchmarkConfiguration(
                    dns = dns,
                    network = PhysicalPreference.entries.firstOrNull { it.name == json.optString("network") },
                    programme = programme,
                    preview = programme?.let { stableId(json.optionalString("preview")) },
                    resolution = (width to height).takeIf { width > 0 && height > 0 },
                    media = MediaFamilies.entries.firstOrNull { it.name == json.optString("media") } ?: MediaFamilies.IPV4,
                    extraRecords = json.optBoolean("extraRecords"),
                    rounds = json.optInt("rounds", 1).coerceIn(1, 30),
                    segments = json.optInt("segments", 1).coerceIn(1, 20),
                    order = CandidateOrder.entries.firstOrNull { it.name == json.optString("order") } ?: CandidateOrder.RANDOM,
                    paceMs = json.optInt("paceMs").coerceIn(0, 10_000),
                )
            } catch (_: JSONException) {
                BenchmarkConfiguration()
            }
        }
    }
}

internal fun List<ResolverProfile>.defaultProfile() = firstOrNull { it.protocol == DnsProtocol.UDP && it.family == 4 }

internal class BenchmarkConfigurationStore(context: Context) {
    private val preferences = context.getSharedPreferences("benchmark_configuration", Context.MODE_PRIVATE)

    fun load() = BenchmarkConfiguration.restore(preferences.getString("configuration", null))

    fun save(configuration: BenchmarkConfiguration) {
        preferences.edit().putString("configuration", configuration.encode()).apply()
    }
}
