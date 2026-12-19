package io.github.aud_sin.presto.tv.playback

import android.content.Context
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistTracker
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import io.github.aud_sin.presto.tv.AndroidNativePop
import io.github.aud_sin.presto.tv.cdn.NativePopResolver
import io.github.aud_sin.presto.tv.geoip.GeoIpFoundation
import io.github.aud_sin.presto.tv.measurement.DnsSelection
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.network.AndroidNetworks
import io.github.aud_sin.presto.tv.network.LocalLinkDetails
import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.VPN_PRESENT
import io.github.aud_sin.presto.tv.network.VpnObservation
import io.github.aud_sin.presto.tv.playback.setup.SetupMaterialEvidence
import io.github.aud_sin.presto.tv.playback.setup.SetupAudioMetadata
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import okhttp3.Call

internal class PlaybackNetworkBinding<T : Any>(
    val network: T,
    val link: LocalLinkDetails,
    val dns: DnsSelection,
    val explicitlySelected: Boolean = false,
) {
    fun matches(network: T, link: LocalLinkDetails, dns: DnsSelection): Boolean =
        this.network == network && equivalentLink(this.link, link) && this.dns == dns
}

internal class PlaybackTransportRoute(
    val resolve: ((String, PlaybackHttpWork) -> PlaybackResolution)?,
    val tls: Pair<SSLSocketFactory, X509TrustManager>?,
    val admission: PlaybackHttpAdmission?,
    val eligible: (LocalLinkDetails) -> Boolean,
    val inlineRead: ((Int) -> Unit)? = null,
    val dnsFixturePeer: InetAddress? = null,
    val retirement: PlaybackResourceObservation? = null,
    val onContextInvalidated: (() -> Unit)? = null,
    val loadErrorHandlingPolicy: LoadErrorHandlingPolicy? = null,
    val singleExchangeMediaCalls: Boolean = false,
    val publicPreview: Boolean = false,
    val onDnsReceipt: ((String, PlaybackHttpWork, PlaybackResolution) -> Unit)? = null,
    val dnsFixtureAnswer: InetAddress? = null,
)

internal interface PlaybackResourceObservation {
    fun observerOpening() {}
    fun transportOpened(transport: PlaybackSessionTransport) {}
    fun sourceOpened(source: Any, worker: Thread)
    fun sourceClosed(source: Any)
    fun observerClosed()
}

