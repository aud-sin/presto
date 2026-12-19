package io.github.aud_sin.presto.tv.network

import io.github.aud_sin.presto.tv.measurement.DnsAnswer
import io.github.aud_sin.presto.tv.measurement.DnsAttempt
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsRecordType
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import io.github.aud_sin.presto.tv.measurement.HttpReply
import io.github.aud_sin.presto.tv.measurement.HttpTask
import io.github.aud_sin.presto.tv.measurement.Outcome
import io.github.aud_sin.presto.tv.measurement.ResolverProfile
import io.github.aud_sin.presto.tv.measurement.addressOrder
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.CNAMERecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Opcode
import org.xbill.DNS.Rcode
import org.xbill.DNS.Record
import org.xbill.DNS.Section
import org.xbill.DNS.Type
import org.xbill.DNS.WireParseException

private const val UDP_LIMIT = 4_096
private const val DNS_MESSAGE_LIMIT = 65_535L
internal const val DNS_MEDIA_TYPE = "application/dns-message"
private val dnsLabel = Regex("[A-Za-z0-9_-]{1,63}")
private val dnsDeadlines = ScheduledThreadPoolExecutor(1) { task ->
    Thread(task, "Presto DNS deadline").apply { isDaemon = true }
}.apply { removeOnCancelPolicy = true }

internal fun dnsExchange(
    target: InetSocketAddress,
    host: String,
    recordType: DnsRecordType,
    protocol: DnsProtocol,
    timeoutMs: Int,
    control: ProbeControl,
    validSource: (InetSocketAddress?) -> Boolean = { true },
    bindDatagram: (DatagramSocket) -> Unit = {},
    streamSocket: () -> Socket = ::Socket,
    tlsHostname: String? = null,
    tlsFactory: () -> SSLSocketFactory = { SSLSocketFactory.getDefault() as SSLSocketFactory },
): DnsAttempt {
    require(protocol != DnsProtocol.DOH && (protocol == DnsProtocol.DOT) == (tlsHostname != null))
    val start = System.nanoTime()
    var local: InetSocketAddress? = null
    var peer: InetSocketAddress? = null
    var verifiedBinding = false
    var tlsVersion: String? = null
    var sni: String? = null
    val query = dnsQuestion(host, recordType)
    val wire = query.toWire()
    val observed = try {
        val reply = if (protocol == DnsProtocol.UDP) {
            DatagramSocket(null).use { socket ->
                control.during(socket::close) {
                    bindDatagram(socket)
                    socket.connect(target)
                    local = socket.localSocketAddress as? InetSocketAddress
                    peer = socket.remoteSocketAddress as? InetSocketAddress
                    if (peer != target || !validSource(local)) throw ProbeFailure("The DNS socket route could not be verified.")
                    verifiedBinding = true
                    socket.send(DatagramPacket(wire, wire.size))
                    socket.soTimeout = remainingDnsTime(start, timeoutMs)
                    val packet = DatagramPacket(ByteArray(UDP_LIMIT + 1), UDP_LIMIT + 1)
                    socket.receive(packet)
                    if (packet.length > UDP_LIMIT) throw WireParseException("Response packet limit exceeded.")
                    packet.data.copyOf(packet.length)
                }
            }
        } else {
            streamSocket().use { socket ->
                control.during(socket::close) {
                    val deadline = dnsDeadlines.schedule({ socket.close() }, remainingDnsTime(start, timeoutMs).toLong(),
                        TimeUnit.MILLISECONDS)
                    try {
                        socket.connect(target, remainingDnsTime(start, timeoutMs))
                        local = socket.localSocketAddress as? InetSocketAddress
                        peer = socket.remoteSocketAddress as? InetSocketAddress
                        if (peer != target || !validSource(local)) throw ProbeFailure("The DNS socket route could not be verified.")
                        verifiedBinding = true
                        if (tlsHostname == null) {
                            exchangeDnsFrame(socket, wire, start, timeoutMs)
                        } else {
                            (tlsFactory().createSocket(socket, tlsHostname, target.port, true) as SSLSocket).use { secure ->
                                secure.sslParameters = secure.sslParameters.apply {
                                    endpointIdentificationAlgorithm = "HTTPS"
                                    serverNames = listOf(SNIHostName(tlsHostname))
                                }
                                sni = tlsHostname
                                secure.soTimeout = remainingDnsTime(start, timeoutMs)
                                secure.startHandshake()
                                tlsVersion = secure.session.protocol
                                exchangeDnsFrame(secure, wire, start, timeoutMs)
                            }
                        }
                    } finally {
                        deadline.cancel(false)
                    }
                }
            }
        }
        remainingDnsTime(start, timeoutMs)
        decodeDnsReply(host, protocol, query, Message(reply))
    } catch (error: IOException) {
        val status = when {
            error is InterruptedIOException || elapsedMs(start) >= timeoutMs -> DnsStatus.TIMEOUT
            error is WireParseException || error is EOFException -> DnsStatus.INVALID_RESPONSE
            error is SSLException -> DnsStatus.TLS_ERROR
            else -> DnsStatus.NETWORK_ERROR
        }
        val detail = when (status) {
            DnsStatus.TIMEOUT -> "DNS timed out."
            DnsStatus.INVALID_RESPONSE -> "Malformed or incomplete DNS response."
            DnsStatus.TLS_ERROR -> "DNS TLS handshake or certificate verification failed."
            else -> (error as? ProbeFailure)?.message ?: "The DNS socket failed."
        }
        DnsAttempt(host, protocol, status, detail = detail)
    }
    val stop = control.stopped
    return observed.copy(
        elapsedMs = elapsedMs(start), local = socketAddress(local), peer = socketAddress(peer),
        status = if (stop == null) observed.status else DnsStatus.INTERRUPTED,
        detail = stop?.reason ?: observed.detail,
        verifiedBinding = verifiedBinding, tlsVerified = tlsVersion != null, tlsVersion = tlsVersion, sni = sni,
    )
}

