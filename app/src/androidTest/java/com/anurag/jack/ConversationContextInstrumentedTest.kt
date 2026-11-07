package com.anurag.jack

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.anurag.jack.engine.ModelLoadController
import com.anurag.jack.engine.ModelLoadState
import com.anurag.jack.model.ModelRepository
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ConversationContextInstrumentedTest {
    @Test fun exactFourTurnSequenceUsesUserContextAndJackIdentity() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val selected = ModelRepository.get(app).selectedFile()
        assertNotNull("An existing selected private model is required", selected)
        val beforeSize = selected!!.length()
        val beforeModified = selected.lastModified()
        val controller = ModelLoadController(app)
        val records = JSONArray()
        val output = File(app.filesDir, "conversation-sequence.json")
        try {
            assertTrue(withTimeout(120_000) { controller.coordinator.loadAndAwait() } is ModelLoadState.Ready)
            val questions = listOf("Hi Jack.", "Mera naam Anurag hai.", "Mera naam kya hai?", "Tumhara naam kya hai?")
            questions.forEachIndexed { index, question ->
                val response = withTimeout(120_000) { controller.coordinator.generateAndAwait(question, 96) }
                records.put(JSONObject().put("user", question).put("assistant", response.messages.lastOrNull()?.text)
                    .put("error", response.error ?: JSONObject.NULL).put("promptTokens", response.stats?.promptTokens)
                    .put("generatedTokens", response.stats?.generatedTokens).put("trimmedTurns", response.stats?.trimmedTurns)
                    .put("elapsedMs", response.stats?.elapsedMs).put("template", response.stats?.templateSource))
                output.writeText(records.toString(2))
                assertNull("Turn ${index+1}: ${response.error}", response.error)
                assertEquals(0, response.stats?.trimmedTurns)
                assertEquals("embedded", response.stats?.templateSource)
                assertEquals((index+1)*2, response.messages.size)
            }
            val recall = records.getJSONObject(2).getString("assistant")
            val identity = records.getJSONObject(3).getString("assistant")
            assertTrue("User name was not recalled: $recall", Regex("\\bAnurag\\b", RegexOption.IGNORE_CASE).containsMatchIn(recall))
            assertTrue("Assistant identity was lost: $identity", Regex("\\bJACK\\b", RegexOption.IGNORE_CASE).containsMatchIn(identity))
            assertFalse("Assistant confused itself with the user: $identity", identity.contains("Anurag", true))
            assertEquals(selected.name, ModelRepository.get(app).selectedFile()?.name)
            assertEquals(beforeSize, selected.length())
            assertEquals(beforeModified, selected.lastModified())
        } finally {
            controller.coordinator.close()
            withTimeout(30_000) { controller.state.first { it == ModelLoadState.Offline } }
        }
    }
}
