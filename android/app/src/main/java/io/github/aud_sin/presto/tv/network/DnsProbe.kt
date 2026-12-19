package io.github.aud_sin.presto.tv.network

import android.net.Network
import io.github.aud_sin.presto.tv.measurement.DnsProtocol
import io.github.aud_sin.presto.tv.measurement.DnsRecordType
import io.github.aud_sin.presto.tv.measurement.DnsStatus
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import org.xbill.DNS.Message

internal data class DnsObservation(
    val resolver: String,
    val local: String?,
    val peer: String?,
    val answers: List<Inet4Address>,
    val elapsedMs: Long,
    val failure: String?,
)

internal const val DNS_TIMEOUT_MS = 3_000

internal fun probeDns(network: Network, resolver: Inet4Address, host: String, control: ProbeControl): DnsObservation {
    val result = dnsExchange(InetSocketAddress(resolver, 53), host, DnsRecordType.A, DnsProtocol.UDP,
        DNS_TIMEOUT_MS, control, bindDatagram = network::bindSocket)
    return DnsObservation(resolver.hostAddress.orEmpty(), result.local, result.peer, result.addresses.filterIsInstance<Inet4Address>(),
        result.elapsedMs, result.detail)
}

internal fun answerAddresses(query: Message, reply: Message): List<Inet4Address> {
    val result = decodeDnsReply(query.question.name.toString(), DnsProtocol.UDP, query, reply)
    if (result.status != DnsStatus.ANSWERED) throw ProbeFailure(result.detail ?: "The DNS response failed.")
    return result.addresses.filterIsInstance<Inet4Address>()
}

internal fun ipv4(a: Int, b: Int, c: Int, d: Int): Inet4Address =
    InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())) as Inet4Address

internal fun Inet4Address.isPublicProbePeer(): Boolean {
    val (a, b, c) = address.map { it.toInt() and 255 }
    return !isLoopbackAddress && !isSiteLocalAddress && !isLinkLocalAddress &&
        a in 1..223 && !(a == 100 && b in 64..127) &&
        !(a == 192 && b == 0 && (c == 0 || c == 2)) &&
        !(a == 198 && (b in 18..19 || (b == 51 && c == 100))) &&
        !(a == 203 && b == 0 && c == 113)
}

internal fun addressIssue(address: InetAddress): String? {
    if (address is Inet4Address) {
        val (a, b) = address.address.map { it.toInt() and 255 }
        if (a == 198 && b in 18..19) return "possible_fake_ip"
        return "non_public_address".takeUnless { address.isPublicProbePeer() }
    }
    if (address !is Inet6Address) return "non_public_address"
    val bytes = address.address
    val prefix = ByteBuffer.wrap(bytes)
    val first = prefix.short.toInt() and 0xffff
    val second = prefix.short.toInt() and 0xffff
    val third = prefix.short.toInt() and 0xffff
    if (first == 0x2001 && second == 2 && third == 0) return "possible_fake_ip"
    if (first !in 0x2000..0x3fff || first == 0x2002 || (first == 0x3fff && second < 0x1000)) {
        return "non_public_address"
    }
    if (first == 0x2001) {
        if (second == 0xdb8) return "non_public_address"
        val globalSpecial = second == 3 || (second == 4 && third == 0x112) || second in 0x20..0x3f ||
            (second == 1 && (4..14).all { bytes[it] == 0.toByte() } && bytes.last() in 1..3)
        if (second < 0x200 && !globalSpecial) return "non_public_address"
    }
    return null
}
