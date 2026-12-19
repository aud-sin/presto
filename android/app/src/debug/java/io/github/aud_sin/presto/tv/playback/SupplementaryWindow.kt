package io.github.aud_sin.presto.tv.playback

import android.os.SystemClock
import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.util.UUID
import org.json.JSONObject

internal enum class SupplementaryScene(val exchanges: Int, val dns: Int, val connects: Int, val activeMs: Long) {
    S1(34, 10, 5, 45_000),
    S2(10, 8, 4, 50_000),
    S3(34, 10, 5, 45_000);

    val operations get() = exchanges + 2 * dns + connects
    val bytes get() = (exchanges + 4) * 262_144L
    val extras get() = if (this == S2) 3 else 4

    fun allocation() = JSONObject().put("operations", operations).put("bytes", bytes).put("ms", activeMs)
        .put("calls", exchanges).put("exchanges", exchanges).put("dnsQueries", dns)
        .put("dnsConnects", dns).put("httpsConnects", connects)
}

internal const val SUPPLEMENTARY_DIRECTORY = "checkpoint-v-supplementary"
internal const val SUPPLEMENTARY_ENTRY = "/dns/entry.m3u8"
internal val supplementaryResources = buildMap {
    put(SUPPLEMENTARY_ENTRY, 336L)
    put("/dns/video/index.m3u8", 552L)
    put("/dns/audio/index.m3u8", 529L)
    put("/dns/video/init.mp4", 831L)
    put("/dns/audio/init.mp4", 764L)
    val video = listOf(64817, 109189, 121349, 125810, 124635, 125818, 125281, 127216, 126937, 127136, 125898, 147039)
    val audio = listOf(24879, 24962, 24490, 24863, 24936, 24528, 24749, 24580, 24782, 24748, 24415, 24924, 376)
    for ((role, sizes) in listOf("video" to video, "audio" to audio)) {
        sizes.forEachIndexed { index, bytes ->
            put("/dns/$role/part-${index.toString().padStart(2, '0')}.m4s", bytes.toLong())
        }
    }
}

internal class SupplementaryQuota(private val scene: SupplementaryScene) {
    private val base = supplementaryResources.keys.filterTo(mutableSetOf()) {
        scene != SupplementaryScene.S2 || !it.endsWith(".m4s") || it.endsWith("/part-00.m4s")
    }
    private var extras = scene.extras

    fun take(path: String): Boolean {
        if (path !in supplementaryResources) return false
        if (base.remove(path)) return true
        if (extras == 0) return false
        extras--
        return true
    }
}

internal class SupplementaryAttempt(
    val window: String,
    val slot: String,
    val attempt: String,
    val session: String,
    val apk: String,
    val scene: SupplementaryScene,
    val repair: String,
) {
    fun matches(value: JSONObject): Boolean = listOf(
        "window" to window, "slot" to slot, "attempt" to attempt, "session" to session, "apk" to apk,
        "scene" to scene.name, "repair" to repair,
    ).all { (name, expected) -> value.optString(name, "") == expected }

    fun json() = JSONObject().put("window", window).put("slot", slot).put("attempt", attempt)
        .put("session", session).put("apk", apk).put("scene", scene.name).put("repair", repair)

    companion object {
        fun read(value: JSONObject): SupplementaryAttempt {
            val scene = SupplementaryScene.valueOf(value.getString("scene"))
            val slot = value.getString("slot")
            val repair = value.getString("repair")
            require(slot == scene.name && repair.isEmpty() || slot in setOf("A", "B") && isUuid(repair))
            val window = value.getString("window")
            val attempt = value.getString("attempt")
            val session = value.getString("session")
            require(listOf(window, attempt, session).toSet().size == 3 && listOf(window, attempt, session).all(::isUuid))
            val apk = value.getString("apk")
            require(apk.matches(digestPattern))
            return SupplementaryAttempt(window, slot, attempt, session, apk, scene, repair)
        }
    }
}

private val digestPattern = Regex("[0-9a-f]{64}")
private fun isUuid(value: String) = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

/** The runner provisions this separate AtomicFile once. Missing or interrupted state is refused. */
internal class SupplementaryWindow(private val folder: File) {
    private val ledger = File(folder, "ledger.json")
    private val activation by lazy { checkNotNull(control("open")) }

    fun control(name: String): JSONObject? {
        val input = File(folder, "$name.json")
        if (!input.isFile) return null
        return readJson(input)
    }

