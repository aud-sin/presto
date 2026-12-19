package io.github.aud_sin.presto.tv.playback.setup

import io.github.aud_sin.presto.tv.network.DefaultDnsOwner
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

internal enum class SetupWorkKind { OPENING, PREVIEW_READ, MATERIAL, CONFIGURE_MEDIA, RECONFIRMATION }
internal class SetupResourceOwner
internal enum class AssessmentExit { NOT_STARTED, RUNNING, EXITED }
internal enum class AssessmentRelease { NONE, PENDING, RELEASED, FAILED, NOT_CONFIRMABLE }

internal data class SetupWorkActivity(
    val operation: DefaultDnsOwner,
    val kind: SetupWorkKind,
    val cancellationRequested: Boolean,
    val assessmentCancellationRequested: Boolean,
    val assessmentExit: AssessmentExit,
    val assessmentRelease: AssessmentRelease,
    val failed: Boolean,
)

/** Correlates the existing Feature job, its structured assessment and independently owned DNS. */
internal class SetupWork(owner: Any, val kind: SetupWorkKind) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SetupWork>

    val operation = DefaultDnsOwner(owner)
    @Volatile var assessmentJob: Job? = null
    @Volatile var assessmentExit = AssessmentExit.NOT_STARTED
    val cleanup = AssessmentCleanup()

    fun activity(job: Job, failed: Boolean = false) =
        SetupWorkActivity(operation, kind, job.isCancelled, assessmentJob?.isCancelled == true,
            assessmentExit, cleanup.state, failed)
}

internal class AssessmentCleanup {
    @Volatile var state = AssessmentRelease.NONE
        private set

    fun pending() {
        state = AssessmentRelease.PENDING
    }

    fun notConfirmable() {
        state = AssessmentRelease.NOT_CONFIRMABLE
    }

    fun release(confirmable: Boolean = true, action: () -> Unit) {
        state = AssessmentRelease.NOT_CONFIRMABLE
        try {
            action()
            if (confirmable) state = AssessmentRelease.RELEASED
        } catch (failure: RuntimeException) {
            state = AssessmentRelease.FAILED
            throw failure
        }
    }
}

internal data class SetupJobsCessation(
    val outstanding: List<SetupWorkActivity>,
    val unconfirmed: SetupWorkActivity?,
)

/** Retains retiring jobs after their business identities have been revoked. */
internal class SetupJobs {
    private val lock = Any()
    private val outstanding = mutableMapOf<SetupWork, Job>()
    private var unconfirmed: SetupWorkActivity? = null

    fun <T : Job> track(work: SetupWork, job: T): T {
        synchronized(lock) { outstanding[work] = job }
        job.invokeOnCompletion { failure ->
            synchronized(lock) {
                val evidence = work.activity(job, failed = failure != null && failure !is CancellationException)
                if (unconfirmed == null && (evidence.assessmentRelease in unconfirmedRelease || evidence.failed)) {
                    unconfirmed = evidence
                }
                outstanding.remove(work)
            }
        }
        return job
    }

    fun cessation(): SetupJobsCessation = synchronized(lock) {
        SetupJobsCessation(outstanding.map { (work, job) -> work.activity(job) }, unconfirmed)
    }

    fun cancel(group: Any): List<Job> = synchronized(lock) {
        outstanding.filterKeys { it.operation.group === group }.values.toList()
    }.onEach { it.cancel() }

    fun outstandingJobs(): List<Job> = synchronized(lock) { outstanding.values.toList() }

    private companion object {
        val unconfirmedRelease = setOf(AssessmentRelease.PENDING, AssessmentRelease.FAILED,
            AssessmentRelease.NOT_CONFIRMABLE)
    }
}
