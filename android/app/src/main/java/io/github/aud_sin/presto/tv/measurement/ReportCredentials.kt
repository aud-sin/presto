package io.github.aud_sin.presto.tv.measurement

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

private val privateText = Regex(
    """(?i)(://|%3a%2f%2f|\?|%3f|\b(?:bearer|basic)\s+\S|(?:authorization|cookie|token|signature|credential|api[-_]?key|password|sessionid)\s*[:=])""",
)
private val privateKey = Regex(
    """(?i)(?:proxy[_-]?)?authorization|(?:set[_-]?)?cookie|(?:access[_-]?|refresh[_-]?|auth[_-]?)?token|signature|credentials?|api[_-]?key|password|(?:signed|request)[_-]?url|(?:raw[_-]?)?query(?:[_-]?params)?|ordinary_configuration|local_version""",
)

internal fun containsPrivateReportText(text: String): Boolean = privateText.containsMatchIn(text)

// Existing Schema 3 reports are exported intact. A historical report with credential material
// cannot be written as a full export, and arbitrary response data is never treated as a DNS endpoint.
internal fun checkFullReportCredentials(report: JSONObject, catalogues: Catalogues) {
    val endpoints = catalogues.profiles.mapNotNull { it.endpoint }.toSet()
    fun check(value: Any?, key: String? = null) {
        when (value) {
            is JSONObject -> for (name in value.keys()) {
                if (privateKey.matches(name) || containsPrivateReportText(name)) unsafeReport()
                check(value.get(name), name)
            }
            is JSONArray -> for (index in 0 until value.length()) check(value.get(index))
            is String -> if (containsPrivateReportText(value) && !(key == "endpoint" && value in endpoints)) unsafeReport()
        }
    }
    check(report)
}

private fun unsafeReport(): Nothing = throw IOException("The report contains private request or authentication data.")
