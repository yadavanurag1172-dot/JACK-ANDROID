package com.anurag.jack

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso
import com.anurag.jack.chat.*
import com.anurag.jack.engine.ModelLoadState
import com.anurag.jack.ui.JackScreen
import com.anurag.jack.ui.theme.JACKTheme
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Layout-only synthetic messages; actual generation is tested separately on the imported model. */
class ChatScrollingInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var chat by mutableStateOf(ConversationState())
    private val imePixels = AtomicInteger()
    private val viewHeight = AtomicInteger()
    @Test fun emptyLimitedOutputIsSystemStatusAndNeverLooksLikeOngoingGeneration() {
        render(listOf(ChatMessage("A request", true, MessageStatus.USER),
            ChatMessage("", false, MessageStatus.INCOMPLETE)))
        compose.onNodeWithText("SYSTEM · INCOMPLETE / OUTPUT LIMIT").assertIsDisplayed()
        compose.onNodeWithText("Output limit reached before readable text was generated.").assertIsDisplayed()
        compose.onNodeWithText("Generating…").assertDoesNotExist()
    }
    @Test fun outputLimitedResponseIsExplicitlyLabelledIncomplete() {
        render(listOf(ChatMessage("Continue the answer", true, MessageStatus.USER),
            ChatMessage("Partial generated text", false, MessageStatus.INCOMPLETE)))
        compose.onNodeWithText("JACK · INCOMPLETE / OUTPUT LIMIT").assertIsDisplayed()
        compose.onNodeWithText("Partial generated text").assertIsDisplayed()
        compose.onNodeWithText("JACK · ON DEVICE").assertDoesNotExist()
    }
    private fun render(messages: List<ChatMessage>, generating: Boolean = false) {
        compose.activityRule.scenario.onActivity {
            it.enableEdgeToEdge()
            it.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        chat = ConversationState(messages, generating)
        compose.setContent {
            val ime = WindowInsets.ime.getBottom(LocalDensity.current)
            val view = LocalView.current
            SideEffect { imePixels.set(ime); viewHeight.set(view.height) }
            JACKTheme {
                JackScreen(chat = chat,
                    modelState = if (chat.generating) ModelLoadState.Generating("UI fixture") else ModelLoadState.Ready("UI fixture"),
                    onSend = { text ->
                        chat = ConversationState(chat.messages + ChatMessage(text, true, MessageStatus.USER) +
                            ChatMessage("UI test acknowledgement", false, MessageStatus.COMPLETE))
                        true
                    }, onStop = { chat = chat.copy(generating = false) })
            }
        }
    }
    private fun longMessages() = listOf(ChatMessage("Explain a long answer", true, MessageStatus.USER),
        ChatMessage("BEGIN LONG ANSWER\n" + (1..100).joinToString("\n") { "Line $it: every part remains accessible." } +
            "\nEND LONG ANSWER", false, MessageStatus.COMPLETE))
    private fun position(): Float = compose.onNodeWithTag("conversation-list").fetchSemanticsNode()
        .config[SemanticsProperties.VerticalScrollAxisRange].value()

    @Test fun longResponseHasAccessibleStartAndEndAndComposerNeverScrolls() {
        val messages = longMessages()
        render(messages)
        compose.onNodeWithTag("chat-end").assertIsDisplayed()
        compose.onNodeWithText(messages.last().text).assertExists()
        val composer = compose.onNodeWithTag("message-composer").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("conversation-list").performTouchInput { swipeDown() }
        compose.onNodeWithTag("latest-messages").assertIsDisplayed()
        compose.onNodeWithTag("conversation-list").performScrollToIndex(0)
        compose.onNodeWithText("Explain a long answer").assertIsDisplayed()
        compose.onNodeWithTag("chat-end").assertIsNotDisplayed()
        assertEquals(composer, compose.onNodeWithTag("message-composer").fetchSemanticsNode().boundsInRoot)
        compose.onNodeWithTag("latest-messages").performClick()
        compose.onNodeWithTag("chat-end").assertIsDisplayed()
        assertEquals(composer, compose.onNodeWithTag("message-composer").fetchSemanticsNode().boundsInRoot)
    }

    @Test fun streamedChunksAndNewMessagesDoNotPullAReaderBackDown() {
        val messages = (0..19).map { n -> ChatMessage("Message $n\n" + "Readable text. ".repeat(20), n % 2 == 0,
            if (n % 2 == 0) MessageStatus.USER else MessageStatus.STREAMING) }
        render(messages, generating = true)
        compose.onNodeWithTag("chat-end").assertIsDisplayed()
        repeat(2) { compose.onNodeWithTag("conversation-list").performTouchInput { swipeDown() } }
        compose.onNodeWithTag("latest-messages").assertIsDisplayed()
        val before = position()
        compose.runOnIdle {
            val updated = chat.messages.toMutableList()
            updated[updated.lastIndex] = updated.last().copy(text = updated.last().text + "\nNEW STREAMED CHUNK".repeat(12))
            chat = chat.copy(messages = updated)
        }
        assertTrue("Stream moved reader from $before to ${position()}", abs(position() - before) < .2f)
        compose.runOnIdle {
            chat = chat.copy(messages = chat.messages + ChatMessage("New user message", true, MessageStatus.USER) +
                ChatMessage("Another streamed reply", false, MessageStatus.STREAMING))
        }
        assertTrue("New message moved reader", abs(position() - before) < .2f)
        compose.onNodeWithTag("chat-end").assertIsNotDisplayed()
        compose.onNodeWithTag("latest-messages").performClick()
        compose.onNodeWithTag("chat-end").assertIsDisplayed()
        compose.runOnIdle {
            val updated = chat.messages.toMutableList()
            updated[updated.lastIndex] = updated.last().copy(text = updated.last().text + "\nFOLLOW THIS END".repeat(30))
            chat = chat.copy(messages = updated)
        }
        compose.onNodeWithTag("chat-end").assertIsDisplayed()
    }

    @Test fun keyboardResizesOnlyAvailableChatSpaceAndOwnSendFollowsLatest() {
        render(longMessages())
        val composerBefore = compose.onNodeWithTag("message-composer").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("message-input").performClick().performTextInput("typed draft")
        compose.waitUntil(15_000) { imePixels.get() > 0 }
        compose.onNodeWithTag("message-composer").assertIsDisplayed()
        val composer = compose.onNodeWithTag("message-composer").fetchSemanticsNode().boundsInRoot
        val list = compose.onNodeWithTag("conversation-list").fetchSemanticsNode().boundsInRoot
        assertTrue("Composer overlaps keyboard", composer.bottom <= viewHeight.get() - imePixels.get() + 3f)
        assertTrue("Chat overlaps fixed composer", list.bottom <= composer.top + 3f)
        compose.onNodeWithTag("conversation-list").performTouchInput { swipeDown() }
        compose.onNodeWithContentDescription("Send message").performClick()
        compose.onNodeWithText("typed draft").assertIsDisplayed()
        compose.onNodeWithTag("chat-end").assertIsDisplayed()
        Espresso.closeSoftKeyboard()
        compose.waitUntil(15_000) { imePixels.get() == 0 }
        compose.onNodeWithTag("message-composer").assertIsDisplayed()
        assertEquals(composerBefore.bottom, compose.onNodeWithTag("message-composer").fetchSemanticsNode().boundsInRoot.bottom, 3f)
    }
}
