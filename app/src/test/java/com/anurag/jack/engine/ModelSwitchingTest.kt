package com.anurag.jack.engine

import com.anurag.jack.chat.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelSwitchingTest {
    @get:Rule val folder = TemporaryFolder()
    private class Fake : ModelEngine {
        var loaded: String? = null
        val events = mutableListOf<String>()
        val threads = mutableSetOf<Thread>()
        var blockUnload = false
        val unloading = CountDownLatch(1)
        val releaseUnload = CountDownLatch(1)
        val generating = CountDownLatch(1)
        override fun load(file: File, cancelled: () -> Boolean, progress: (Float) -> Unit) {
            check(loaded == null); threads += Thread.currentThread(); loaded = file.name; events += "load:${file.name}"
        }
        override fun unload() {
            threads += Thread.currentThread(); events += "unload"; loaded = null
            if (blockUnload) { unloading.countDown(); check(releaseUnload.await(5, TimeUnit.SECONDS)) }
        }
        override fun query() = if (loaded != null) NativeLoadingState.READY else NativeLoadingState.OFFLINE
        override fun generate(messages: List<PromptMessage>, maxTokens: Int, cancelled: () -> Boolean, chunk: (String) -> Unit): GenerationStats {
            generating.countDown()
            while (!cancelled()) Thread.sleep(1)
            return GenerationStats(100, 0, 10, null, 0, "embedded", "STOPPED")
        }
    }
    private suspend fun select(c: ModelLoadCoordinator, action: () -> Unit): ModelLoadState {
        val done = CompletableDeferred<ModelLoadState>()
        assertTrue(c.changeSelection(action) { done.complete(it) })
        return withTimeout(5000) { done.await() }
    }
    @Test fun switchUnloadsBeforePersistenceClearsConversationAndRequiresExplicitLoad() = runBlocking<Unit> {
        val old = folder.newFile("small.gguf").apply { writeText("small fixture") }
        val new = folder.newFile("large.gguf").apply { writeText("large fixture") }
        var selected = old
        val e = Fake(); val c = ModelLoadCoordinator(e, { selected }, {})
        try {
            assertTrue(c.loadAndAwait() is ModelLoadState.Ready)
            c.conversation.begin("Old model history"); c.conversation.chunk("Old answer")
            c.conversation.complete(GenerationStats(100, 2, 10, 1, 0, "embedded", "EOG"))
            assertEquals(ModelLoadState.Offline, select(c) {
                assertNull(e.loaded); selected = new; e.events += "select:${new.name}"
            })
            assertEquals(listOf("load:small.gguf", "unload", "select:large.gguf"), e.events)
            assertTrue(c.chat.value.messages.isEmpty())
            assertTrue(c.loadAndAwait() is ModelLoadState.Ready)
            assertEquals(new.name, e.loaded)
            assertEquals(1, e.threads.size)
            assertEquals("small fixture", old.readText()); assertEquals("large fixture", new.readText())
            select(c) { selected = old }
            assertTrue(c.loadAndAwait() is ModelLoadState.Ready)
            assertEquals(old.name, e.loaded)
        } finally { c.close() }
    }
    @Test fun switchDuringGenerationIsRejectedAndStopStillOwnsNativeLifetime() = runBlocking<Unit> {
        val f = folder.newFile(); val e = Fake(); val c = ModelLoadCoordinator(e, { f }, {})
        try {
            c.loadAndAwait()
            val response = async(Dispatchers.Default) { c.generateAndAwait("Long reply") }
            assertTrue(e.generating.await(5, TimeUnit.SECONDS))
            assertFalse(c.changeSelection({ fail("Must not select during native work") }))
            assertEquals(f.name, e.loaded)
            c.stop(); response.await()
            assertEquals(ModelLoadState.Offline, select(c) {})
            assertNull(e.loaded)
        } finally { c.close() }
    }
    @Test fun failedSelectionDoesNotReloadOrDiscardPreviouslySelectedFile() = runBlocking<Unit> {
        val f = folder.newFile().apply { writeText("preserve") }
        val e = Fake(); val c = ModelLoadCoordinator(e, { f }, {})
        try {
            c.loadAndAwait()
            val result = select(c) { throw ModelLoadException("FILE_ACCESS", "New model missing; preserve old selection") }
            assertEquals("FILE_ACCESS", (result as ModelLoadState.Error).code)
            assertNull(e.loaded)
            assertEquals("preserve", f.readText())
            assertTrue(c.loadAndAwait() is ModelLoadState.Ready)
        } finally { c.close() }
    }
    @Test fun cancelBeforeSelectionCommitNeverChangesSelectionOrFreesFromCaller() = runBlocking<Unit> {
        val f = folder.newFile(); val e = Fake(); val c = ModelLoadCoordinator(e, { f }, {})
        try {
            c.loadAndAwait(); e.blockUnload = true
            val done = CompletableDeferred<ModelLoadState>()
            assertTrue(c.changeSelection({ fail("Cancelled selection must not commit") }) { done.complete(it) })
            assertTrue(e.unloading.await(5, TimeUnit.SECONDS))
            c.cancel(); e.releaseUnload.countDown()
            assertEquals(ModelLoadState.Offline, withTimeout(5000) { done.await() })
            assertEquals(1, e.threads.size)
        } finally { e.blockUnload = false; e.releaseUnload.countDown(); c.close() }
    }
    @Test fun selectionChangedInsideLoadNeverPublishesStaleReadyAndUnloadsSession() = runBlocking<Unit> {
        val first = folder.newFile("first.gguf"); val second = folder.newFile("second.gguf")
        var selected = first
        var loaded = false
        val engine = object : ModelEngine {
            override fun load(file: File, cancelled: () -> Boolean, progress: (Float) -> Unit) { loaded = true; selected = second }
            override fun unload() { loaded = false }
            override fun query() = if (loaded) NativeLoadingState.READY else NativeLoadingState.OFFLINE
        }
        val c = ModelLoadCoordinator(engine, { selected }, {})
        try {
            assertEquals("SELECTION_CHANGED", (c.loadAndAwait() as ModelLoadState.Error).code)
            assertFalse(loaded)
            assertEquals(second, selected)
        } finally { c.close() }
    }
}
