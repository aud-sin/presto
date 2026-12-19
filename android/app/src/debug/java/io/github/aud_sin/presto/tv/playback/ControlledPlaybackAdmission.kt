package io.github.aud_sin.presto.tv.playback

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo

import io.github.aud_sin.presto.tv.measurement.DISCOVERY_LIMIT
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.SocketEvidence
import io.github.aud_sin.presto.tv.measurement.Transfer
import io.github.aud_sin.presto.tv.measurement.appleAsset
import io.github.aud_sin.presto.tv.measurement.stableId
import io.github.aud_sin.presto.tv.network.addressIssue
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialIdentity
import io.github.aud_sin.presto.tv.playback.setup.SETUP_AUDIO_PLAYLIST
import io.github.aud_sin.presto.tv.playback.setup.SETUP_AUDIO_PLAYLIST_CAP
import io.github.aud_sin.presto.tv.playback.setup.SETUP_AUDIO_MAP
import io.github.aud_sin.presto.tv.playback.setup.SETUP_AUDIO_MAP_CAP
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Headers
import okhttp3.HttpUrl

internal const val CONTROLLED_PLAYBACK_ACTION = "io.github.aud_sin.presto.tv.CONTROLLED_DEVELOPMENT_PLAYBACK"
internal const val CONTROLLED_PLAYBACK_AUTHORITY = "controlled-playback.authority"
internal const val CONTROLLED_METADATA_TIMEOUT_MS = 20_000

/** Use Media3's normal delay and fallback policy while refusing further retries of a stalled load. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object ControlledPlaybackLoadErrors : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long {
        val allowedRetries = getMinimumLoadableRetryCount(loadErrorInfo.mediaLoadData.dataType)
        return if (loadErrorInfo.errorCount > allowedRetries) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)
    }
}

internal class ControlledPlaybackAuthority(
    val identity: SetupMaterialIdentity,
    val dns: ControlledPlaybackDns,
    val provenanceAttempt: String? = null,
    val exact: DevelopmentExactRequest? = null,
) {
    companion object {
        fun read(text: String, nowEpochSeconds: Long): ControlledPlaybackAuthority {
            val fields = text.trim().split(Regex("\\s+"))
            require(fields.size == 4 || fields.size == 5)
            val programme = requireNotNull(stableId(fields[0]))
            val preview = requireNotNull(stableId(fields[1]))
            require(programme != preview)
            require(fields[2].toLong() in nowEpochSeconds + 1..nowEpochSeconds + 600)
            val dns = requireNotNull(ControlledPlaybackDns.entries.singleOrNull { it.id == fields[3] })
            val option = fields.getOrNull(4)
            val exact = option?.takeIf { it.startsWith("exact:") }?.let(DevelopmentExactRequest::read)
            val provenance = option?.takeIf { exact == null }?.let {
                require(it.matches(Regex("live-pq:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))
                it.removePrefix("live-pq:")
            }
            return ControlledPlaybackAuthority(SetupMaterialIdentity(programme, preview), dns, provenance, exact)
        }
    }
}

internal class DevelopmentExactRequest(val videoId: String?, val audioId: String?) {
    companion object {
        fun read(option: String): DevelopmentExactRequest {
            val fields = option.split(':')
            require(fields.size == 3 && fields[0] == "exact")
            fun id(value: String, mode: String) = if (value == mode) null else requireNotNull(stableId(value))
            return DevelopmentExactRequest(id(fields[1], "automatic"), id(fields[2], "at2"))
        }
    }
}

/** One receiver per process. Consume only a valid grant whose private file was removed. */
internal class ControlledPlaybackAuthorityReceiver {
    private var consumed = false

    @Synchronized
    fun consume(file: File, nowEpochSeconds: Long): ControlledPlaybackAuthority? {
        if (consumed) return null
        return runCatching {
            val grant = ControlledPlaybackAuthority.read(file.readBounded(512).decodeToString(), nowEpochSeconds)
            check(file.delete())
            consumed = true
            grant
        }.getOrNull()
    }
}

