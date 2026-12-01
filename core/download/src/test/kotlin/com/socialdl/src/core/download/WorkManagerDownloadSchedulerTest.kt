package com.socialdl.src.core.download

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.test.core.app.ApplicationProvider
import androidx.work.Operation
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * Phase 3 — the production scheduler's asynchronous contract.
 *
 * `WorkManager.enqueue()` returns immediately with an [Operation]; the WorkSpec is
 * persisted asynchronously on WorkManager's own executor. [DownloadWorkScheduler.enqueue]
 * must therefore suspend until the operation completes and propagate its failure,
 * otherwise [DownloadManager] releases the enqueue mutex (letting coalesced callers
 * receive an id for unscheduled work) and a later persistence failure bypasses the
 * QUEUED-row cleanup.
 *
 * The [Operation] is faked here so that completion is controlled by the test; a real
 * WorkManager would make the gap unobservable (its queries are serialized behind the
 * enqueue on the same executor).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WorkManagerDownloadSchedulerTest {

    private val operationFuture = FakeFuture<Operation.State.SUCCESS>()
    private lateinit var scheduler: WorkManagerDownloadScheduler

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        scheduler = WorkManagerDownloadScheduler(context)
        scheduler.submitRequest = { FakeOperation(operationFuture) }
    }

    @Test
    fun `enqueue suspends until WorkManager reports the request stored`() = runTest {
        val enqueue = async { scheduler.enqueue(JOB_ID, wifiOnly = false) }
        runCurrent()

        assertFalse(
            "enqueue must not return while WorkManager's Operation is still in flight",
            enqueue.isCompleted,
        )

        operationFuture.complete(Operation.SUCCESS)
        runCurrent()

        assertTrue("enqueue must complete once the operation succeeds", enqueue.isCompleted)
        enqueue.await()
    }

    @Test
    fun `enqueue propagates a failed WorkManager operation`() = runTest {
        val failure = IllegalStateException("could not persist the WorkRequest")
        val enqueue = async { runCatching { scheduler.enqueue(JOB_ID, wifiOnly = false) } }
        runCurrent()

        assertFalse(
            "enqueue must wait for the operation result instead of returning early",
            enqueue.isCompleted,
        )

        operationFuture.completeExceptionally(failure)
        runCurrent()

        val outcome = enqueue.await()
        assertTrue("the persistence failure must reach the caller", outcome.isFailure)
        val propagated = outcome.exceptionOrNull()
        // Identity is not preserved: kotlinx.coroutines' stack-trace recovery
        // rethrows a copy of the exception on the dispatching path.
        assertTrue(
            "expected the work manager failure, got $propagated",
            propagated is IllegalStateException,
        )
        assertEquals(failure.message, propagated?.message)
    }

    private companion object {
        const val JOB_ID = "job-under-test"
    }

    /** [Operation] whose completion is driven by the test. */
    private class FakeOperation(
        private val future: ListenableFuture<Operation.State.SUCCESS>,
    ) : Operation {
        override fun getResult(): ListenableFuture<Operation.State.SUCCESS> = future

        override fun getState(): LiveData<Operation.State> =
            error("state is not used by the scheduler")
    }

    /**
     * Minimal [ListenableFuture] with settable completion; guava's `SettableFuture`
     * is not on the app's classpath (`listenablefuture` ships the interface only).
     */
    private class FakeFuture<T> : ListenableFuture<T> {
        private val listeners = mutableListOf<Pair<Runnable, Executor>>()

        @Volatile
        private var value: T? = null

        @Volatile
        private var failure: Throwable? = null

        @Volatile
        private var done = false

        fun complete(result: T) {
            value = result
            done = true
            fireListeners()
        }

        fun completeExceptionally(error: Throwable) {
            failure = error
            done = true
            fireListeners()
        }

        override fun addListener(listener: Runnable, executor: Executor) {
            if (done) {
                executor.execute(listener)
            } else {
                listeners += listener to executor
            }
        }

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean = false

        override fun isCancelled(): Boolean = false

        override fun isDone(): Boolean = done

        override fun get(): T {
            check(done) { "future is not complete" }
            failure?.let { throw ExecutionException(it) }
            @Suppress("UNCHECKED_CAST")
            return value as T
        }

        override fun get(timeout: Long, unit: TimeUnit): T = get()

        private fun fireListeners() {
            val pending = listeners.toList()
            listeners.clear()
            pending.forEach { (listener, executor) -> executor.execute(listener) }
        }
    }
}
