package io.github.aud_sin.presto.tv.geoip

import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import okio.buffer
import okio.source
import org.json.JSONArray
import org.json.JSONObject

internal interface GeoIpClock {
    fun utcMs(): Long
    fun elapsedMs(): Long
}

internal enum class GeoIpConsentState { UNDECIDED, DENIED, GRANTED }

internal data class GeoIpConsent(val state: GeoIpConsentState, val decisionUtcMs: Long)

internal enum class GeoIpFile(val filename: String) {
    CONSENT("consent.json"), CACHE("cache.json"), COOLDOWN("cooldown.json"),
}

internal interface GeoIpStagedWrite : AutoCloseable {
    fun commit()
}

internal interface GeoIpStorage {
    fun read(file: GeoIpFile): String?
    fun stage(file: GeoIpFile, text: String): GeoIpStagedWrite
    fun delete(file: GeoIpFile)
}

/** A single worker stages data beside the destination and commits with an atomic rename. */
internal class AtomicGeoIpStorage(private val directory: File) : GeoIpStorage {
    override fun read(file: GeoIpFile): String? = try {
        directory.resolve(file.filename).source().buffer().use {
            if (it.request(MAX_SNAPSHOT_BYTES + 1)) null
            else it.readByteArray().decodeToString(throwOnInvalidSequence = true)
        }
    } catch (_: FileNotFoundException) {
        null
    }

    override fun stage(file: GeoIpFile, text: String): GeoIpStagedWrite {
        val destination = directory.resolve(file.filename)
        val staging = directory.resolve("${file.filename}.new")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("GeoIP storage is unavailable.")
        try {
            FileOutputStream(staging).use {
                it.write(text.encodeToByteArray())
                it.fd.sync()
            }
        } catch (error: IOException) {
            staging.delete()
            throw error
        }
        return object : GeoIpStagedWrite {
            override fun commit() {
                Files.move(staging.toPath(), destination.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            }

            override fun close() {
                staging.delete()
            }
        }
    }

    override fun delete(file: GeoIpFile) {
        var failure: IOException? = null
        for (suffix in listOf("", ".new", ".bak")) {
            try {
                Files.deleteIfExists(directory.resolve(file.filename + suffix).toPath())
            } catch (error: IOException) {
                failure = error
            }
        }
        failure?.let { throw it }
    }

    private companion object {
        const val MAX_SNAPSHOT_BYTES = 1_048_576L
    }
}

internal const val GEO_IP_CAPACITY = 256
internal const val POSITIVE_TTL_MS = 86_400_000L
internal const val NEGATIVE_TTL_MS = 300_000L

internal fun geoIpDeadline(start: Long, duration: Long): Long =
    if (start > Long.MAX_VALUE - duration) Long.MAX_VALUE else start + duration

internal data class GeoIpRecord(
    val key: GeoIpKey,
    val geography: GeoIpGeography,
    val acquiredUtcMs: Long,
    val expiresElapsedMs: Long,
    var lastAccessUtcMs: Long = acquiredUtcMs,
) {
    val expiresUtcMs: Long get() = geoIpDeadline(acquiredUtcMs, POSITIVE_TTL_MS)

    fun expired(utc: Long, elapsed: Long) = utc >= expiresUtcMs || elapsed >= expiresElapsedMs
}

internal data class StoredGeoIpCooldown(val receivedUtcMs: Long, val retryNotBeforeUtcMs: Long)

internal class GeoIpSnapshots(private val storage: GeoIpStorage, private val noticeVersion: String) {
    fun consent(now: Long): GeoIpConsent? {
        val json = read(GeoIpFile.CONSENT) ?: return null
        if (json.opt("source") != GEO_IP_PROVIDER) return null
        val version = (json.opt("notice_version") as? String)?.takeIf { it.isNotBlank() } ?: return null
        val state = when (json.opt("state")) {
            "granted" -> GeoIpConsentState.GRANTED.takeIf { version == noticeVersion } ?: return null
            "denied" -> GeoIpConsentState.DENIED
            else -> return null
        }
        return GeoIpConsent(state, json.timestamp("decision_at")
            ?.takeIf { state == GeoIpConsentState.DENIED || it <= now } ?: return null)
    }

