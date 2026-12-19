package io.github.aud_sin.presto.tv.playback

import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class InlineSteeringPayloadsTest {
    @Test fun distinctPayloadsGetDistinctKeysAndCopies() {
        val store = InlineSteeringPayloads()
        val input = byteArrayOf(7, 8)
        val first = store.register(input)
        val second = store.register(byteArrayOf(10, 11))
        assertNotEquals(first, second)
        assertEquals(first, store.register(input))
        input[0] = 0
        val output = ByteArray(2)
        assertEquals(2, store.read(first, 0, output, 0, 2))
        assertArrayEquals(byteArrayOf(7, 8), output)
    }

    @Test fun closingRejectsExistingAndNewDemand() {
        val store = InlineSteeringPayloads()
        val key = store.register(byteArrayOf(1))
        store.close()
        store.close()
        assertThrows(IOException::class.java) { store.read(key, 0, ByteArray(1), 0, 1) }
        assertThrows(IOException::class.java) { store.register(byteArrayOf(2)) }
        assertThrows(IOException::class.java) { InlineSteeringPayloads().size(key) }
    }

    @Test fun boundedStoreKeepsExistingEntriesOnRejection() {
        val store = InlineSteeringPayloads()
        val first = store.register(byteArrayOf(1))
        assertThrows(IOException::class.java) { store.register(ByteArray(65_537)) }
        for (value in 2..4) store.register(byteArrayOf(value.toByte()))
        assertThrows(IOException::class.java) { store.register(byteArrayOf(5)) }
        assertEquals(1, store.size(first))
    }

    @Test fun concurrentReadersKeepTheirPayloadAssociation() {
        val store = InlineSteeringPayloads()
        val first = store.register(byteArrayOf(1))
        val second = store.register(byteArrayOf(2))
        val threads = Executors.newFixedThreadPool(2)
        try {
            val firstRead = threads.submit<ByteArray> { ByteArray(1).also { store.read(first, 0, it, 0, 1) } }
            val secondRead = threads.submit<ByteArray> { ByteArray(1).also { store.read(second, 0, it, 0, 1) } }
            assertArrayEquals(byteArrayOf(1), firstRead.get(5, TimeUnit.SECONDS))
            assertArrayEquals(byteArrayOf(2), secondRead.get(5, TimeUnit.SECONDS))
        } finally {
            threads.shutdownNow()
            store.close()
        }
    }
}
