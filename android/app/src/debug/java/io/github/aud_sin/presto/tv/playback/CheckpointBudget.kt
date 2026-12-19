package io.github.aud_sin.presto.tv.playback

import android.os.SystemClock
import android.util.AtomicFile
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.Headers
import okhttp3.HttpUrl
import org.json.JSONObject

internal enum class CheckpointScenario(val path: String) {
    BASIC("basic"), MULTIPATH("multipath"), BLOCKED("blocked"), DNS("dns"),
}

internal val checkpointHosts = setOf("one.checkpoint.test", "two.checkpoint.test", "three.checkpoint.test")
internal const val CHECKPOINT_PORT = 18_443
private const val OBJECT_CAP = 256 * 1024L
private const val CALL_MS = 20_000L
private val scenarioCap = Balance(60, 96 * 1024 * 1024L, 120_000L)
private val totalCap = Balance(240, 512 * 1024 * 1024L, 720_000L)
private val mediaPath = Regex("(?:video|audio|iframe)/(?:index\\.m3u8|init\\.mp4|part-[0-9]{2}\\.m4s)")
private val steeringQuery = Regex("fixture=v1&marker=original%2Bquery(?:&_HLS_(?:pathway|throughput)=[A-Za-z0-9._%+\\-]+){0,2}")

private data class Balance(val operations: Int, val bytes: Long, val ms: Long) {
    operator fun plus(other: Balance) = Balance(operations + other.operations, bytes + other.bytes, ms + other.ms)
    operator fun minus(other: Balance) = Balance(operations - other.operations, bytes - other.bytes, ms - other.ms)
    fun within(other: Balance) = operations in 0..other.operations && bytes in 0..other.bytes && ms in 0..other.ms
    fun limitedBy(other: Balance) = Balance(minOf(operations, other.operations), minOf(bytes, other.bytes), minOf(ms, other.ms))
    fun json() = JSONObject().put("operations", operations).put("bytes", bytes).put("ms", ms)
}

/** A process interruption leaves the durable reservation charged. Provision the file once for the whole task. */
internal object CheckpointBudget {
    @Synchronized
    fun reserve(file: File, scenario: CheckpointScenario, address: Inet4Address): CheckpointAdmission {
        val atomic = AtomicFile(file)
        val ledger = JSONObject(atomic.openRead().bufferedReader().use { it.readText() })
        require(ledger.getInt("version") == 1)
        if (ledger.getBoolean("inFlight")) throw exhausted()
        val data = ledger.getJSONObject("scenarios")
        val previous = CheckpointScenario.entries.associateWith { key ->
            // Only the newly enrolled scenario can be absent from an existing version-one ledger.
            if (key == CheckpointScenario.DNS && !data.has(key.path)) Balance(0, 0, 0)
            else data.getJSONObject(key.path).let {
                Balance(it.getInt("operations"), it.getLong("bytes"), it.getLong("ms"))
            }.also { require(it.within(scenarioCap)) }
        }
        val combined = previous.values.fold(Balance(0, 0, 0), Balance::plus)
        require(combined.within(totalCap))
        val old = previous.getValue(scenario)
        val available = (scenarioCap - old).limitedBy(totalCap - combined)
        if (available.operations == 0 || available.ms == 0L || available.bytes < OBJECT_CAP) throw exhausted()
        data.put(scenario.path, (old + available).json())
        ledger.put("inFlight", true)
        save(atomic, ledger)
        return CheckpointAdmission(scenario, address, available.operations, available.bytes, available.ms) { operations, bytes, ms ->
            val settled = Balance(operations, bytes, ms)
            check(settled.within(available))
            synchronized(this) {
                data.put(scenario.path, (old + settled).json())
                ledger.put("inFlight", false)
                save(atomic, ledger)
            }
        }
    }

