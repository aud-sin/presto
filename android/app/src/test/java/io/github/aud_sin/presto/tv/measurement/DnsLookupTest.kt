package io.github.aud_sin.presto.tv.measurement

import io.github.aud_sin.presto.tv.network.ProbeControl
import io.github.aud_sin.presto.tv.network.decodeDnsReply
import io.github.aud_sin.presto.tv.network.ipv4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xbill.DNS.AAAARecord
import org.xbill.DNS.ARecord
import org.xbill.DNS.CNAMERecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Rcode
import org.xbill.DNS.Record
import org.xbill.DNS.Section
import org.xbill.DNS.Type

class DnsLookupTest {
    private val host = "vod-ap-aoc.tv.apple.com"
    private val alias = "edge.example."
    private val profile = ResolverProfile("fixture", "Fixture", ipv4(8, 8, 8, 8), DnsProtocol.UDP)

    @Test fun eachAliasUsesTheSelectedTransportWithBoundedTcpFallback() {
        val peer = ipv4(17, 253, 117, 135)
        for (cause in listOf(DnsStatus.TRUNCATED, DnsStatus.TIMEOUT, DnsStatus.NETWORK_ERROR)) {
            val result = lookupDns(host, profile, DnsRecordType.A, { current, protocol ->
                when {
                    current == host && protocol == DnsProtocol.UDP -> DnsAttempt(current, protocol, cause, elapsedMs = 12)
                    current == host -> DnsAttempt(current, protocol, DnsStatus.ANSWERED, elapsedMs = 7, alias = alias)
                    else -> DnsAttempt(current, protocol, DnsStatus.ANSWERED, elapsedMs = 3, addresses = listOf(peer))
                }
            }, ProbeControl())
            assertEquals(DnsStatus.RESOLVED, result.evidence.status)
            assertEquals(listOf(peer), result.addresses)
            assertEquals(listOf(host, host, alias), result.evidence.attempts.map { it.host })
            assertEquals(listOf(DnsProtocol.UDP, DnsProtocol.TCP, DnsProtocol.UDP), result.evidence.attempts.map { it.protocol })
            assertEquals(cause, result.evidence.attempts[1].fallbackCause)
            assertEquals(22L, result.evidence.elapsedMs)
        }
    }

    @Test fun retainsRefusalsBudgetCutsAndRejectsNonPublicAnswers() {
        for (status in listOf(DnsStatus.DNS_ERROR, DnsStatus.INVALID_RESPONSE, DnsStatus.BUDGET_LIMITED)) {
            val result = lookupDns(host, profile, DnsRecordType.A, { current, protocol ->
                DnsAttempt(current, protocol, status)
            }, ProbeControl())
            assertEquals(status, result.evidence.status)
            assertEquals(1, result.evidence.attempts.size)
            assertTrue(result.addresses.isEmpty())
        }
        val private = lookupDns(host, profile, DnsRecordType.A, { current, protocol ->
            DnsAttempt(current, protocol, DnsStatus.ANSWERED, addresses = listOf(ipv4(198, 18, 0, 1)))
        }, ProbeControl())
        assertEquals(DnsStatus.ANOMALOUS_ANSWER, private.evidence.status)
    }

    @Test fun boundsAliasLoopsAndKeepsRecordsAndTtl() {
        val loop = lookupDns(host, profile, DnsRecordType.A, { current, protocol ->
            DnsAttempt(current, protocol, DnsStatus.ANSWERED, alias = if (current == host) alias else "$host.")
        }, ProbeControl())
        assertEquals(DnsStatus.CNAME_LOOP, loop.evidence.status)
        var index = 0
        val limit = lookupDns(host, profile, DnsRecordType.A, { current, protocol ->
            DnsAttempt(current, protocol, DnsStatus.ANSWERED, alias = "edge${index++}.example.")
        }, ProbeControl())
        assertEquals(DnsStatus.CNAME_LIMIT, limit.evidence.status)
        assertEquals(8, limit.evidence.attempts.size)

        val name = Name.fromString("$host.")
        val target = Name.fromString(alias)
        val query = Message.newQuery(Record.newRecord(name, Type.A, DClass.IN))
        val response = Message(query.header.getID()).apply {
            header.setFlag(Flags.QR.toInt())
            addRecord(query.question, Section.QUESTION)
            addRecord(CNAMERecord(name, DClass.IN, 40, target), Section.ANSWER)
            addRecord(ARecord(target, DClass.IN, 30, ipv4(17, 253, 117, 135)), Section.ANSWER)
        }
        val decoded = decodeDnsReply(host, DnsProtocol.UDP, query, Message(response.toWire()))
        assertEquals(DnsStatus.ANSWERED, decoded.status)
        assertEquals(listOf(40L, 30L), decoded.records.map { it.ttl })
        assertEquals(listOf("CNAME", "A"), decoded.records.map { it.type })
    }

    @Test fun retainsIpv6AnswerAnomaliesAndAliasesFromFailedReplies() {
        val name = Name.fromString("$host.")
        val target = Name.fromString(alias)
        val query = Message.newQuery(Record.newRecord(name, Type.AAAA, DClass.IN))
        val response = Message(query.header.getID()).apply {
            header.setFlag(Flags.QR.toInt())
            addRecord(query.question, Section.QUESTION)
            addRecord(CNAMERecord(name, DClass.IN, 40, target), Section.ANSWER)
            for (value in listOf("2001:2::5", "2001:db8::1", "::ffff:8.8.8.8")) {
                addRecord(AAAARecord(target, DClass.IN, 30, requireNotNull(parseAddress(value))), Section.ANSWER)
            }
        }
        val result = lookupDns(host, profile, DnsRecordType.AAAA, { current, protocol ->
            decodeDnsReply(current, protocol, query, Message(response.toWire()))
        }, ProbeControl())
        assertEquals(DnsStatus.ANOMALOUS_ANSWER, result.evidence.status)
        assertEquals(setOf("possible_fake_ip", "non_public_address"), result.evidence.attempts.single().issues.toSet())
        assertTrue(result.addresses.isEmpty())

        response.header.rcode = Rcode.NXDOMAIN
        val failed = decodeDnsReply(host, DnsProtocol.DOT, query, Message(response.toWire()))
        assertEquals(DnsStatus.DNS_ERROR, failed.status)
        assertEquals("NXDOMAIN", failed.rcode)
        assertEquals(DnsAnswer(name.toString(), "CNAME", target.toString(), 40), failed.records.first())
    }
}
