package io.github.aud_sin.presto.tv.playback

import io.github.aud_sin.presto.tv.playback.setup.PreparationMemory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPreparationLifecycleTest {
    @Test fun foregroundStartsPreparationAndMeasurementWaitsForActualExit() = runBlocking {
        withTimeout(2_000) {
            val started = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val retired = CompletableDeferred<Unit>()
            val resumed = CompletableDeferred<Unit>()
            var starts = 0
            var artworkActive = false
            val lifecycle = PlaybackPreparationLifecycle(this, prepare = {
                if (++starts == 1) {
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                        withContext(NonCancellable) { retired.await() }
                    }
                } else resumed.complete(Unit)
            }, suspendArtwork = { artworkActive = false }, resumeArtwork = { artworkActive = true },
                awaitNetworkRelease = { !artworkActive && retired.isCompleted })
            lifecycle.foreground(true)
            started.await()
            assertTrue(artworkActive)
            val benchmark = lifecycle.hold()
            val playback = lifecycle.hold()
            val release = async { lifecycle.awaitRelease() }
            cancelled.await()
            assertFalse(release.isCompleted)
            assertFalse(artworkActive)

            // A rapid foreground change cannot forget an older cancelling worker.
            lifecycle.foreground(false)
            lifecycle.foreground(true)
            retired.complete(Unit)
            assertTrue(release.await())
            benchmark.close()
            yield()
            assertEquals(1, starts)
            playback.close()
            resumed.await()
            assertTrue(artworkActive)
            lifecycle.foreground(false)
        }
    }

    @Test fun sharedPreparationReusesAFlightAndOnlyRetainsFreshResults() = runBlocking {
        withTimeout(2_000) {
            var clock = 0
            var loads = 0
            val memory = PreparationMemory<String, Int>(2) { it > clock }
            val network = CompletableDeferred<Int>()
            val leader = async(start = CoroutineStart.UNDISPATCHED) { memory.receive("master") { loads++; network.await() } }
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { memory.receive("master") { error("Duplicate flight.") } }
            network.complete(5)
            assertEquals(5, leader.await())
            assertEquals(5, waiter.await())
            assertEquals(5, memory.receive("master") { error("Fresh result was lost.") })
            assertEquals(1, loads)
            clock = 5
            assertEquals(10, memory.receive("master") { ++loads; 10 })
            assertEquals(2, loads)
            assertEquals(11, memory.receive("master", refresh = true, retain = { false }) { 11 })
            assertEquals(12, memory.receive("master") { 12 })
        }
    }
}