    private fun save(file: AtomicFile, ledger: JSONObject) {
        val stream = file.startWrite()
        try {
            stream.write(ledger.toString().encodeToByteArray())
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
    }
}

internal class CheckpointAdmission(
    val scenario: CheckpointScenario,
    private val peer: Inet4Address,
    private val operationCap: Int,
    private val byteCap: Long,
    timeCap: Long,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val supplementary: SupplementaryAttempt? = null,
    supplementaryStart: Long? = null,
    private val trace: ((String) -> Unit)? = null,
    private val q5: Q5Input? = null,
    private val q5Settlement: ((Q5ClientUsage) -> Unit)? = null,
    private val pq: PqFixtureRoute? = null,
    private val transition: Boolean = false,
    private val transitionAnswer: InetAddress? = null,
    private val settle: (Int, Long, Long) -> Unit,
) : PlaybackHttpAdmission {
    val id: String = q5?.attempt ?: supplementary?.attempt ?: UUID.randomUUID().toString()
    private val start = supplementaryStart ?: clock()
    val deadline = start + timeCap
    val retirementMs = q5?.limits?.retirementMs ?: 15_000
    val retirement = MutableStateFlow<String?>(null)
    private var open = true
    private var transportRetired = false
    private var active = 0
    private var activeDns = 0
    private var activeConnects = 0
    private var calls = 0
    private var queries = 0
    private var connects = 0
    private var exchanges = 0
    private var cutOff: Long? = null
    private var sockets = emptyList<Socket>()
    private var observeSockets = true
    private val connectingSockets = mutableSetOf<Socket>()
    private val quota = supplementary?.let { SupplementaryQuota(it.scene) }
    private var networkCalls = 0
    private var networkStarted = 0L
    private var networkMs = 0L
    private var operations = 0
    private var charged = 0L
    private var consumed = 0L
    private var limit: String? = null
    private val qualification get() = q5 != null || pq != null
    @Volatile var blockedTargetExchange: Long? = null
        private set

    @Synchronized
    fun resolve(name: String): PlaybackResolution {
        checkOpen(deadline)
        if (if (pq == null) name !in checkpointHosts else name != PQ_HOST) {
            throw IOException("The fixture hostname is outside scope.")
        }
        return PlaybackResolution(listOf(peer))
    }

    @Synchronized
    override fun register(url: HttpUrl, mayContainMedia: Boolean): PlaybackHttpPermit {
        checkUrl(url, deadline)
        if (active >= 6) throw stop("Active Call limit")
        supplementary?.scene?.let { scene ->
            if (active >= 4 || calls >= scene.exchanges) throw stop("Call limit")
        }
        reserveBody()
        active++
        calls++
        return Permit(minOf(deadline, clock() + CALL_MS), calls)
    }

    @Synchronized
    override fun closeAdmission() {
        if (open) {
            cutOff = if (qualification) minOf(clock(), deadline) else clock()
            trace?.invoke("clientCutOff elapsed=$cutOff limit=${limit ?: "none"}")
        }
        open = false
    }

    @Synchronized
    override fun retired() {
        transportRetired = true
        trace?.invoke("transportRetired acceptedCalls=$active activeDns=$activeDns elapsed=${clock()}")
        settleIfRetired()
    }

    @Synchronized
    override fun socketRetirement(sockets: List<Socket>) {
        if (supplementary != null || qualification && observeSockets) this.sockets = sockets
    }

    @Synchronized
    override fun socketOpened(socket: Socket) {
        if (qualification && observeSockets) {
            connectingSockets.removeAll { it.isClosed }
            connectingSockets += socket
        }
    }

    @Synchronized
    fun ownedSocketsRetired(): Boolean = sockets.all { it.isClosed } && connectingSockets.all { it.isClosed }

    @Synchronized
    fun finishSocketObservation() {
        observeSockets = false
        sockets = emptyList()
        connectingSockets.clear()
    }

    @Synchronized
    fun cutOffAt(): Long? = cutOff

    @Synchronized
    fun reportPqLoadFailure(): Boolean {
        check(pq != null)
        if (!open) return false
        stop("PQ load failure")
        return true
    }

    @Synchronized
    fun status(): String = "operations=$operations charged=$charged consumed=$consumed active=$active " +
        "networkMs=$networkMs limit=${limit ?: "none"}" +
        if (supplementary == null && !qualification) "" else
            " calls=$calls exchanges=$exchanges dnsQueries=$queries dnsConnects=$queries httpsConnects=$connects activeDns=$activeDns"

    private inner class Permit(override val deadlineMs: Long, private val registration: Int) : PlaybackDnsPermit {
        private var finished = false
        private var firstExchange = true
        private var connectedOnce = false
        private var networkActive = false

        override fun check(url: HttpUrl) = synchronized(this@CheckpointAdmission) { checkUrl(url, deadlineMs) }

        override fun checkOrigin(origin: HttpUrl) = synchronized(this@CheckpointAdmission) {
            checkFixtureOrigin(origin, deadlineMs)
        }

        override fun connect(peer: InetSocketAddress) = synchronized(this@CheckpointAdmission) {
            checkOpen(deadlineMs)
            if (pq != null && connectedOnce) throw stop("PQ connection retry")
            if ((peer.address != this@CheckpointAdmission.peer && peer.address != transitionAnswer) ||
                peer.port != (if (pq == null) CHECKPOINT_PORT else 443)) {
                throw refuse("The connection is outside the fixture route.")
            }
            supplementary?.scene?.let {
                if (connects >= it.connects || activeConnects >= 2) throw stop("HTTPS connect limit")
            }
            beginOperation()
            connectedOnce = true
            connects++
            if (supplementary != null || qualification) activeConnects++
            trace?.invoke("httpsConnectSubmitted permit=$registration elapsed=${clock()}")
            Unit
        }

        override fun connectFinished(connected: Boolean) {
            if (supplementary == null && !qualification) return
            synchronized(this@CheckpointAdmission) {
                activeConnects--
                trace?.invoke("httpsConnectReturned permit=$registration connected=$connected elapsed=${clock()}")
                settleIfRetired()
            }
        }

        override fun <T> dns(host: String, endpoint: InetSocketAddress, protocol: DnsProtocol,
            timeoutMs: Int, query: (Int) -> T): T {
            val allowed = synchronized(this@CheckpointAdmission) {
                checkOpen(deadlineMs)
                if (finished || scenario != CheckpointScenario.DNS || host != checkpointHosts.first() ||
                    protocol != DnsProtocol.TCP || endpoint != InetSocketAddress(peer, protocol.port)
                ) throw refuse("The DNS attempt is outside the fixture route.")
                val scene = supplementary?.scene
                if (scene != null && (activeDns >= 1 || queries >= scene.dns)) throw stop("DNS limit")
                if (activeDns >= 4) throw stop("Active DNS limit")
                val remaining = deadlineMs - clock()
                if (remaining <= 0) throw IOException("The fixture DNS deadline expired.")
                beginOperation(2) // Reserve the explicit query and new DNS TCP connection before dispatch.
                queries++
                activeDns++
                trace?.invoke("dnsHelperAdmitted permit=$registration elapsed=${clock()}")
                minOf(3_000L, timeoutMs.toLong(), remaining).toInt()
            }
            return try {
                query(allowed)
            } finally {
                synchronized(this@CheckpointAdmission) {
                    activeDns--
                    trace?.invoke("dnsHelperReturned permit=$registration activeDns=$activeDns elapsed=${clock()}")
                    settleIfRetired()
                }
            }
        }

        override fun exchange(url: HttpUrl): PlaybackBodyPermit = synchronized(this@CheckpointAdmission) {
            checkUrl(url, deadlineMs)
            if (pq != null && !firstExchange) throw stop("PQ HTTP follow-up")
            if (q5 != null && exchanges >= q5.limits.requests) throw stop("HTTPS request limit")
            if (pq != null && exchanges >= PQ_REQUESTS) throw stop("HTTPS request limit")
            supplementary?.scene?.let {
                if (exchanges >= it.exchanges || !checkNotNull(quota).take(url.encodedPath)) throw stop("Resource quota")
                if (!firstExchange && charged + OBJECT_CAP > byteCap) throw stop("Body reservation limit")
            }
            beginOperation()
            if (!firstExchange) reserveBody()
            exchanges++
            firstExchange = false
            Body(deadlineMs, when {
                pq != null -> pq.sizes.getValue(url.encodedPath)
                q5 != null -> q5ObjectSize(url.encodedPath) ?: error("The fixture resource was not admitted.")
                supplementary != null -> checkNotNull(supplementaryResources[url.encodedPath])
                else -> OBJECT_CAP
            })
        }

        override fun associatedExchange(url: HttpUrl, call: Long, exchange: Long, connection: Long) {
            if (q5?.slot == Q5Slot.B && url.encodedPath == "/blocked/video/part-00.m4s") {
                blockedTargetExchange = exchange
            }
            trace?.invoke("verifiedExchange permit=$registration resource=${url.encodedPath} " +
                "call=$call exchange=$exchange connection=$connection chainVerified=true hostnameVerified=true elapsed=${clock()}")
        }

        override fun callTerminal(event: String) {
            synchronized(this@CheckpointAdmission) {
                trace?.invoke("$event permit=$registration active=$active elapsed=${clock()}")
            }
        }

        override fun finish() = synchronized(this@CheckpointAdmission) {
            if (!finished) {
                finished = true
                active--
                if (firstExchange) charged -= OBJECT_CAP
                if (networkActive && --networkCalls == 0) networkMs += clock() - networkStarted
                trace?.invoke("permitFinished permit=$registration active=$active activeDns=$activeDns elapsed=${clock()}")
                settleIfRetired()
            }
        }

        private fun beginOperation(count: Int = 1) {
            if (count > operationCap - operations) throw stop("Operation limit")
            operations += count
            if (!networkActive) {
                networkActive = true
                if (networkCalls++ == 0) networkStarted = clock()
            }
        }
    }

    private inner class Body(private val until: Long, private val maximum: Long) : PlaybackBodyPermit {
        private var remaining = OBJECT_CAP

        override fun length(headers: Headers, successful: Boolean): Long = synchronized(this@CheckpointAdmission) {
            checkOpen(until)
            val size = headers.values("Content-Length").singleOrNull()?.toLongOrNull()
            if (size == null || size !in 0..maximum || headers["Transfer-Encoding"] != null ||
                headers["Content-Encoding"]?.equals("identity", ignoreCase = true) == false
            ) throw stop("Unsupported body framing")
            // The controlled server bounds each object and uses a fixed, identity-encoded body.
            // Internal connection drains may consume a prefix outside the application source.
            charged -= OBJECT_CAP - size
            remaining = size
            size
        }

        override fun checkRead() = synchronized(this@CheckpointAdmission) { checkOpen(until) }

        override fun consumed(bytes: Long) = synchronized(this@CheckpointAdmission) {
            check(bytes in 1..remaining)
            remaining -= bytes
            consumed += bytes
        }
    }

    private fun checkUrl(url: HttpUrl, until: Long) {
        checkFixtureOrigin(url, until)
        if (pq != null) {
            if (url.encodedQuery != null || url.encodedPath !in pq.sizes) throw stop("Fixture identity")
            return
        }
        if (q5 != null) {
            if (url.encodedQuery != null || q5ObjectSize(url.encodedPath) == null) throw stop("Fixture identity")
            return
        }
        if (supplementary != null) {
            if (url.encodedPath !in supplementaryResources || url.encodedQuery != null) throw stop("Fixture identity")
            return
        }
        val path = url.encodedPath.removePrefix("/${scenario.path}/")
        val steering = scenario == CheckpointScenario.MULTIPATH && path == "steering.json" &&
            url.encodedQuery?.matches(steeringQuery) == true
        val manifest = path == "entry.m3u8" || scenario == CheckpointScenario.BLOCKED && path == "master.m3u8"
        val alternate = transition && path.startsWith("video-alt/") &&
            path.replaceFirst("video-alt/", "video/").matches(mediaPath)
        val media = (manifest || path.matches(mediaPath) || alternate) && url.encodedQuery == null
        if (!(media || steering)) throw IOException("The URL is outside the fixture scope.")
    }

    private fun checkFixtureOrigin(url: HttpUrl, until: Long) {
        checkOpen(until)
        if (pq != null) {
            if (url.host != PQ_HOST || !url.isHttps || url.port != 443 || url.username.isNotEmpty() ||
                url.password.isNotEmpty() || url.fragment != null
            ) throw stop("Fixture origin")
            return
        }
        if (!url.isHttps || url.host !in checkpointHosts || url.port != CHECKPOINT_PORT ||
            ((scenario == CheckpointScenario.DNS || q5 != null) && url.host != checkpointHosts.first()) ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null
        ) throw refuse("The origin is outside the fixture scope.")
    }

    private fun checkOpen(until: Long) {
        val now = clock()
        if (!open) throw exhausted()
        if (now >= deadline) throw stop("Scenario deadline")
        if (now >= until) throw refuse("The fixture Call deadline expired.")
    }

    private fun reserveBody() {
        if (charged + OBJECT_CAP > byteCap) throw stop("Body reservation limit")
        charged += OBJECT_CAP
    }

    private fun stop(reason: String): IOException {
        if (limit == null) limit = reason
        closeAdmission()
        return exhausted()
    }

    private fun refuse(reason: String): IOException =
        if (supplementary == null && !qualification) IOException(reason) else stop(reason)

    private fun q5ObjectSize(path: String): Long? {
        val relative = path.removePrefix("/${scenario.path}/")
        if (path == relative) return null
        if (scenario == CheckpointScenario.BLOCKED) {
            if (relative == "entry.m3u8") return 0
            if (relative == "master.m3u8") return supplementaryResources.getValue(SUPPLEMENTARY_ENTRY)
        }
        return supplementaryResources["/dns/$relative"]
    }

    private fun settleIfRetired() {
        if (!transportRetired || active != 0 || activeDns != 0 || retirement.value != null) return
        val time = if (supplementary == null && !qualification) networkMs else {
            val stopped = cutOff ?: return
            if (activeConnects != 0 || clock() - stopped >= retirementMs) return
            stopped - start
        }
        val ms = time.coerceIn(0, deadline - start)
        // A framing-safe unread prefix remains conservatively charged after cancellation.
        val result = runCatching {
            if (q5Settlement != null) {
                q5Settlement.invoke(Q5ClientUsage(exchanges, calls, connects, operations, charged, consumed, ms))
            } else settle(operations, charged, ms)
        }
        retirement.value = if (result.isSuccess) "HTTP Calls retired; client balance settled." else
            "Balance settlement uncertain; reservation retained."
    }
}

private fun exhausted() = IOException("The Checkpoint V admission window is closed.")
