package io.github.aud_sin.presto.tv.geoip

import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneOffset
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class GeoIpCooldown(val durationMs: Long, val persistent: Boolean)

internal fun geoIpCooldown(failure: GeoIpOutcome.Failure, utc: Long): GeoIpCooldown? {
    val retryAfter = failure.retryAfter
    return when {
        failure.status == 429 -> GeoIpCooldown(retryDelay(retryAfter, utc)?.takeIf { it > 0 } ?: 60_000L, true)
        failure.status == 503 -> retryDelay(retryAfter, utc)?.let { GeoIpCooldown(it, true) }
            ?: GeoIpCooldown(30_000L, false)
        failure.status in 500..599 || failure.category == GeoIpFailure.TIMEOUT ||
            failure.category == GeoIpFailure.TRANSPORT -> GeoIpCooldown(30_000L, false)
        else -> null
    }
}

private val httpDateFormats = listOf(
    "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
    "EEEE, dd-MMM-yy HH:mm:ss 'GMT'",
    "EEE MMM d HH:mm:ss yyyy",
)

private fun retryDelay(header: String?, utc: Long): Long? {
    val value = header?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (value.all { it in '0'..'9' }) {
        val seconds = value.trimStart('0').ifEmpty { "0" }.toLongOrNull() ?: Long.MAX_VALUE
        return if (seconds > Long.MAX_VALUE / 1000) Long.MAX_VALUE else seconds * 1000
    }
    if (value.length > 40) return null
    for (pattern in httpDateFormats) {
        val formatter = SimpleDateFormat(pattern, Locale.UK).apply {
            timeZone = TimeZone.getTimeZone("GMT")
            isLenient = false
            if (pattern.startsWith("EEEE")) {
                val pivot = Instant.ofEpochMilli(utc).atOffset(ZoneOffset.UTC).minusYears(50)
                set2DigitYearStart(Date.from(pivot.toInstant()))
            }
        }
        val position = ParsePosition(0)
        val date = formatter.parse(value, position)
        if (date != null && position.index == value.length) return if (date.time > utc) date.time - utc else 0
    }
    return null
}