internal fun dohExchange(
    host: String,
    recordType: DnsRecordType,
    profile: ResolverProfile,
    request: (HttpTask) -> HttpReply,
): DnsAttempt {
    val protocol = DnsProtocol.DOH
    val query = dnsQuestion(host, recordType)
    val url = requireNotNull(profile.endpoint).toHttpUrl()
    val reply = request(HttpTask(url, "dns_doh", DNS_MESSAGE_LIMIT, requireNotNull(profile.address), keepBody = true,
        dnsMessage = query.toWire()))
    val transfer = reply.transfer
    val result = if (transfer.outcome == Outcome.COMPLETE) {
        try {
            if (transfer.headers["content-type"]?.substringBefore(';')?.trim()?.lowercase() != DNS_MEDIA_TYPE) {
                DnsAttempt(host, protocol, DnsStatus.INVALID_RESPONSE, detail = "Unexpected DoH response media type.")
            } else {
                decodeDnsReply(host, protocol, query, Message(reply.body))
            }
        } catch (_: IOException) {
            DnsAttempt(host, protocol, DnsStatus.INVALID_RESPONSE, detail = "Malformed or incomplete DNS response.")
        }
    } else {
        val status = when (transfer.outcome) {
            Outcome.HTTP_ERROR -> DnsStatus.HTTP_ERROR
            Outcome.INVALID_RESPONSE, Outcome.INVALID_RANGE -> DnsStatus.INVALID_RESPONSE
            Outcome.INCOMPLETE -> DnsStatus.INCOMPLETE
            Outcome.TIMEOUT -> DnsStatus.TIMEOUT
            Outcome.INTERRUPTED -> DnsStatus.INTERRUPTED
            Outcome.PAYLOAD_LIMIT -> DnsStatus.PAYLOAD_LIMIT
            Outcome.BUDGET_LIMITED -> DnsStatus.BUDGET_LIMITED
            Outcome.TLS_ERROR -> DnsStatus.TLS_ERROR
            Outcome.ROUTE_UNVERIFIED -> DnsStatus.ROUTE_UNVERIFIED
            else -> DnsStatus.NETWORK_ERROR
        }
        DnsAttempt(host, protocol, status, detail = transfer.detail)
    }
    val route = transfer.route
    return result.copy(elapsedMs = (transfer.totalSeconds * 1000).toLong(),
        local = route.local, peer = route.peer, verifiedBinding = route.verifiedBinding,
        tlsVerified = transfer.tlsVerified, tlsVersion = route.tlsVersion, sni = route.sni, httpHost = route.httpHost,
        httpStatus = transfer.status, bytes = transfer.bytes, startedUtc = transfer.startedUtc)
}

internal fun dnsQuestion(host: String, recordType: DnsRecordType): Message =
    Message.newQuery(Record.newRecord(Name.fromString(host.trimEnd('.') + "."), Type.value(recordType.name), DClass.IN))

