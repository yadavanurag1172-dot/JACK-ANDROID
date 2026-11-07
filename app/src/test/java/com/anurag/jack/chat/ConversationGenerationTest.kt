package com.anurag.jack.chat

import com.anurag.jack.engine.*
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

class ConversationGenerationTest {
    @get:Rule val folder = TemporaryFolder()
    private class Fake : ModelEngine {
        var modelIdentity: String? = null
        override val activeModelName get() = modelIdentity
        var loaded = false
        var loads = 0
        var generating = false
        val stopRequested = AtomicBoolean()
        val inputs = mutableListOf<List<PromptMessage>>()
        var action: ((() -> Boolean, (String) -> Unit) -> GenerationStats)? = null
        override fun load(file: File, cancelled: () -> Boolean, progress: (Float) -> Unit) { loaded = true; loads++ }
        override fun unload() { check(!generating); loaded = false }
        override fun query() = if (loaded) NativeLoadingState.READY else NativeLoadingState.OFFLINE
        override fun stop() { stopRequested.set(true) }
        override fun generate(messages: List<PromptMessage>, maxTokens: Int, cancelled: () -> Boolean, chunk: (String) -> Unit): GenerationStats {
            stopRequested.set(false); generating = true; inputs += messages
            try { return action?.invoke(cancelled, chunk) ?: run { chunk("Hello"); stats() } }
            finally { generating = false }
        }
    }
    companion object { private fun stats(reason: String = "EOG", trimmed: Int = 0) = GenerationStats(30, 2, 20, 10, trimmed, "embedded", reason) }
    private suspend fun withEngine(block: suspend (ModelLoadCoordinator, Fake) -> Unit) {
        val file = folder.newFile().apply { writeText("fake fixture") }; val engine = Fake()
        val coordinator = ModelLoadCoordinator(engine, { file }, {})
        try { assertTrue(coordinator.loadAndAwait() is ModelLoadState.Ready); block(coordinator, engine) }
        finally { coordinator.close() }
    }
    @Test fun streamsProgressivelyAndRejectsDuplicateSend() = runBlocking<Unit> {
        withEngine { c, e ->
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            e.action = { _, chunk -> chunk("Hel"); entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); chunk("lo"); stats() }
            val pending = async(Dispatchers.Default) { c.generateAndAwait("Hi") }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertEquals("Hel", c.chat.value.messages.last().text)
                assertTrue(c.chat.value.generating); assertFalse(c.send("Duplicate"))
            } finally { release.countDown() }
            assertEquals("Hello", pending.await().messages.last().text)
            assertEquals(MessageStatus.COMPLETE, c.chat.value.messages.last().status)
            assertEquals(1, e.loads)
        }
    }
    @Test fun twoMessagesReuseModelAndIncludeSystemAndCompletedTurn() = runBlocking<Unit> {
        withEngine { c, e ->
            c.generateAndAwait("My name is Ravi")
            c.generateAndAwait("What is my name?")
            assertEquals(1, e.loads)
            assertEquals(JACK_SYSTEM, e.inputs.last().first().text)
            assertEquals(listOf("user", "assistant", "user"), e.inputs.last().filterNot { it.role == "system" }.map { it.role })
            assertEquals("My name is Ravi", e.inputs.last()[1].text)
        }
    }
    @Test fun coordinatorUsesVerifiedRuntimeModelIdentityAcrossExplicitSwitch() = runBlocking<Unit> {
        withEngine { c, e ->
            e.modelIdentity = JackIdentity.FALLBACK_MODEL
            c.generateAndAwait("Who made you?")
            assertEquals(JackIdentity.systemPrompt(JackIdentity.FALLBACK_MODEL), e.inputs.last().first().text)
            val done = CompletableDeferred<ModelLoadState>()
            assertTrue(c.changeSelection({ e.modelIdentity = JackIdentity.PRIMARY_MODEL }) { done.complete(it) })
            assertEquals(ModelLoadState.Offline, done.await())
            assertTrue(c.loadAndAwait() is ModelLoadState.Ready)
            c.generateAndAwait("And now?")
            assertEquals(JACK_SYSTEM, e.inputs.last().first().text)
            assertEquals(listOf("system", "user"), e.inputs.last().map { it.role })
            assertTrue(e.inputs.all { it.first().text.startsWith(JackIdentity.CORE) })
        }
    }
    @Test fun cancelledCoroutineSignalsNativeStopAndPreservesPartialOutput() = runBlocking<Unit> {
        withEngine { c, e ->
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            e.action = { cancelled, chunk -> chunk("Partial"); entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); assertTrue(cancelled()); stats("STOPPED") }
            val waiting = launch(Dispatchers.Default) { c.generateAndAwait("Long reply") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            waiting.cancelAndJoin()
            assertTrue(e.stopRequested.get()); assertTrue(e.generating); assertTrue(e.loaded)
            release.countDown()
            withTimeout(5000) { c.state.first { it is ModelLoadState.Ready } }
            assertEquals(MessageStatus.STOPPED, c.chat.value.messages.last().status)
            assertEquals("Partial", c.chat.value.messages.last().text)
        }
    }
    @Test fun errorsAreNotAddedToPromptHistoryAndRetryWorks() = runBlocking<Unit> {
        withEngine { c, e ->
            e.action = { _, _ -> throw GenerationFailure("CONTEXT_OVERFLOW", "Failed") }
            assertTrue(c.generateAndAwait("Bad request").error!!.contains("CONTEXT_OVERFLOW"))
            assertEquals(MessageStatus.ERROR, c.chat.value.messages.last().status)
            e.action = null; c.generateAndAwait("Retry")
            assertEquals(2, e.inputs.last().size)
            assertNull(c.chat.value.error)
        }
    }
    @Test fun fatalDecodeErrorDisablesSendUntilExplicitReload() = runBlocking<Unit> {
        withEngine { c, e ->
            e.action = { _, _ -> e.loaded = false; throw GenerationFailure("DECODE", "Context invalid") }
            assertTrue(c.generateAndAwait("Fail").error!!.contains("DECODE"))
            assertTrue(c.state.value is ModelLoadState.Error)
            assertFalse(c.send("Do not use invalid context"))
            e.action = null
            assertTrue(c.loadAndAwait() is ModelLoadState.Ready)
            assertNull(c.generateAndAwait("Retry after reload").error)
        }
    }
    @Test fun emptyResponseIsExplicitErrorNotFakeAssistantText() = runBlocking<Unit> {
        withEngine { c, e ->
            e.action = { _, _ -> stats() }
            val response = c.generateAndAwait("Hello")
            assertTrue(response.error!!.contains("EMPTY_RESPONSE"))
            assertEquals("", response.messages.last().text)
            assertEquals(MessageStatus.ERROR, response.messages.last().status)
        }
    }
    @Test fun emptyAndOverlongInputDoNotGenerate() = runBlocking<Unit> {
        withEngine { c, e ->
            assertFalse(c.send("   ")); assertTrue(c.chat.value.messages.isEmpty())
            assertFalse(c.send("x".repeat(4097))); assertTrue(e.inputs.isEmpty())
        }
    }
    @Test fun outputLimitIsVisibleButExcludedFromNextPromptAndEngineRemainsUsable() = runBlocking<Unit> {
        withEngine { c, e ->
            c.generateAndAwait("A successful question")
            e.action = { _, chunk -> chunk("Unfinished answer"); stats("LIMIT") }
            val limited = c.generateAndAwait("An unfinished question")
            assertEquals(MessageStatus.INCOMPLETE, limited.messages.last().status)
            assertTrue(c.state.value is ModelLoadState.Ready)
            e.action = null
            c.generateAndAwait("Retry")
            assertEquals(listOf("A successful question", "Hello", "Retry"), e.inputs.last().drop(1).map { it.text })
            assertEquals(1, e.loads)
        }
    }
    @Test fun displayAndHistoryStayBounded() {
        val conversation = Conversation()
        repeat(50) { n -> conversation.begin("question$n"); conversation.chunk("answer$n"); conversation.complete(stats()) }
        val prompt = conversation.begin("next")
        assertTrue(prompt.size <= 26)
        assertTrue(conversation.state.value.messages.size <= 40)
        assertFalse(prompt.any { it.text == "question0" })
    }
    @Test fun romanHinglishGetsExplicitLanguageInstructionWithoutChangingUserText() {
        val prompt = Conversation().begin("Apna introduction do.")
        assertTrue(prompt.first().text.contains("Reply in Hindi using Latin letters"))
        assertEquals("Apna introduction do.", prompt.last { it.role == "user" }.text)
    }
    @Test fun nativeTokenTrimmingRemovesOnlyOldestCompleteTurns() {
        val conversation = Conversation()
        conversation.begin("first"); conversation.chunk("one"); conversation.complete(stats())
        conversation.begin("second"); conversation.chunk("two"); conversation.complete(stats())
        conversation.begin("third"); conversation.chunk("three"); conversation.complete(stats(trimmed = 1))
        val prompt = conversation.begin("fourth")
        assertFalse(prompt.any { it.text == "first" })
        assertTrue(prompt.any { it.text == "second" })
    }
    @Test fun unloadWaitsForActiveGeneration() = runBlocking<Unit> {
        withEngine { c, e ->
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            e.action = { _, _ -> entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); stats("STOPPED") }
            c.send("Long request"); assertTrue(entered.await(5, TimeUnit.SECONDS))
            c.unload(); assertTrue(e.loaded); assertTrue(e.generating)
            release.countDown()
            withTimeout(5000) { c.state.first { it == ModelLoadState.Offline } }
            assertFalse(e.loaded)
        }
    }
}
