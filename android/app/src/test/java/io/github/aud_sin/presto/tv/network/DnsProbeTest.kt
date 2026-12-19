package io.github.aud_sin.presto.tv.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import org.xbill.DNS.ARecord
import org.xbill.DNS.CNAMERecord
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.Section
import org.xbill.DNS.Type

class DnsProbeTest {
    private val hostname = Name.fromString("cdn.example.")
    private val alias = Name.fromString("edge.example.")
    private val query = Message.newQuery(Record.newRecord(hostname, Type.A, DClass.IN))

    @Test fun acceptsOnlyMatchingAnswerChainAndSortsNumerically() {
        val reply = response()
        val later = ipv4(192, 0, 2, 11)
        val earlier = ipv4(192, 0, 2, 2)
        reply.addRecord(CNAMERecord(hostname, DClass.IN, 30, alias), Section.ANSWER)
        reply.addRecord(ARecord(alias, DClass.IN, 30, later), Section.ANSWER)
        reply.addRecord(ARecord(alias, DClass.IN, 30, earlier), Section.ANSWER)
        reply.addRecord(ARecord(Name.fromString("other.example."), DClass.IN, 30, ipv4(192, 0, 2, 1)), Section.ANSWER)
        reply.addRecord(ARecord(alias, DClass.IN, 30, ipv4(192, 0, 2, 3)), Section.ADDITIONAL)
        assertEquals(listOf(earlier, later), answerAddresses(query, Message(reply.toWire())))
    }

    @Test fun rejectsAnUnrelatedReplyAndTruncation() {
        val unrelated = response((query.header.getID() + 1) and 0xffff)
        assertThrows(ProbeFailure::class.java) { answerAddresses(query, unrelated) }
        val truncated = response().apply { header.setFlag(Flags.TC.toInt()) }
        assertThrows(ProbeFailure::class.java) { answerAddresses(query, truncated) }
    }

    @Test fun excludesPrivateAndDocumentationAddressesFromHttps() {
        assertFalse(ipv4(10, 0, 0, 1).isPublicProbePeer())
        assertFalse(ipv4(192, 0, 2, 1).isPublicProbePeer())
    }

    private fun response(id: Int = query.header.getID()) = Message(id).apply {
        header.setFlag(Flags.QR.toInt())
        addRecord(query.question, Section.QUESTION)
    }
}