private fun exchangeDnsFrame(socket: Socket, wire: ByteArray, start: Long, timeoutMs: Int): ByteArray {
    socket.getOutputStream().write(byteArrayOf((wire.size shr 8).toByte(), wire.size.toByte()) + wire)
    val length = readDnsBytes(socket, 2, start, timeoutMs)
    val size = ((length[0].toInt() and 255) shl 8) or (length[1].toInt() and 255)
    return readDnsBytes(socket, size, start, timeoutMs)
}

private fun readDnsBytes(socket: Socket, size: Int, start: Long, timeoutMs: Int): ByteArray {
    val bytes = ByteArray(size)
    val input = socket.getInputStream()
    var read = 0
    while (read < size) {
        socket.soTimeout = remainingDnsTime(start, timeoutMs)
        val count = input.read(bytes, read, size - read)
        if (count < 0) throw EOFException()
        read += count
    }
    return bytes
}

private fun remainingDnsTime(start: Long, timeoutMs: Int): Int {
    val remaining = timeoutMs - elapsedMs(start)
    if (remaining <= 0) throw SocketTimeoutException()
    return remaining.toInt()
}

internal fun decodeDnsReply(host: String, protocol: DnsProtocol, query: Message, reply: Message): DnsAttempt {
    fun result(status: DnsStatus, detail: String? = null, rcode: String? = null) =
        DnsAttempt(host, protocol, status, rcode = rcode, detail = detail)

    if (reply.header.getID() != query.header.getID() || !reply.header.getFlag(Flags.QR.toInt()) ||
        reply.header.opcode != Opcode.QUERY || reply.getSection(Section.QUESTION) != listOf(query.question)
    ) return result(DnsStatus.INVALID_RESPONSE, "DNS response did not match the query.")
    if (reply.header.getFlag(Flags.TC.toInt())) return result(DnsStatus.TRUNCATED, "DNS response was truncated.")
    val rcode = Rcode.string(reply.rcode)

    val records = reply.getSection(Section.ANSWER).filter { it.dClass == DClass.IN }
    if (records.any { (it is ARecord || it is AAAARecord || it is CNAMERecord) && !validDnsName(it.name) } ||
        records.filterIsInstance<CNAMERecord>().any { !validDnsName(it.target) }) {
        return result(DnsStatus.INVALID_RESPONSE, "DNS returned an invalid owner or alias name.", rcode)
    }
    val evidence = records.mapNotNull { record ->
        when (record) {
            is ARecord -> DnsAnswer(record.name.toString(), "A", record.address.hostAddress.orEmpty(), record.ttl)
            is AAAARecord -> DnsAnswer(record.name.toString(), "AAAA", record.ipv6Address().hostAddress.orEmpty(), record.ttl)
            is CNAMERecord -> DnsAnswer(record.name.toString(), "CNAME", record.target.toString(), record.ttl)
            else -> null
        }
    }
    if (reply.rcode != Rcode.NOERROR) {
        return result(DnsStatus.DNS_ERROR, "DNS returned $rcode.", rcode).copy(records = evidence)
    }
    var name = query.question.name
    val seen = mutableSetOf<Name>()
    while (seen.add(name)) {
        val atName = records.filter { it.name == name }
        val aliases = atName.filterIsInstance<CNAMERecord>().map { it.target }.distinct()
        val addresses = atName.filter { it.type == query.question.type }.mapNotNull {
            when (it) {
                is ARecord -> it.address
                is AAAARecord -> it.ipv6Address()
                else -> null
            }
        }
        if (aliases.size > 1 || (aliases.isNotEmpty() && addresses.isNotEmpty())) {
            return result(DnsStatus.INVALID_RESPONSE, "DNS returned conflicting answers.", rcode).copy(records = evidence)
        }
        name = aliases.singleOrNull() ?: return result(DnsStatus.ANSWERED, rcode = rcode).copy(
            records = evidence, addresses = addresses.distinct().sortedWith(addressOrder),
            alias = name.takeIf { it != query.question.name && addresses.isEmpty() }?.toString(),
        )
    }
    return result(DnsStatus.CNAME_LOOP, "DNS returned an alias loop.", rcode).copy(records = evidence)
}

private fun AAAARecord.ipv6Address(): InetAddress = Inet6Address.getByAddress(null, rdataToWireCanonical(), -1)

private fun validDnsName(name: Name): Boolean =
    name.toString().trimEnd('.').split('.').all(dnsLabel::matches)

internal fun socketAddress(address: InetSocketAddress?): String? =
    address?.address?.hostAddress?.let { host -> if (':' in host) "[$host]:${address.port}" else "$host:${address.port}" }
