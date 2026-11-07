package com.anurag.jack.chat

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PromptMessage(val role: String, val text: String)
data class GenerationStats(val promptTokens: Int, val generatedTokens: Int, val elapsedMs: Long,
    val firstTokenMs: Long?, val trimmedTurns: Int, val templateSource: String, val finishReason: String)
class GenerationFailure(val code: String, message: String, val stats: GenerationStats? = null) : Exception(message)
enum class MessageStatus { USER, STREAMING, COMPLETE, INCOMPLETE, STOPPED, ERROR }
private val messageIds = AtomicLong()
data class ChatMessage(val text: String, val fromUser: Boolean, val status: MessageStatus,
    val id: Long = messageIds.incrementAndGet())
data class ConversationState(val messages: List<ChatMessage> = emptyList(), val generating: Boolean = false,
    val error: String? = null, val stats: GenerationStats? = null)

/** Canonical complete turns, separate from display/status messages and the pending reply. */
class Conversation(private val activeModel: () -> String = { JackIdentity.PRIMARY_MODEL }) {
    private data class Turn(val user: String, val assistant: String)
    private data class Pending(val user: String, val prior: List<Turn>)
    private val mutableState = MutableStateFlow(ConversationState())
    val state = mutableState.asStateFlow()
    private var turns = emptyList<Turn>()
    private var pending: Pending? = null

    @Synchronized fun reject(detail: String) { mutableState.value = state.value.copy(error = detail) }
    @Synchronized fun begin(text: String): List<PromptMessage> {
        require(!state.value.generating && pending == null)
        val system = JackIdentity.systemPrompt(activeModel())
        var retained = turns.takeLast(12)
        while (retained.sumOf { it.user.length + it.assistant.length } > 24_000) retained = retained.drop(1)
        pending = Pending(text, retained)
        mutableState.value = ConversationState((state.value.messages + ChatMessage(text, true, MessageStatus.USER) +
            ChatMessage("", false, MessageStatus.STREAMING)).takeLast(40), true)
        // Facts stay exclusively in their source messages, never copied into a privileged
        // summary that could survive native trimming. Corrections remain verbatim/in order.
        return listOf(PromptMessage("system", system)) + retained.flatMap {
            listOf(PromptMessage("user", it.user), PromptMessage("assistant", it.assistant))
        } + PromptMessage("user", text)
    }
    @Synchronized fun chunk(text: String) {
        if (!state.value.generating || pending == null || text.isEmpty()) return
        val messages = state.value.messages.toMutableList()
        messages[messages.lastIndex] = messages.last().copy(text = messages.last().text + text)
        mutableState.value = state.value.copy(messages = messages)
    }
    @Synchronized fun complete(stats: GenerationStats) {
        val request = pending ?: return
        val text = state.value.messages.lastOrNull()?.text.orEmpty()
        if (stats.finishReason !in setOf("EOG", "LIMIT", "STOPPED")) {
            fail("FINISH_REASON", "Unknown native completion reason", stats); return
        }
        if (stats.finishReason == "EOG" && text.isBlank()) { fail("EMPTY_RESPONSE", "The model returned no text", stats); return }
        if (stats.trimmedTurns !in 0..request.prior.size) {
            fail("HISTORY_ERROR", "Native history-trim count did not match this request", stats); return
        }
        val status = when (stats.finishReason) {
            "STOPPED" -> MessageStatus.STOPPED
            "LIMIT" -> MessageStatus.INCOMPLETE
            else -> MessageStatus.COMPLETE
        }
        val messages = state.value.messages.toMutableList()
        messages[messages.lastIndex] = messages.last().copy(status = status)
        if (status == MessageStatus.COMPLETE) {
            // Commit against the exact snapshot supplied to native tokenization, not mutable
            // UI messages. Trim only whole oldest turns that native actually removed.
            turns = request.prior.drop(stats.trimmedTurns) + Turn(request.user, text)
        }
        pending = null
        mutableState.value = state.value.copy(messages = messages, generating = false, stats = stats)
    }
    @Synchronized fun fail(code: String, detail: String, stats: GenerationStats? = null) {
        val messages = state.value.messages.toMutableList()
        if (messages.lastOrNull()?.status == MessageStatus.STREAMING)
            messages[messages.lastIndex] = messages.last().copy(status = MessageStatus.ERROR)
        pending = null
        // A failed/aborted oversized request must not erase prior successful conversation.
        mutableState.value = state.value.copy(messages = messages, generating = false, error = "$code: $detail", stats = stats)
    }
    @Synchronized fun clear() {
        if (!state.value.generating) { turns = emptyList(); pending = null; mutableState.value = ConversationState() }
    }
}