internal enum class DevelopmentStop {
    RESPONSE_GUARD, ROUTE_REFUSED, SETUP_FAILED, CONTEXT_CHANGED, PLAYER_FAILED, PLAYER_COMPLETED, PLAYER_ENDED,
    USER_STOP, HOST_DEPARTED, PROVENANCE_OBSERVED, PROVENANCE_INCOMPLETE, EXACT_REQUEST_UNAVAILABLE,
}

internal enum class DevelopmentResponseGuard {
    DECLARED_LENGTH_LIMIT, STREAMED_LENGTH_LIMIT, INVALID_LENGTH, UNSUPPORTED_ENCODING,
}

/** Route and resource admission with usage observations for one authorised playback. */
internal class ControlledPlaybackAdmission(
    private val authority: ControlledPlaybackAuthority,
    private val elapsedMs: () -> Long,
) : PlaybackHttpAdmission {
    private val monitor = Any()
    private val stopped = MutableStateFlow<DevelopmentStop?>(null)
    val stopReason = stopped.asStateFlow()
    private val sockets = mutableSetOf<Socket>()
    private var sealed = false
    private val preparation = mutableSetOf<String>()
    private var nextPreparation: HttpTask? = null
    private var playback = false
    private var calls = 0L
    private var activeCalls = 0
    private var connections = 0L
    private var exchanges = 0L
    private var platformDnsAdmissions = 0L
    private var udpDnsAdmissions = 0L
    private var tcpDnsAdmissions = 0L
    private var activeWireDns = 0
    private var bodyBytes = 0L
    private var httpRetired = false
    private var responseGuard: DevelopmentResponseGuard? = null

    fun readPreparation(task: HttpTask, catalogue: HttpUrl, read: () -> HttpReply): HttpReply {
        try {
            prepare(task, catalogue)
        } catch (_: IOException) {
            return HttpReply(Transfer(task.url.host, Outcome.BUDGET_LIMITED, route = SocketEvidence("controlled_admission")))
        }
        return read()
    }

    fun prepare(task: HttpTask, catalogue: HttpUrl) = synchronized(monitor) {
        checkActive()
        val permitted = !playback && when (task.kind) {
            "catalogue" -> task.url == catalogue
            "master_playlist" -> "catalogue" in preparation && task.url.host == MASTER_HOST &&
                task.url.encodedPath.endsWith(".m3u8")
            SETUP_AUDIO_PLAYLIST -> authority.exact != null && "master_playlist" in preparation &&
                task.url.host in mediaHosts && task.span == null && task.cap == SETUP_AUDIO_PLAYLIST_CAP
            SETUP_AUDIO_MAP -> authority.exact != null && SETUP_AUDIO_PLAYLIST in preparation &&
                task.url.host in mediaHosts && task.cap == SETUP_AUDIO_MAP_CAP
            else -> false
        }
        if (!permitted || appleAsset(task.url) == null || nextPreparation != null ||
            (task.kind in preparation && task.kind != SETUP_AUDIO_PLAYLIST && task.kind != SETUP_AUDIO_MAP)
        ) {
            refuse(DevelopmentStop.ROUTE_REFUSED)
        }
        preparation.add(task.kind)
        nextPreparation = task
    }

    fun beginPlayback() = synchronized(monitor) {
        checkActive()
        if (playback || activeCalls != 0 || activeWireDns != 0 || nextPreparation != null || "master_playlist" !in preparation) {
            refuse(DevelopmentStop.SETUP_FAILED)
        }
        playback = true
    }

    override fun register(url: HttpUrl, mayContainMedia: Boolean): PlaybackHttpPermit = synchronized(monitor) {
        val prepared = nextPreparation
        checkDestination(url, prepared?.url)
        if (!playback) {
            if (prepared?.url != url) refuse(DevelopmentStop.ROUTE_REFUSED)
            nextPreparation = null
        }
        calls++
        activeCalls++
        Permit(prepared?.let { elapsedMs() + CONTROLLED_METADATA_TIMEOUT_MS }, url.takeUnless { playback },
            streamingMedia = playback && mayContainMedia)
    }

    fun preparationStopFailure(): PlaybackPreparationFailure? = when (stopped.value) {
        null -> null
        DevelopmentStop.RESPONSE_GUARD, DevelopmentStop.ROUTE_REFUSED -> PlaybackPreparationFailure.ADMISSION_REFUSAL
        else -> PlaybackPreparationFailure.CANCELLED
    }

    fun stop(reason: DevelopmentStop) = synchronized(monitor) {
        if (stopped.value == null) stopped.value = reason
    }

    fun responseGuardFailure() = synchronized(monitor) { responseGuard }

    override fun closeAdmission() = synchronized(monitor) { sealed = true }
    override fun retired() = synchronized(monitor) { httpRetired = true }
    override fun socketOpened(socket: Socket) {
        synchronized(monitor) {
            sockets.removeAll { it.isClosed }
            sockets.add(socket)
        }
    }

    override fun socketRetirement(sockets: List<Socket>) {
        synchronized(monitor) { this.sockets.addAll(sockets.filterNot { it.isClosed }) }
    }

    fun retiredHttp() = synchronized(monitor) {
        httpRetired && activeCalls == 0 && activeWireDns == 0 && sockets.all { it.isClosed }
    }

    fun usage() = synchronized(monitor) {
        "bodyBytes=$bodyBytes calls=$calls connects=$connections exchanges=$exchanges " +
            "platformDnsAdmissions=$platformDnsAdmissions udpDnsAdmissions=$udpDnsAdmissions " +
            "tcpDnsAdmissions=$tcpDnsAdmissions " +
            "activeCalls=$activeCalls activeWireDns=$activeWireDns httpRetired=$httpRetired " +
            "openObservedSockets=${sockets.count { !it.isClosed }}"
    }

    private fun checkActive() {
        if (sealed || stopped.value != null) throw IOException("Controlled Development Playback has stopped.")
    }

    private fun checkDestination(url: HttpUrl, prepared: HttpUrl? = null) {
        checkActive()
        val hosts = if (playback) mediaHosts else preparationHosts
        if (appleAsset(url) == null || (url.host !in hosts && url.host != prepared?.host)) refuse(DevelopmentStop.ROUTE_REFUSED)
    }

    private fun refuse(reason: DevelopmentStop): Nothing {
        stop(reason)
        throw IOException("Controlled Development Playback admission refused.")
    }

    private fun refuseResponse(reason: DevelopmentResponseGuard): Nothing {
        if (stopped.value == null) responseGuard = reason
        refuse(DevelopmentStop.RESPONSE_GUARD)
    }

    private inner class Permit(override val deadlineMs: Long?, private val metadataUrl: HttpUrl?,
        private val streamingMedia: Boolean) : PlaybackDnsPermit {
        private var settled = false

        override fun check(url: HttpUrl) = synchronized(monitor) {
            checkDestination(url, metadataUrl)
            if (metadataUrl != null && url != metadataUrl) refuse(DevelopmentStop.ROUTE_REFUSED)
            checkCall()
        }
        override fun checkOrigin(origin: HttpUrl) = synchronized(monitor) {
            checkDestination(origin, metadataUrl)
            // OkHttp supplies the route origin before DNS and connection setup.
            if (metadataUrl != null && (origin.scheme != metadataUrl.scheme ||
                    origin.host != metadataUrl.host || origin.port != metadataUrl.port)) {
                refuse(DevelopmentStop.ROUTE_REFUSED)
            }
            checkCall()
        }

        override fun platformDns(): Unit = synchronized(monitor) {
            checkCall()
            if (settled || authority.dns != ControlledPlaybackDns.CURRENT) refuse(DevelopmentStop.ROUTE_REFUSED)
            platformDnsAdmissions++
        }

        override fun <T> dns(host: String, endpoint: InetSocketAddress, protocol: DnsProtocol,
            timeoutMs: Int, query: (Int) -> T): T {
            val allowed = synchronized(monitor) {
                checkActive()
                if (settled || endpoint != authority.dns.wireEndpoint ||
                    (protocol != DnsProtocol.UDP && protocol != DnsProtocol.TCP)) refuse(DevelopmentStop.ROUTE_REFUSED)
                checkCall()
                if (protocol == DnsProtocol.TCP) tcpDnsAdmissions++ else udpDnsAdmissions++
                activeWireDns++
                deadlineMs?.let { minOf(timeoutMs.toLong(), it - elapsedMs()).coerceAtLeast(1).toInt() } ?: timeoutMs
            }
            return try {
                query(allowed)
            } finally {
                synchronized(monitor) { activeWireDns-- }
            }
        }

        override fun connect(peer: InetSocketAddress): Unit = synchronized(monitor) {
            checkCall()
            if (peer.port != 443 || peer.address?.let { addressIssue(it) == null } != true) {
                refuse(DevelopmentStop.ROUTE_REFUSED)
            }
            connections++
        }

        override fun exchange(url: HttpUrl): PlaybackBodyPermit = synchronized(monitor) {
            check(url)
            exchanges++
            val objectCap = if (metadataUrl == null) PLAYBACK_METADATA_LIMIT else DISCOVERY_LIMIT
            object : PlaybackBodyPermit {
                private var bodyLimit: Long? = objectCap
                private var received = 0L

                override fun length(headers: Headers, successful: Boolean): Long? = synchronized(monitor) {
                    checkRead()
                    val limit = objectCap.takeUnless { successful && streamingMedia }
                    val lengths = headers.values("Content-Length")
                    val length = lengths.singleOrNull()?.takeIf { contentLength.matches(it) }?.toLongOrNull()
                    if (lengths.isNotEmpty() && length == null) refuseResponse(DevelopmentResponseGuard.INVALID_LENGTH)
                    if (length != null && limit != null && length > limit) {
                        refuseResponse(DevelopmentResponseGuard.DECLARED_LENGTH_LIMIT)
                    }
                    val encoding = headers.values("Content-Encoding")
                    if (encoding.isNotEmpty() && !encoding.singleOrNull().equals("identity", ignoreCase = true)) {
                        refuseResponse(DevelopmentResponseGuard.UNSUPPORTED_ENCODING)
                    }
                    bodyLimit = limit
                    // Fail a metadata overrun even without Content-Length, rather than truncating the body.
                    null
                }

                override fun checkRead() = synchronized(monitor) {
                    checkActive()
                    checkCall()
                }

                override fun consumed(bytes: Long): Unit = synchronized(monitor) {
                    bodyBytes += bytes
                    bodyLimit?.let {
                        received += bytes
                        if (received > it) refuseResponse(DevelopmentResponseGuard.STREAMED_LENGTH_LIMIT)
                    }
                }
            }
        }

        override fun finish() = synchronized(monitor) {
            if (!settled) {
                settled = true
                activeCalls--
            }
        }

        private fun checkCall() {
            checkActive()
            if (deadlineMs != null && elapsedMs() >= deadlineMs) throw PlaybackRequestDeadline()
        }
    }

    private companion object {
        const val MASTER_HOST = "play-edge.itunes.apple.com"
        const val PLAYBACK_METADATA_LIMIT = 16_777_216L
        val contentLength = Regex("[0-9]+")
        val preparationHosts = setOf("uts-api.itunes.apple.com", MASTER_HOST)
        val mediaHosts = setOf("vod-ap-aoc.tv.apple.com", "vod-fa-aoc.tv.apple.com", "vod-ak-aoc.tv.apple.com",
            "sps-media.apple.com")
    }
}
