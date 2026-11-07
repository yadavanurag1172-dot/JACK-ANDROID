package com.anurag.jack.engine

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelLoadCoordinatorTest {
    @get:Rule val folder = TemporaryFolder()
    private fun file() = folder.newFile("model.gguf").apply { writeText("fake engine fixture") }
    private class Fake : ModelEngine {
        var loadFailure: Exception? = null
        var status = NativeLoadingState.OFFLINE
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val freed = CountDownLatch(1)
        val active = AtomicBoolean(false)
        var block = false
        var loads = 0
        var reportedState: NativeLoadingState? = null
        val threads = mutableSetOf<Thread>()
        override fun load(file: File, cancelled: () -> Boolean, progress: (Float) -> Unit) {
            threads += Thread.currentThread()
            active.set(true)
            loads++
            status = NativeLoadingState.LOADING
            entered.countDown()
            try {
                progress(.5f)
                if (block) check(release.await(5, TimeUnit.SECONDS))
                loadFailure?.let { throw it }
                if (cancelled()) throw ModelLoadException("CANCELLED", "Cancelled")
                status = NativeLoadingState.READY
            } finally { active.set(false) }
        }
        override fun unload() {
            threads += Thread.currentThread()
            check(!active.get()) { "Freed an active session" }
            status = NativeLoadingState.OFFLINE
            freed.countDown()
        }
        override fun query() = reportedState ?: status
    }
    private suspend fun ModelLoadCoordinator.offline() = withTimeout(5000) { state.first { it == ModelLoadState.Offline } }

    @Test fun readyRequiresSuccessfulLoadAndNativeReady() = runBlocking<Unit> {
        val engine = Fake(); val file = file()
        val coordinator = ModelLoadCoordinator(engine, { file }, {})
        try {
            assertEquals(ModelLoadState.Ready(file.name), coordinator.loadAndAwait())
            assertEquals(1, engine.loads)
            coordinator.unload(); coordinator.offline()
            assertEquals(1, engine.threads.size)
        } finally { coordinator.close() }
    }
    @Test fun nativeNotReadyNeverPublishesReady() = runBlocking<Unit> {
        val engine = Fake().apply { reportedState = NativeLoadingState.OFFLINE }; val file = file()
        val coordinator = ModelLoadCoordinator(engine, { file }, {})
        try {
            assertEquals("NATIVE_STATE", (coordinator.loadAndAwait() as ModelLoadState.Error).code)
            assertEquals(NativeLoadingState.OFFLINE, engine.status)
        } finally { coordinator.close() }
    }
    @Test fun noSelectionReturnsStructuredErrorWithoutNativeLoad() = runBlocking<Unit> {
        val engine = Fake(); val coordinator = ModelLoadCoordinator(engine, { null }, {})
        try {
            assertEquals("NO_SELECTION", (coordinator.loadAndAwait() as ModelLoadState.Error).code)
            assertEquals(0, engine.loads)
        } finally { coordinator.close() }
    }
    @Test fun deletedSelectionNeverReachesNativeLoad() = runBlocking<Unit> {
        val engine = Fake(); val file = file().apply { delete() }
        val coordinator = ModelLoadCoordinator(engine, { file }, {})
        try { assertEquals("FILE_ACCESS", (coordinator.loadAndAwait() as ModelLoadState.Error).code); assertEquals(0, engine.loads) }
        finally { coordinator.close() }
    }
    @Test fun validationFailureNeverLoads() = runBlocking<Unit> {
        val engine = Fake(); val file = file()
        val coordinator = ModelLoadCoordinator(engine, { file }, { throw ModelLoadException("VALIDATION", "Invalid") })
        try { assertEquals("VALIDATION", (coordinator.loadAndAwait() as ModelLoadState.Error).code); assertEquals(0, engine.loads) }
        finally { coordinator.close() }
    }
    @Test fun nativeFailureCleansUpAndCanRetry() = runBlocking<Unit> {
        val engine = Fake(); val file = file()
        engine.loadFailure = ModelLoadException("CONTEXT_CREATE", "Allocation failed")
        val coordinator = ModelLoadCoordinator(engine, { file }, {})
        try {
            assertEquals("CONTEXT_CREATE", (coordinator.loadAndAwait() as ModelLoadState.Error).code)
            assertEquals(NativeLoadingState.OFFLINE, engine.status)
            engine.loadFailure = null
            assertTrue(coordinator.loadAndAwait() is ModelLoadState.Ready)
        } finally { coordinator.close() }
    }
    @Test fun cancellingCoroutineDoesNotFreeActiveNativeCall() = runBlocking<Unit> {
        val engine = Fake().apply { block = true }; val file = file()
        val coordinator = ModelLoadCoordinator(engine, { file }, {})
        try {
            val waiting = launch(Dispatchers.Default) { coordinator.loadAndAwait() }
            assertTrue(engine.entered.await(5, TimeUnit.SECONDS))
            waiting.cancelAndJoin()
            assertTrue(engine.active.get())
            assertEquals(1L, engine.freed.count)
            engine.release.countDown()
            coordinator.offline()
            assertEquals(0L, engine.freed.count)
            assertEquals(1, engine.threads.size)
        } finally { engine.release.countDown(); coordinator.close() }
    }
    @Test fun lifecycleCloseQueuesCleanupAfterNativeReturns() = runBlocking<Unit> {
        val engine = Fake().apply { block = true }; val file = file()
        val coordinator = ModelLoadCoordinator(engine, { file }, {})
        coordinator.load()
        assertTrue(engine.entered.await(5, TimeUnit.SECONDS))
        coordinator.close()
        assertTrue(engine.active.get())
        assertEquals(1L, engine.freed.count)
        engine.release.countDown()
        assertTrue(engine.freed.await(5, TimeUnit.SECONDS))
        coordinator.offline()
    }
    @Test fun duplicateLoadDoesNotStartSecondNativeOperation() = runBlocking<Unit> {
        val engine = Fake().apply { block = true }; val file = file()
        val coordinator = ModelLoadCoordinator(engine, { file }, {})
        try {
            coordinator.load(); assertTrue(engine.entered.await(5, TimeUnit.SECONDS)); coordinator.load()
            coordinator.cancel(); engine.release.countDown(); coordinator.offline()
            assertEquals(1, engine.loads)
        } finally { engine.release.countDown(); coordinator.close() }
    }
    @Test fun selectionChangeDuringValidationIsRejected() = runBlocking<Unit> {
        val engine = Fake(); val file = file(); var selected: File? = file
        val coordinator = ModelLoadCoordinator(engine, { selected }, { selected = null })
        try { assertEquals("SELECTION_CHANGED", (coordinator.loadAndAwait() as ModelLoadState.Error).code); assertEquals(0, engine.loads) }
        finally { coordinator.close() }
    }
}


