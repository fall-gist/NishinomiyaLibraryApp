package com.fallgist.nishinomiyalibrary.data.sync

import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ManualSyncNetworkHoldTest {

    private class FakeRegistrar(
        private val supported: Boolean = true,
        private val throwOnRegister: Exception? = null,
    ) : ManualSyncHoldRegistrar {
        var registerCount = 0
            private set

        override fun isSupported() = supported

        override fun register() {
            registerCount++
            throwOnRegister?.let { throw it }
        }
    }

    @Test
    fun during_isRunningOnlyWhileBlockRuns_andReturnsResult() = runTest {
        val registrar = FakeRegistrar()
        val hold = ManualSyncNetworkHold(registrar)
        assertFalse(hold.running.value)

        var duringBlock = false
        val result = hold.during {
            duringBlock = hold.running.value
            42
        }

        assertEquals(42, result)
        assertTrue(duringBlock)
        assertFalse(hold.running.value)
        assertEquals(1, registrar.registerCount)
    }

    @Test
    fun during_exception_resetsAndPropagates() = runTest {
        val hold = ManualSyncNetworkHold(FakeRegistrar())
        val error = IllegalStateException("boom")

        val thrown = assertThrows(IllegalStateException::class.java) {
            kotlinx.coroutines.runBlocking { hold.during<Unit> { throw error } }
        }

        assertEquals(error, thrown)
        assertFalse(hold.running.value)
    }

    @Test
    fun during_cancellation_resetsRunning() = runTest {
        val hold = ManualSyncNetworkHold(FakeRegistrar())
        val gate = CompletableDeferred<Unit>()
        val job = launch { hold.during { gate.await() } }
        runCurrent()
        assertTrue(hold.running.value)

        job.cancel()
        advanceUntilIdle()

        assertTrue(job.isCancelled)
        assertFalse(hold.running.value)
    }

    @Test
    fun during_registrationFailure_stillRunsBlock() = runTest {
        val hold = ManualSyncNetworkHold(FakeRegistrar(throwOnRegister = IllegalStateException("x")))

        assertEquals("ok", hold.during { "ok" })
        assertFalse(hold.running.value)
    }

    @Test
    fun during_registrationCancellation_isRethrownAndResets() = runTest {
        val hold = ManualSyncNetworkHold(FakeRegistrar(throwOnRegister = CancellationException("c")))
        var ran = false

        assertThrows(CancellationException::class.java) {
            kotlinx.coroutines.runBlocking { hold.during { ran = true } }
        }

        assertFalse(ran)
        assertFalse(hold.running.value)
    }

    @Test
    fun during_unsupportedDevice_doesNotRegister() = runTest {
        val registrar = FakeRegistrar(supported = false)
        val hold = ManualSyncNetworkHold(registrar)

        hold.during { }

        assertEquals(0, registrar.registerCount)
    }

    @Test
    fun isManualSyncHoldSupported_boundaryAtApi31() {
        assertFalse(isManualSyncHoldSupported(30))
        assertTrue(isManualSyncHoldSupported(31))
        assertTrue(isManualSyncHoldSupported(36))
    }

    @Test
    fun workRequest_isExpeditedAndRequiresNetwork() {
        val spec = createManualSyncHoldWorkRequest().workSpec

        assertTrue(spec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, spec.outOfQuotaPolicy)
        assertEquals(NetworkType.CONNECTED, spec.constraints.requiredNetworkType)
        assertEquals(ManualSyncHoldWorker::class.java.name, spec.workerClassName)
    }

    @Test
    fun awaitManualSyncFinished_waitsWhileTrue_finishesWhenFalse() = runTest {
        val running = MutableStateFlow(true)
        var finished = false
        launch {
            awaitManualSyncFinished(running)
            finished = true
        }
        runCurrent()
        assertFalse(finished)

        running.value = false
        runCurrent()
        assertTrue(finished)
    }

    @Test
    fun awaitManualSyncFinished_initiallyFalse_returnsImmediately() = runTest {
        awaitManualSyncFinished(MutableStateFlow(false))
    }
}