/** Binds a Session to one selected Network and one DNS policy. A changed context requires a new attempt. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackSessionTransport private constructor(
    private val networks: AndroidNetworks,
    private val network: Network,
    private val link: LocalLinkDetails,
    private val selection: DnsSelection,
    nativePop: NativePopResolver,
    route: PlaybackTransportRoute?,
) : Closeable {
    private val retirement = route?.retirement
    private val onContextInvalidated = route?.onContextInvalidated
    private val executor = Dispatchers.IO.asExecutor()
    private val closed = AtomicBoolean()
    private val contextInvalidated = AtomicBoolean()
    private val observer = AtomicReference<Closeable>()
    private val payloads = InlineSteeringPayloads()
    private val preparedMaster = AtomicReference<PreparedSource>()
    private val mediaOpens = AtomicLong()
    private val loadErrorHandlingPolicy = route?.loadErrorHandlingPolicy
    val evidence = PlaybackTransportEvidence(SystemClock::elapsedRealtime, nativePop, network.networkHandle,
        SystemClock::elapsedRealtimeNanos)
    private val mediaClient: PlaybackHttpSession
    private val dns: PlaybackDns
    private val hlsDataSources: SteeringAwareHlsDataSources

    private class PreparedSource(val uri: Uri, val bytes: ByteArray, val audio: List<SetupAudioMetadata>) {
        val parsed = AtomicReference<PreparedHlsMaster>()
    }

    init {
        dns = PlaybackDns(network, link, selection, executor, { mediaClient.checkActive() }, { mediaClient },
            route?.dnsFixturePeer, route?.dnsFixtureAnswer?.takeIf { io.github.aud_sin.presto.tv.BuildConfig.DEBUG })
        mediaClient = PlaybackHttpSession(network::bindSocket, route?.resolve ?: dns::lookup, SystemClock::elapsedRealtime, executor,
            validLocal = { address -> link.addresses.any { it.address == address } }, tls = route?.tls, evidence = evidence,
            admission = route?.admission, publicPreview = route?.publicPreview == true, onDnsReceipt = route?.onDnsReceipt)
        hlsDataSources = SteeringAwareHlsDataSources(payloads, route?.inlineRead,
            ::preparedSource, retirement, ::preparedAudioSource) { dataType ->
            if (dataType !in mediaResourceTypes) throw IOException("The HLS request role is outside Playback scope.")
            SessionMediaSource(mediaClient, evidence, retirement, mayContainMedia = dataType == C.DATA_TYPE_MEDIA,
                followRedirects = route?.singleExchangeMediaCalls != true,
                onOpen = if (dataType == C.DATA_TYPE_MEDIA || dataType == C.DATA_TYPE_MEDIA_INITIALIZATION) {
                    { mediaOpens.incrementAndGet() }
                } else null)
        }
    }

    fun mediaOpenCount(): Long = mediaOpens.get()

    fun connectionsRetired(): Boolean = mediaClient.isRetired() && dns.retired()

    fun callUsage() = mediaClient.callUsage()

    fun createSource(uri: Uri, material: SetupMaterialEvidence? = null,
        observer: NativeHlsPeriodObservation? = null, exact: NativeExactSelection? = null,
        audio: List<SetupAudioMetadata> = emptyList(), receiveSegment: ((NativeHlsSegmentEvidence) -> Unit)? = null,
        logEvidence: ((String) -> Unit)? = null, nativeConsumption: NativeMediaConsumption? = null): MediaSource {
        mediaClient.checkActive()
        if (uri.scheme != "https" || !uri.isHierarchical || uri.host.isNullOrEmpty() || uri.userInfo != null) {
            throw IOException("Playback requires an anonymous HTTPS manifest.")
        }
        val item = MediaItem.fromUri(uri)
        if (material == null) return sourceFactory(InlineSteeringPlaylistParsers(payloads)).createMediaSource(item)
        check(uri.toString() == material.declarations.effectiveUri.toString())
        check(audio.all { it.material === material })
        val prepared = PreparedSource(uri, material.original.encodeToByteArray(), audio)
        check(preparedMaster.compareAndSet(null, prepared))
        if (closed.get()) {
            preparedMaster.compareAndSet(prepared, null)
            mediaClient.checkActive()
        }
        val parsers = InlineSteeringPlaylistParsers(payloads, material.takeIf { exact != null || nativeConsumption != null }) { text, original, adapted ->
            prepared.parsed.set(PreparedHlsMaster.receive(material, text, original, adapted))
        }
        var tracker: HlsPlaylistTracker? = null
        val factory = sourceFactory(parsers)
        if (receiveSegment != null) factory.setExtractorFactory(NativeHlsExtractorEvidence())
        val source = factory.setPlaylistTrackerFactory { dataSources, policy, parserFactory, cmcd, executor ->
            DefaultHlsPlaylistTracker.FACTORY.createTracker(dataSources, policy, parserFactory, cmcd, executor)
                .also { tracker = it }
        }.createMediaSource(item)
        val actualTracker = tracker ?: return source
        return NativeHlsMemberSource(source, actualTracker, observer, exact, { chunk, segment ->
            if (receiveSegment != null) {
                chunk.initialisation?.let(evidence::observeInitialisation)
                segment?.let(receiveSegment)
            }
        }, logEvidence, nativeConsumption) {
            if (preparedMaster.get() === prepared && !closed.get()) prepared.parsed.get() else null
        }
    }

    private fun sourceFactory(parsers: InlineSteeringPlaylistParsers) =
        HlsMediaSource.Factory(hlsDataSources).setPlaylistParserFactory(parsers).also { factory ->
            loadErrorHandlingPolicy?.let(factory::setLoadErrorHandlingPolicy)
        }

    private fun preparedSource(uri: Uri): DataSource? {
        mediaClient.checkActive()
        val master = preparedMaster.get()?.takeIf { it.uri == uri } ?: return null
        return ownedBytes(master.bytes)
    }

    private fun preparedAudioSource(type: Int, spec: DataSpec): DataSource? {
        val audio = preparedMaster.get()?.audio.orEmpty()
        if (type == C.DATA_TYPE_MANIFEST) {
            val playlist = audio.singleOrNull { it.playlist.toString() == spec.uri.toString() } ?: return null
            return ownedBytes(playlist.playlistBytes)
        }
        if (type != C.DATA_TYPE_MEDIA && type != C.DATA_TYPE_MEDIA_INITIALIZATION) return null
        val map = audio.asSequence().flatMap { it.maps.asSequence() }.firstOrNull {
            it.url.toString() == spec.uri.toString() && spec.position == (it.span?.start ?: 0L) &&
                spec.length == (it.span?.length ?: C.LENGTH_UNSET.toLong())
        } ?: return null
        return ownedBytes(map.bytes, map.span?.start ?: 0L, nativeMedia = true)
    }

    private fun ownedBytes(bytes: ByteArray, offset: Long = 0L, nativeMedia: Boolean = false): DataSource {
        val source = ByteArrayDataSource(bytes)
        return object : DataSource by source {
            override fun open(dataSpec: DataSpec): Long {
                mediaClient.checkActive()
                if (nativeMedia) mediaOpens.incrementAndGet()
                return source.open(dataSpec.buildUpon().setPosition(dataSpec.position - offset).build())
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                mediaClient.checkActive()
                return source.read(buffer, offset, length)
            }
        }
    }

    /** Preparation shares this bound client and its admission. Redirect decisions stay with discovery. */
    fun readPreparation(task: HttpTask, control: ProbeControl, timeoutMs: Int,
        stopFailure: () -> PlaybackPreparationFailure?): PlaybackPreparationResult =
        readPlaybackPreparation(task, control, timeoutMs, SystemClock::elapsedRealtime, executor, stopFailure) { request ->
            mediaClient.newCall(request, mayContainMedia = false, followRedirects = false)
        }

    fun matches(binding: PlaybackNetworkBinding<Network>): Boolean {
        return isCurrent() && binding.matches(network, link, selection)
    }

    fun isCurrent(): Boolean {
        verifyContext()
        return !closed.get() && !contextInvalidated.get()
    }

    fun downloadSpeed(): PlaybackDownloadSpeed {
        if (closed.get()) return PlaybackDownloadSpeed.Unavailable
        val observation = mediaClient.downloadSpeed()
        return if (closed.get()) PlaybackDownloadSpeed.Unavailable else observation
    }

    private fun verifyContext() {
        if (closed.get() || contextInvalidated.get()) return
        val valid = runCatching {
            val snapshot = networks.snapshot()
            snapshot.vpn == VpnObservation.NOT_DETECTED && snapshot.physical.any { it.network == network } &&
                networks.selectedLink(network)?.let {
                    equivalentLink(it, link) && playbackNetworkDnsAdmitted(snapshot.vpn, it, selection, Build.VERSION.SDK_INT >= 28)
                } == true
        }.getOrDefault(false)
        if (!valid) invalidate()
    }

    private fun invalidate() {
        if (closed.get() || !contextInvalidated.compareAndSet(false, true)) return
        evidence.geoIpForeground(false)
        try {
            onContextInvalidated?.invoke()
        } finally {
            close()
        }
    }

    /** Receive the process authority only after lawful Session admission. */
    fun receiveGeoIpContext(foundation: GeoIpFoundation) {
        if (isCurrent()) evidence.receiveGeoIpContext(foundation)
    }

    /** The Session owner requalifies the network before reopening foreground admission. */
    fun geoIpForeground(foreground: Boolean) {
        if (!closed.get() && !contextInvalidated.get()) evidence.geoIpForeground(foreground)
    }

    override fun close() { seal() }

    fun seal(cutOffMs: Long? = null): Long? {
        val retire = closed.compareAndSet(false, true)
        val cutOff = mediaClient.seal(cutOffMs)
        if (!retire) return cutOff
        preparedMaster.set(null)
        payloads.close()
        dns.close()
        val subscription = observer.getAndSet(null)
        if (subscription == null) retirement?.observerClosed()
        else executor.execute {
            if (runCatching(subscription::close).isSuccess) retirement?.observerClosed()
        }
        return cutOff
    }

    companion object {
        /** Observe before resolving an explicit Setup binding or selecting the current Automatic connection. */
        fun open(context: Context, networks: AndroidNetworks, dns: DnsSelection,
            route: PlaybackTransportRoute, expected: PlaybackNetworkBinding<Network>? = null,
            resolvedAtConfirmation: Boolean = false): PlaybackSessionTransport {
            val opening = Any()
            var active: PlaybackSessionTransport? = null
            val lostWhileOpening = mutableSetOf<Network>()
            var vpnWhileOpening = false
            route.retirement?.observerOpening()
            val subscription = networks.observe(
                changed = { synchronized(opening) { active }?.verifyContext() },
                physicalLost = { lost ->
                    val transport = synchronized(opening) {
                        active.also { if (it == null) lostWhileOpening.add(lost) }
                    }
                    if (transport != null && transport.network == lost) transport.invalidate()
                },
                vpnDetected = {
                    val transport = synchronized(opening) {
                        active.also { if (it == null) vpnWhileOpening = true }
                    }
                    transport?.invalidate()
                },
                registrationSettled = { route.retirement?.observerClosed() },
            )
            try {
                val snapshot = networks.snapshot()
                if (snapshot.vpn == VpnObservation.DETECTED) throw IOException(VPN_PRESENT)
                if (snapshot.vpn != VpnObservation.NOT_DETECTED) throw IOException("Playback could not verify VPN status.")
                val links = snapshot.physical.mapNotNull { physical ->
                    networks.selectedLink(physical.network)?.let { physical to it }
                }
                val selected = if (resolvedAtConfirmation || expected?.explicitlySelected == true) {
                    val bound = requireNotNull(expected)
                    links.singleOrNull { it.first.network == bound.network }
                } else {
                    selectAutomaticPlaybackNetwork(links) { it.first.isDefault }
                }
                val (physical, link) = selected ?: throw IOException("No unambiguous eligible Playback network is available.")
                if (expected != null && !expected.matches(physical.network, link, dns)) {
                    throw IOException("The selected Playback Network or DNS policy differs from Setup.")
                }
                if (!route.eligible(link)) throw IOException("The selected network has no eligible route.")
                if (!playbackNetworkDnsAdmitted(snapshot.vpn, link, dns, Build.VERSION.SDK_INT >= 28)) {
                    throw IOException("Playback could not verify the selected DNS policy.")
                }
                val nativePop = AndroidNativePop.open(context.applicationContext.assets)
                val transport = synchronized(opening) {
                    if (vpnWhileOpening || physical.network in lostWhileOpening) {
                        throw IOException("The Playback network context changed during opening.")
                    }
                    PlaybackSessionTransport(networks, physical.network, link, dns, nativePop, route).also {
                        it.observer.set(subscription)
                        active = it
                        lostWhileOpening.clear()
                        route.retirement?.transportOpened(it)
                    }
                }
                transport.verifyContext()
                transport.mediaClient.checkActive()
                return transport
            } catch (failure: Exception) {
                val transport = synchronized(opening) { active }
                if (transport != null) transport.close()
                else if (runCatching(subscription::close).isSuccess) route.retirement?.observerClosed()
                throw failure
            }
        }

        private val mediaResourceTypes = setOf(C.DATA_TYPE_MANIFEST, C.DATA_TYPE_STEERING_MANIFEST,
            C.DATA_TYPE_MEDIA, C.DATA_TYPE_MEDIA_INITIALIZATION)
    }
}

