package com.anurag.jack

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import org.junit.Rule
import org.junit.Test
import androidx.lifecycle.ViewModelProvider
import com.anurag.jack.engine.ModelLoadController
import com.anurag.jack.engine.ModelLoadState
import com.anurag.jack.model.ModelRepository
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import org.junit.Assert.*

class JackScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun loadedModelRespondsInChatAndShowsStopWhileGenerating() {
        val loader = ViewModelProvider(compose.activity)[ModelLoadController::class.java]
        runBlocking { ModelRepository.get(compose.activity).refresh() }
        compose.onNodeWithText("Load").performClick()
        try {
            compose.waitUntil(60_000) { loader.state.value is ModelLoadState.Ready }
            compose.onNode(hasSetTextAction()).performTextInput("What is 2 + 2?")
            compose.onNodeWithContentDescription("Send message").performClick()
            compose.onNodeWithContentDescription("Stop generation").assertIsDisplayed()
            compose.onNodeWithContentDescription("Send message").assertDoesNotExist()
            compose.waitUntil(60_000) { !loader.coordinator.chat.value.generating }
            val chat = loader.coordinator.chat.value
            assertNull(chat.error)
            val response = chat.messages.last().text
            assertTrue(response.contains("4") || response.contains("four", true))
            compose.onNodeWithText(response).assertIsDisplayed()
            compose.onNodeWithText("JACK AI engine not connected yet.").assertDoesNotExist()
        } finally {
            loader.coordinator.unload()
            runBlocking { withTimeout(30_000) { loader.state.first { it == ModelLoadState.Offline } } }
        }
    }

    @Test
    fun offlineChatDoesNotPretendToGenerate() {
        compose.onNode(hasSetTextAction()).performTextInput("Hello JACK")
        compose.onNodeWithText("Load a model to start a private conversation.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send message").assertIsNotEnabled()
    }

    @Test
    fun blankMessagesAreDisabledAndVoiceShowsComingSoon() {
        compose.onNode(hasSetTextAction()).performTextInput("   ")
        compose.onNodeWithContentDescription("Send message").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Microphone: voice coming soon").performClick()
        compose.onNodeWithText("Voice coming soon").assertIsDisplayed()
    }
}