    fun reserve(identity: SupplementaryAttempt, address: Inet4Address, apk: String, ca: String,
        emit: (String) -> Unit): CheckpointAdmission = synchronized(lock) {
        val start = SystemClock.elapsedRealtime()
        val state = readLedger(identity, address, apk, ca)
        require(!state.getBoolean("inFlight"))
        val slots = state.getJSONObject("slots")
        require(!slots.has(identity.slot))
        val prior = slots.keys().asSequence().map { slots.getJSONObject(it) }.toList()
        require(prior.none { it.getString("attempt") == identity.attempt || it.getString("session") == identity.session })
        val request = checkNotNull(control("request")).also { require(identity.matches(it)) }
        if (identity.scene != SupplementaryScene.S1 || identity.slot != "S1") {
            val predecessor = prior.lastOrNull { it.getString("attempt") == request.getString("predecessor") }
            require(predecessor?.optBoolean("settled") == true && request.getBoolean("predecessorRetired"))
        }
        if (identity.slot in setOf("A", "B")) {
            require(prior.none { it.getString("repair") == identity.repair })
            require(request.getString("revalidates") in prior.map { it.getString("attempt") })
        }
        val reservation = identity.json().put("reserved", identity.scene.allocation()).put("settled", false)
        slots.put(identity.slot, reservation)
        state.put("inFlight", true)
        writeLedger(state)
        emit("clientReserved elapsed=$start")
        CheckpointAdmission(CheckpointScenario.DNS, address, identity.scene.operations, identity.scene.bytes,
            identity.scene.activeMs, supplementary = identity, supplementaryStart = start, trace = emit,
            settle = { operations, bytes, ms -> synchronized(lock) {
                val current = readLedger(identity, address, apk, ca)
                val retained = current.getJSONObject("slots").getJSONObject(identity.slot)
                require(current.getBoolean("inFlight") && identity.matches(retained) && !retained.getBoolean("settled"))
                retained.put("settled", true).put("charged", JSONObject()
                    .put("operations", operations).put("bytes", bytes).put("ms", ms))
                current.put("inFlight", false)
                writeLedger(current)
                emit("clientPersisted inFlight=false elapsed=${SystemClock.elapsedRealtime()}")
            } })
    }

    private fun readLedger(identity: SupplementaryAttempt, address: Inet4Address, apk: String, ca: String): JSONObject {
        check(!File("${ledger.path}.new").exists() && !File("${ledger.path}.bak").exists())
        return readJson(ledger).also { state ->
            require(state.getInt("version") == 1 && state.getString("window") == identity.window)
            require(state.getString("authority").matches(digestPattern))
            val originalLedger = activation.getString("originalLedger")
            val originalSession = activation.getString("originalSession")
            require(activation.getString("window") == identity.window)
            require(originalLedger.matches(digestPattern) && state.getString("originalLedger") == originalLedger)
            require(isUuid(originalSession) && state.getString("originalSession") == originalSession)
            require(state.getString("fixture") == "6abf8be4a75ccf48342aadc48d41fa811bb73ec026f2c5882401c183cbeae316")
            require(state.getString("peer") == address.hostAddress && state.getString("ca") == ca)
            require(identity.apk == apk && state.getJSONObject("builds").has(apk))
            val slots = state.getJSONObject("slots")
            require(slots.keys().asSequence().all { it in setOf("S1", "S2", "S3", "A", "B") })
            require(SupplementaryScene.entries.all { scene ->
                val stored = state.getJSONObject("allocations").getJSONObject(scene.name)
                val expected = scene.allocation()
                stored.length() == expected.length() &&
                    expected.keys().asSequence().all { stored.getLong(it) == expected.getLong(it) }
            })
        }
    }

    private fun writeLedger(state: JSONObject) {
        val atomic = AtomicFile(ledger)
        val bytes = state.toString().encodeToByteArray()
        val stream = atomic.startWrite()
        try {
            stream.write(bytes)
            stream.fd.sync()
            atomic.finishWrite(stream)
        } catch (failure: Exception) {
            atomic.failWrite(stream)
            throw failure
        }
        check(!File("${ledger.path}.new").exists() && ledger.readBounded(32_768).contentEquals(bytes))
    }

    private fun readJson(file: File): JSONObject = JSONObject(file.readBounded(32_768).decodeToString())

    private companion object { val lock = Any() }
}

internal fun File.readBounded(limit: Int): ByteArray = inputStream().use { input ->
    val bytes = input.readNBytesCompat(limit + 1)
    if (bytes.size > limit) throw IOException("The validation input is too large.")
    bytes
}

private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val bytes = ByteArray(limit)
    var offset = 0
    while (offset < limit) {
        val count = read(bytes, offset, limit - offset)
        if (count == -1) break
        offset += count
    }
    return bytes.copyOf(offset)
}
