package io.github.aud_sin.presto.tv

import io.github.aud_sin.presto.tv.measurement.AssetSelection
import io.github.aud_sin.presto.tv.measurement.stableId
import java.io.File
import org.json.JSONObject

internal data class FixedBenchmarkInput(val programme: String, val selection: AssetSelection)

internal fun fixedBenchmarkInput(files: File, debuggable: Boolean): FixedBenchmarkInput? {
    val file = files.resolve("presto-benchmark.json")
    if (!debuggable || !file.exists()) return null
    require(file.length() in 1..16_384)
    val json = JSONObject(file.readText())
    require(json.keys().asSequence().all { it in setOf("programme", "preview", "variant", "pathway", "sequences") })
    fun id(key: String): String? = if (json.has(key)) requireNotNull(stableId(json.opt(key) as? String)) else null
    val sequence = if (json.has("sequences")) json.getJSONArray("sequences") else null
    val sequences = sequence?.let { list ->
        require(list.length() <= 20)
        List(list.length()) { index ->
            val value = list.get(index)
            require(value is Int || value is Long)
            (value as Number).toLong()
        }
    }.orEmpty()
    return FixedBenchmarkInput(requireNotNull(id("programme")), AssetSelection(id("preview"), id("variant"), id("pathway"), sequences))
}
