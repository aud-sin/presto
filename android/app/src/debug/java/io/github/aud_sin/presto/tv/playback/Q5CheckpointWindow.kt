package io.github.aud_sin.presto.tv.playback

import android.os.SystemClock
import android.util.AtomicFile
import java.io.File
import java.net.Inet4Address
import java.util.UUID
import org.json.JSONObject

internal const val Q5_DIRECTORY = "checkpoint-q5-runtime"
private const val FIXTURE = "6abf8be4a75ccf48342aadc48d41fa811bb73ec026f2c5882401c183cbeae316"
private val sha256 = Regex("[0-9a-f]{64}")
internal val q5Process = UUID.randomUUID().toString()

internal enum class Q5Slot(val scenario: CheckpointScenario) {
    A(CheckpointScenario.BASIC), B(CheckpointScenario.BLOCKED), C(CheckpointScenario.BASIC),
}

internal data class Q5Limits(val requests: Int, val operations: Int, val bytes: Long, val ms: Long, val retirementMs: Long) {
    init {
        require(requests in 1..60 && operations in 1..60 && bytes in 1..15 * 1024 * 1024L)
        require(ms in 1..60_000 && retirementMs in 1..15_000)
    }

    fun json() = JSONObject().put("requests", requests).put("operations", operations)
        .put("bytes", bytes).put("ms", ms).put("retirementMs", retirementMs)

    companion object {
        fun read(value: JSONObject) = Q5Limits(value.getInt("requests"), value.getInt("operations"),
            value.getLong("bytes"), value.getLong("ms"), value.getLong("retirementMs"))
    }
}

internal data class Q5ClientUsage(val requests: Int, val calls: Int, val connects: Int, val operations: Int,
    val charged: Long, val consumed: Long, val activeMs: Long)

internal data class Q5Input(val window: String, val slot: Q5Slot, val attempt: String, val session: String,
    val apk: String, val authority: String, val grant: String, val limits: Q5Limits) {
    fun matches(value: JSONObject): Boolean = runCatching { read(value) == this }.getOrDefault(false)

    fun json() = JSONObject().put("window", window).put("slot", slot.name).put("attempt", attempt)
        .put("session", session).put("apk", apk).put("authority", authority).put("grant", grant).put("limits", limits.json())

    companion object {
        fun read(value: JSONObject): Q5Input {
            val ids = listOf("window", "attempt", "session").map(value::getString)
            require(ids.toSet().size == 3 && ids.all { UUID.fromString(it).toString() == it })
            val apk = value.getString("apk")
            val authority = value.getString("authority")
            val grant = value.getString("grant")
            require(apk.matches(sha256) && authority.matches(sha256) && grant.matches(sha256) && grant != authority)
            return Q5Input(ids[0], Q5Slot.valueOf(value.getString("slot")), ids[1], ids[2], apk, authority, grant,
                Q5Limits.read(value.getJSONObject("limits")))
        }
    }
}

/** Three sequential, non-reusable reservations. An interrupted reservation remains charged in full. */
internal class Q5CheckpointWindow(private val folder: File) {
    private val ledger = File(folder, "ledger.json")

    fun control(name: String): JSONObject? = File(folder, "$name.json").takeIf(File::isFile)?.let(::read)

    fun reserve(input: Q5Input, address: Inet4Address, apk: String, ca: String,
        emit: (String) -> Unit): CheckpointAdmission = synchronized(lock) {
        val start = SystemClock.elapsedRealtime()
        require(input.matches(checkNotNull(control("request"))) && input.apk == apk)
        val marker = checkNotNull(control("open"))
        fun bound(value: JSONObject) = value.getInt("version") == 1 && value.getString("window") == input.window &&
            value.getString("apk") == apk && value.getString("authority") == input.authority &&
            value.getString("fixture") == FIXTURE && value.getString("ca") == ca &&
            value.getString("peer") == address.hostAddress
        require(bound(marker) && !File("${ledger.path}.new").exists() && !File("${ledger.path}.bak").exists())
        val state = read(ledger).also { require(bound(it)) }
        val slots = state.getJSONObject("slots")
        require(slots.length() == input.slot.ordinal)
        val previous = Q5Slot.entries.take(input.slot.ordinal).map { slots.getJSONObject(it.name) }
        require(previous.all { it.getBoolean("physicalRetirement") && it.getBoolean("serverSettled") &&
            it.getBoolean("clientSettled") && it.getString("process") == q5Process })
        require(previous.none { prior ->
            prior.getString("grant") == input.grant ||
                setOf(prior.getString("attempt"), prior.getString("session")).any { it == input.attempt || it == input.session }
        })
        val slot = input.json().put("process", q5Process).put("clientSettled", false)
            .put("serverSettled", false).put("physicalRetirement", false)
        slots.put(input.slot.name, slot)
        write(state)
        emit("clientReserved elapsed=$start process=$q5Process slot=${input.slot}")
        val cap = input.limits
        CheckpointAdmission(input.slot.scenario, address, cap.operations, cap.bytes, cap.ms,
            q5 = input, supplementaryStart = start, trace = emit,
            q5Settlement = { usage ->
                update(input) { it.put("clientSettled", true).put("requests", usage.requests).put("calls", usage.calls)
                    .put("connects", usage.connects).put("operations", usage.operations).put("charged", usage.charged)
                    .put("consumed", usage.consumed).put("activeMs", usage.activeMs) }
                emit("clientPersisted elapsed=${SystemClock.elapsedRealtime()}")
            },
            settle = { _, _, _ -> error("A Q5 reservation requires its own settlement.") })
    }

    fun acknowledge(input: Q5Input, deadline: Long): Boolean {
        val ack = control("ack") ?: return false
        if (!input.matches(ack) || !ack.optBoolean("serverSettled") || SystemClock.elapsedRealtime() >= deadline) return false
        update(input) { slot ->
            require(slot.getBoolean("clientSettled"))
            slot.put("physicalRetirement", true).put("serverSettled", true)
        }
        return true
    }

    private fun update(input: Q5Input, change: (JSONObject) -> Unit) = synchronized(lock) {
        val state = read(ledger)
        require(state.getString("window") == input.window)
        val slot = state.getJSONObject("slots").getJSONObject(input.slot.name)
        require(input.matches(slot) && slot.getString("process") == q5Process)
        change(slot)
        write(state)
    }

    private fun read(file: File) = JSONObject(file.readBounded(32_768).decodeToString())

    private fun write(state: JSONObject) {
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

    private companion object { val lock = Any() }
}