internal fun <T> selectAutomaticPlaybackNetwork(eligible: List<T>, isDefault: (T) -> Boolean): T? {
    val defaults = eligible.filter(isDefault)
    return if (defaults.isEmpty()) eligible.singleOrNull() else defaults.singleOrNull()
}

internal fun playbackNetworkDnsAdmitted(
    vpn: VpnObservation,
    link: LocalLinkDetails?,
    selection: DnsSelection,
    canObservePrivateDns: Boolean,
): Boolean = vpn == VpnObservation.NOT_DETECTED &&
    playbackDnsValidity(link, selection, canObservePrivateDns) == PlaybackDnsValidity.POLICY_COMPATIBLE

private fun equivalentLink(current: LocalLinkDetails, saved: LocalLinkDetails): Boolean =
    current.interfaceName == saved.interfaceName && current.privateDns == saved.privateDns &&
        current.configuredDns == saved.configuredDns && current.addresses.toSet() == saved.addresses.toSet() &&
        current.routes.toSet() == saved.routes.toSet()

/** Retains each Call until the Media3 DataSource retires this particular load. */
@androidx.annotation.OptIn(UnstableApi::class)
private class SessionMediaSource(private val http: PlaybackHttpSession, private val evidence: PlaybackTransportEvidence? = null,
    private val retirement: PlaybackResourceObservation? = null, private val mayContainMedia: Boolean = true,
    private val followRedirects: Boolean, private val onOpen: (() -> Unit)? = null) : DataSource {
    private var owned: Call? = null
    private var ticket: PlaybackReadTicket? = null
    private val media = OkHttpDataSource.Factory { request ->
        check(owned == null)
        http.newCall(request, ticket = ticket, mayContainMedia = mayContainMedia, followRedirects = followRedirects)
            .also { owned = it }
    }.createDataSource()

    override fun open(dataSpec: DataSpec): Long = try {
        retirement?.sourceOpened(this, Thread.currentThread())
        http.checkActive()
        onOpen?.invoke()
        ticket = evidence?.begin(dataSpec, dataSpec.position, dataSpec.length)
        media.open(dataSpec)
    } catch (failure: IOException) {
        evidence?.failed(ticket)
        close()
        throw privateFailure(failure)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        http.checkActive()
        return try {
            media.read(buffer, offset, length).also { evidence?.effective(ticket, it) }
        } catch (failure: IOException) {
            evidence?.failed(ticket)
            throw privateFailure(failure)
        } catch (failure: IllegalStateException) {
            // Okio can report a closed source before the cancelled socket reports an I/O error.
            http.checkActive()
            throw failure
        }
    }

    override fun addTransferListener(transferListener: TransferListener) = media.addTransferListener(transferListener)
    override fun getUri() = media.uri
    override fun getResponseHeaders() = media.responseHeaders

    override fun close() {
        try {
            media.close()
            retirement?.sourceClosed(this)
        } finally {
            owned?.cancel()
            owned = null
            ticket = null
        }
    }
}
/** Preserve native failure classification and the permitted Retry-After value without raw URLs or bodies. */
@androidx.annotation.OptIn(UnstableApi::class)
private fun privateFailure(failure: IOException): IOException {
    val data = DataSpec(Uri.EMPTY)
    return when (failure) {
        is HttpDataSource.InvalidResponseCodeException -> {
            val delay = failure.headerFields.entries.singleOrNull { it.key.equals("Retry-After", ignoreCase = true) }
                ?.value?.singleOrNull()?.takeIf { it.length <= 16 && it.all(Char::isDigit) }
            val headers = if (delay == null) emptyMap() else mapOf("Retry-After" to listOf(delay))
            val cause = if (failure.responseCode == 416) androidx.media3.datasource.DataSourceException(failure.reason) else null
            HttpDataSource.InvalidResponseCodeException(failure.responseCode, "", cause, headers, data, byteArrayOf())
        }
        is HttpDataSource.InvalidContentTypeException -> HttpDataSource.InvalidContentTypeException("unsupported", data)
        is HttpDataSource.HttpDataSourceException -> HttpDataSource.HttpDataSourceException(data, failure.reason, failure.type)
        is InterruptedIOException -> InterruptedIOException("The Playback resource was interrupted.")
        else -> IOException("The Playback resource operation failed.")
    }
}
