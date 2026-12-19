package io.github.aud_sin.presto.tv.playback

import androidx.media3.common.C
import androidx.media3.common.util.NetworkTypeObserver
import androidx.media3.common.util.UnstableApi
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackMeterAdmissionTest {
    @Test fun coldAcquisitionAndAdmissionAreSeparateAndTheNotificationIsOnlyATrigger() = runBlocking {
        val fixture = Fixture()
        val request = fixture.request()
        val receive = async(start = CoroutineStart.UNDISPATCHED) { request.receive { true } }
        fixture.runNext()
        assertEquals(listOf("acquire"), fixture.events)
        fixture.runNext()
        assertEquals(listOf("acquire", "check", "register"), fixture.events)
        fixture.notify(C.NETWORK_TYPE_WIFI)
        assertFalse(receive.isCompleted)
        assertEquals(1, fixture.listeners.size)
        fixture.type = C.NETWORK_TYPE_WIFI
        fixture.notify(C.NETWORK_TYPE_UNKNOWN)
        fixture.notify(C.NETWORK_TYPE_WIFI)
        assertSame(fixture.candidate, receive.await())
        assertEquals(listOf("acquire", "check", "register", "check", "check", "build"), fixture.events)
        assertTrue(request.retired())
    }

    @Test fun warmOfflineAndOtherEachQualifyWithoutAWaitingRegistration() = runBlocking {
        for (type in listOf(C.NETWORK_TYPE_OFFLINE, C.NETWORK_TYPE_OTHER)) {
            val fixture = Fixture(type)
            val request = fixture.request()
            val receive = async(start = CoroutineStart.UNDISPATCHED) { request.receive { true } }
            fixture.runNext()
            fixture.runNext()
            assertSame(fixture.candidate, receive.await())
            assertTrue(fixture.listeners.isEmpty())
            assertEquals(listOf("acquire", "check", "build"), fixture.events)
            assertTrue(request.retired())
            assertTrue(runCatching { request.receive { true } }.isFailure)
        }
    }

    @Test fun queueingExpiryCannotAcquireAnObserverAndCountsUntilTheWorkReturns() = runBlocking {
        val fixture = Fixture()
        val request = fixture.request(deadline = 10)
        val receive = async(start = CoroutineStart.UNDISPATCHED) { failure(request) }
        fixture.now = 10
        assertEquals(PlaybackMeterFailure.EXPIRED, receive.await())
        assertFalse(request.retired())
        fixture.runNext()
        assertTrue(request.retired())
        assertTrue(fixture.events.isEmpty())
    }

    @Test fun stalledUnknownExpiresAndLateNotificationCannotBuild() = runBlocking {
        val fixture = Fixture()
        val request = fixture.request(deadline = 10)
        val receive = async(start = CoroutineStart.UNDISPATCHED) { failure(request) }
        fixture.runNext()
        fixture.runNext()
        assertEquals(PlaybackMeterFailure.EXPIRED, receive.await())
        assertTrue(request.retired())
        fixture.type = C.NETWORK_TYPE_WIFI
        fixture.notify(fixture.type)
        assertEquals(listOf("acquire", "check", "register"), fixture.events)
    }

    @Test fun lateDeliveryAndOwnerRejectionCannotConsumeACandidate() = runBlocking {
        val late = Fixture(C.NETWORK_TYPE_WIFI)
        val expired = late.request()
        val receive = async(start = CoroutineStart.UNDISPATCHED) { failure(expired) }
        late.runNext()
        late.runNext()
        late.now = 2_000
        assertEquals(PlaybackMeterFailure.EXPIRED, receive.await())
        assertTrue(expired.retired())

        val stale = Fixture(C.NETWORK_TYPE_WIFI)
        val rejected = stale.request()
        val result = async(start = CoroutineStart.UNDISPATCHED) { rejected.receive { false } }
        stale.runNext()
        stale.runNext()
        assertNull(result.await())
        assertTrue(rejected.retired())
    }

    @Test fun cancellationDuringConstructionRevokesDeliveryBeforeWorkHasReturned() = runBlocking {
        val fixture = Fixture(C.NETWORK_TYPE_WIFI)
        lateinit var request: PlaybackMeterAdmission<Any>
        request = fixture.request {
            request.cancel()
            assertFalse(request.retired())
            fixture.candidate
        }
        val receive = async(start = CoroutineStart.UNDISPATCHED) { request.receive { error("Cancelled owner was requalified.") } }
        fixture.runNext()
        fixture.runNext()
        assertNull(receive.await())
        assertTrue(request.retired())
    }

    @Test fun cancelledAcquisitionStillSettlesTheQueueBehindObserverInitialisation() = runBlocking {
        val fixture = Fixture()
        lateinit var request: PlaybackMeterAdmission<Any>
        request = fixture.request(onAcquire = { request.cancel() })
        val receive = async(start = CoroutineStart.UNDISPATCHED) { request.receive { error("Cancelled owner was requalified.") } }
        fixture.runNext()
        assertNull(receive.await())
        assertFalse(request.retired())
        fixture.runNext()
        assertEquals(listOf("acquire"), fixture.events)
        assertTrue(request.retired())
    }

    @Test fun coroutineCancellationInUnknownWaitInvalidatesOnlyThatRequest() = runBlocking {
        val fixture = Fixture()
        val obsolete = fixture.request()
        val receive = async(start = CoroutineStart.UNDISPATCHED) { obsolete.receive { true } }
        fixture.runNext()
        fixture.runNext()
        receive.cancel()
        fixture.type = C.NETWORK_TYPE_WIFI
        fixture.notify(fixture.type)
        assertEquals(0, fixture.events.count { it == "build" })
        receive.join()
        assertTrue(obsolete.retired())
        fixture.type = C.NETWORK_TYPE_UNKNOWN
        val current = fixture.request()
        val next = async(start = CoroutineStart.UNDISPATCHED) { current.receive { true } }
        fixture.runNext()
        fixture.runNext()
        fixture.type = C.NETWORK_TYPE_WIFI
        fixture.notify(fixture.type)
        assertSame(fixture.candidate, next.await())
        assertEquals(1, fixture.events.count { it == "build" })
        assertTrue(current.retired())
    }

    @Test fun submissionRejectionAndNativeExceptionRetireTheRequest() = runBlocking {
        val fixture = Fixture(C.NETWORK_TYPE_WIFI)
        val rejected = fixture.request()
        val receive = async(start = CoroutineStart.UNDISPATCHED) { failure(rejected) }
        fixture.reject = true
        fixture.runNext()
        assertEquals(PlaybackMeterFailure.REJECTED, receive.await())
        assertTrue(rejected.retired())

        fixture.reject = false
        val failed = fixture.request { throw IllegalStateException("Fixture construction failed.") }
        val result = async(start = CoroutineStart.UNDISPATCHED) { failure(failed) }
        fixture.runNext()
        fixture.runNext()
        assertEquals(PlaybackMeterFailure.FAILED, result.await())
        assertTrue(failed.retired())
    }

    private suspend fun failure(request: PlaybackMeterAdmission<Any>): PlaybackMeterFailure = try {
        request.receive { true }
        error("Expected Meter admission to fail.")
    } catch (failure: PlaybackMeterAdmissionException) {
        failure.reason
    }

    private class Fixture(var type: Int = C.NETWORK_TYPE_UNKNOWN) {
        var now = 0L
        var reject = false
        val candidate = Any()
        val events = mutableListOf<String>()
        val listeners = mutableListOf<NetworkTypeObserver.Listener>()
        private val queue = ArrayDeque<Runnable>()
        private val executor = Executor {
            if (reject) throw RejectedExecutionException("Fixture Executor refused work.")
            queue.addLast(it)
        }

        fun runNext() = queue.removeFirst().run()
        fun notify(type: Int) = listeners.toList().forEach { it.onNetworkTypeChanged(type) }

        fun request(deadline: Long = 2_000, onAcquire: () -> Unit = {}, build: () -> Any = { candidate }) =
            PlaybackMeterAdmission(executor, { now }, deadline, acquire = {
                events += "acquire"
                onAcquire()
                PlaybackMeterObserver({
                    events += "check"
                    type != C.NETWORK_TYPE_UNKNOWN
                }) {
                    events += "register"
                    listeners += it
                }
            }) {
                events += "build"
                build()
            }
    }
}
