package com.anurag.jack

import android.app.Application
import android.os.Debug
import androidx.test.platform.app.InstrumentationRegistry
import com.anurag.jack.chat.*
import com.anurag.jack.engine.*
import com.anurag.jack.model.ModelRepository
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.*
import org.junit.runners.MethodSorters

@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class LocalGenerationInstrumentedTest {
    companion object {
        private lateinit var controller: ModelLoadController
        private lateinit var metrics: File
        private lateinit var selectedName: String
        @JvmStatic @BeforeClass fun loadExistingModel() = runBlocking<Unit> {
            val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
            val selected = ModelRepository.get(app).selectedFile()
            assertNotNull("Existing selected model required; no model is downloaded/imported by tests", selected)
            selectedName = requireNotNull(selected).name
            metrics = File(app.filesDir, "milestone3-generation-metrics.jsonl").apply { writeText("") }
            controller = ModelLoadController(app)
            val result = withTimeout(120_000) { controller.coordinator.loadAndAwait() }
            assertTrue("Load failed: $result", result is ModelLoadState.Ready)
        }
        @JvmStatic @AfterClass fun unloadWithoutDeletingModel() = runBlocking<Unit> {
            if (::controller.isInitialized) {
                controller.coordinator.close()
                withTimeout(30_000) { controller.state.first { it == ModelLoadState.Offline } }
                val app = InstrumentationRegistry.getInstrumentation().targetContext
                assertEquals(selectedName, ModelRepository.get(app).selectedFile()?.name)
            }
        }
    }
    @Before fun clearConversation() = runBlocking<Unit> {
        // A timed-out coroutine has requested Stop, but native cleanup must finish first.
        withTimeout(30_000) { controller.state.first { it is ModelLoadState.Ready } }
        controller.coordinator.conversation.clear()
    }
    private suspend fun ask(label: String, text: String, limit: Int = 128): ConversationState {
        val pssBefore = Debug.getPss()
        val result = withTimeout(120_000) { controller.coordinator.generateAndAwait(text, limit) }
        record(label, text, result, pssBefore)
        return result
    }
    private fun record(label: String, prompt: String, result: ConversationState, pssBefore: Long) {
        val stats = result.stats
        val json = JSONObject().put("case", label).put("prompt", prompt.take(120))
            .put("response", result.messages.lastOrNull()?.text).put("error", result.error ?: JSONObject.NULL)
            .put("promptTokens", stats?.promptTokens).put("generatedTokens", stats?.generatedTokens)
            .put("elapsedMs", stats?.elapsedMs).put("firstTokenMs", stats?.firstTokenMs)
            .put("trimmedTurns", stats?.trimmedTurns).put("template", stats?.templateSource)
            .put("finishReason", stats?.finishReason).put("pssBeforeKb", pssBefore).put("pssAfterKb", Debug.getPss())
        metrics.appendText(json.toString() + "\n")
    }
    @Test fun a_simpleEnglish() = runBlocking<Unit> {
        val result = ask("english", "What is 2 + 2?")
        assertNull(result.error)
        assertTrue(result.messages.last().text.contains("4") || result.messages.last().text.contains("four", true))
        assertTrue(requireNotNull(result.stats).generatedTokens > 0)
        assertEquals("embedded", result.stats?.templateSource)
    }
    @Test fun b_romanHinglish() = runBlocking<Unit> {
        val result = ask("hinglish", "Apna introduction do.")
        assertNull(result.error)
        assertTrue(result.messages.last().text.isNotBlank())
        assertFalse(result.messages.last().text.contains('\uFFFD'))
        assertTrue("Expected Roman Hinglish: ${result.messages.last().text}",
            Regex("\\b(main|hoon|aap|mera|naam|madad|kaise|hain|hai)\\b", RegexOption.IGNORE_CASE)
                .containsMatchIn(result.messages.last().text))
    }
    @Test fun c_twoConsecutiveTurns() = runBlocking<Unit> {
        assertNull(ask("context-first", "Remember: my name is Ravi. Acknowledge briefly.", 48).error)
        val result = ask("context-second", "What is my name? Answer briefly.", 48)
        assertNull(result.error)
        assertTrue("Context was not recalled: ${result.messages.last().text}", result.messages.last().text.contains("Ravi", true))
        assertEquals(4, result.messages.size)
    }
    @Test fun d_stopDuringGeneration() = runBlocking<Unit> {
        val c = controller.coordinator
        val pss = Debug.getPss()
        val waiting = async(Dispatchers.Default) { c.generateAndAwait("Write a very long detailed story about a journey through space.", 256) }
        withTimeout(60_000) { c.chat.first { it.generating && it.messages.lastOrNull()?.text?.isNotEmpty() == true } }
        c.stop()
        val result = withTimeout(30_000) { waiting.await() }
        record("stop", "Long space story; stop after first text", result, pss)
        assertEquals("STOPPED", result.stats?.finishReason)
        assertEquals(MessageStatus.STOPPED, result.messages.last().status)
        assertTrue(controller.state.value is ModelLoadState.Ready)
    }
    @Test fun e_emptyAndContextOverflow() = runBlocking<Unit> {
        val c = controller.coordinator
        assertFalse(c.send("   "))
        assertTrue(c.chat.value.messages.isEmpty())
        val result = ask("context-overflow", "\uD83D\uDE42".repeat(1900), 128)
        assertTrue("Expected context error: ${result.error}", result.error?.contains("CONTEXT_OVERFLOW") == true)
        assertEquals(0, result.stats?.generatedTokens)
        assertTrue(controller.state.value is ModelLoadState.Ready)
        assertNull(ask("after-error-recovery", "Say hello briefly.", 32).error)
    }
    @Test fun f_historyIsTrimmedToActualTokenBudget() = runBlocking<Unit> {
        var dropped = 0
        repeat(3) { n ->
            val result = ask("trim-$n", "Reply only OK. " + "word ".repeat(700), 8)
            assertNull(result.error)
            val stats = requireNotNull(result.stats)
            assertTrue(stats.promptTokens + 8 <= 2048)
            dropped += stats.trimmedTurns
        }
        assertTrue("Old turns were not trimmed", dropped > 0)
    }
}

