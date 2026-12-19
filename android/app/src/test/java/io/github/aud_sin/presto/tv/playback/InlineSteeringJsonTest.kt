package io.github.aud_sin.presto.tv.playback

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class InlineSteeringJsonTest {
    @Test fun onlyTheUniqueTopLevelEmptyMemberChanges() {
        val keep = "\"TTL\":2e1,\"x\":[{\"PATHWAY-CLONES\":[ ],\"value\":\"a\\u0062\"}]"
        val omitted = "{$keep}".encodeToByteArray()
        assertArrayEquals(omitted, inlineSteeringParserBytes("{\"PATHWAY-CLONES\":[ ],$keep}".encodeToByteArray()))
        assertArrayEquals(omitted, inlineSteeringParserBytes("{$keep,\"PATHWAY-CLONES\":[]}".encodeToByteArray()))
        val original = "{\"TTL\":2e1,\"PATHWAY-CLONES\":[],\"x\":[1]}".encodeToByteArray()
        val captured = original.copyOf()
        assertArrayEquals("{\"TTL\":2e1,\"x\":[1]}".encodeToByteArray(), inlineSteeringParserBytes(original))
        assertArrayEquals(captured, original)
    }

    @Test fun omissionAndNonEmptyClonesKeepTheOriginalBytes() {
        val omitted = "{ \"VERSION\":1 }".encodeToByteArray()
        val nonEmpty = "{\"PATHWAY-CLONES\":[{\"ID\":\"copy\",\"BASE-ID\":\"a\",\"URI-REPLACEMENT\":{}}]}".encodeToByteArray()
        assertSame(omitted, inlineSteeringParserBytes(omitted))
        assertSame(nonEmpty, inlineSteeringParserBytes(nonEmpty))
    }

    @Test fun invalidOrAmbiguousInputDoesNotGetRepaired() {
        for (body in listOf("\"PATHWAY-CLONES\":null", "\"PATHWAY-CLONES\":{}", "\"PATHWAY-CLONES\":[3]",
            "\"PATHWAY-CLONES\":[],\"PATHWAY-CLON\\u0045S\":[]", "\"PATHWAY-CLONES\":[],\"TTL\":\"20\"",
            "\"PATHWAY-CLONES\":[],\"x\":[0,]", "\"PATHWAY-CLONES\":[],\"x\":{\"a\":1,\"a\":2}")) {
            assertThrows(IOException::class.java) { inlineSteeringParserBytes("{$body}".encodeToByteArray()) }
        }
        assertThrows(IOException::class.java) { inlineSteeringParserBytes(byteArrayOf(-128)) }
    }
}