    fun records(utc: Long, elapsed: Long): List<GeoIpRecord> {
        val array = read(GeoIpFile.CACHE)?.optJSONArray("entries") ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val json = array.optJSONObject(index) ?: return@mapNotNull null
            val address = (json.opt("ip") as? String)?.let(GeoIpAddress::parse) ?: return@mapNotNull null
            if (json.opt("source") != GEO_IP_PROVIDER || json.opt("ip_version") != address.family) {
                return@mapNotNull null
            }
            val acquired = json.timestamp("queried_at") ?: return@mapNotNull null
            if (acquired > utc || utc - acquired >= POSITIVE_TTL_MS) return@mapNotNull null
            val country = geoIpCountryCode(json.opt("country_code")) ?: return@mapNotNull null
            val geography = GeoIpGeography(country, geoIpPlace(json.opt("country_name")),
                geoIpPlace(json.opt("region")), geoIpPlace(json.opt("city")), json.opt("is_proxy") as? Boolean)
            val accessed = json.timestamp("last_accessed_at")?.takeIf { it in acquired..utc } ?: acquired
            GeoIpRecord(GeoIpKey(GEO_IP_PROVIDER, address), geography, acquired,
                geoIpDeadline(elapsed, POSITIVE_TTL_MS - (utc - acquired)), accessed)
        }
    }

    fun cooldown(): StoredGeoIpCooldown? {
        val json = read(GeoIpFile.COOLDOWN) ?: return null
        if (json.opt("source") != GEO_IP_PROVIDER) return null
        val received = json.timestamp("received_at") ?: return null
        val expiry = json.timestamp("retry_not_before") ?: return null
        return StoredGeoIpCooldown(received, expiry).takeIf { expiry > received }
    }

    fun encodeConsent(consent: GeoIpConsent): String = schema().put("source", GEO_IP_PROVIDER)
        .put("notice_version", noticeVersion).put("decision_at", consent.decisionUtcMs)
        .put("state", if (consent.state == GeoIpConsentState.GRANTED) "granted" else "denied").toString()

    fun encodeRecords(records: List<GeoIpRecord>): String = schema().put("entries", JSONArray().apply {
        for (entry in records) {
            val geography = entry.geography
            put(JSONObject().put("source", entry.key.provider).put("ip", entry.key.address.text)
                .put("ip_version", entry.key.address.family).put("queried_at", entry.acquiredUtcMs)
                .put("last_accessed_at", entry.lastAccessUtcMs).put("country_code", geography.countryCode)
                .put("country_name", geography.countryName ?: JSONObject.NULL).put("city", geography.city ?: JSONObject.NULL)
                .put("region", geography.region ?: JSONObject.NULL).put("is_proxy", geography.isProxy ?: JSONObject.NULL))
        }
    }).toString()

    fun encodeCooldown(cooldown: StoredGeoIpCooldown): String = schema().put("source", GEO_IP_PROVIDER)
        .put("received_at", cooldown.receivedUtcMs).put("retry_not_before", cooldown.retryNotBeforeUtcMs).toString()

    private fun read(file: GeoIpFile): JSONObject? =
        runCatching { storage.read(file) }.getOrNull()?.let(::strictGeoIpJson)
            ?.takeIf { it.opt("schema_version") == 1 }

    private fun schema() = JSONObject().put("schema_version", 1)

    private fun JSONObject.timestamp(field: String): Long? = when (val value = opt(field)) {
        is Int -> value.toLong().takeIf { it > 0 }
        is Long -> value.takeIf { it > 0 }
        else -> null
    }
}
