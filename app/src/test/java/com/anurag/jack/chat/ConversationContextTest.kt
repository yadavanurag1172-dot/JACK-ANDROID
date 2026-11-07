package com.anurag.jack.chat

import org.junit.Assert.*
import org.junit.Test

class ConversationContextTest {
    private fun stats(trimmed: Int = 0, reason: String = "EOG") = GenerationStats(120, 12, 100, 20, trimmed, "embedded", reason)
    @Test fun exactFourTurnsPreserveSystemAndAllActualMessages() {
        val conversation = Conversation()
        val users = listOf("Hi Jack.", "Mera naam Anurag hai.", "Mera naam kya hai?", "Tumhara naam kya hai?")
        val replies = listOf("Hi! Main JACK hoon.", "Theek hai, Anurag.", "Aapka naam Anurag hai.", "Mera naam JACK hai.")
        val prior = mutableListOf<PromptMessage>()
        users.forEachIndexed { index, user ->
            val prompt = conversation.begin(user)
            assertEquals("system", prompt.first().role)
            assertEquals(JACK_SYSTEM, prompt.first().text)
            assertEquals(prior + PromptMessage("user", user), prompt.drop(1).filterNot { it.role == "system" })
            assertEquals(2 + index * 2, prompt.size)
            conversation.chunk(replies[index]); conversation.complete(stats())
            prior += PromptMessage("user", user); prior += PromptMessage("assistant", replies[index])
        }
    }
    @Test fun assistantCannotSupplyOrOverwriteTheUserNameFact() {
        val c = Conversation()
        c.begin("Mera naam Anurag hai."); c.chunk("Your name is WrongName."); c.complete(stats())
        val prompt = c.begin("Mera naam kya hai?")
        assertEquals(listOf(JACK_SYSTEM), prompt.filter { it.role == "system" }.map { it.text })
        assertEquals(PromptMessage("user", "Mera naam Anurag hai."), prompt[1])
        assertTrue(JACK_SYSTEM.contains("not assistant guesses"))
        assertEquals("Your name is WrongName.", prompt[2].text) // faithful history, not silently rewritten
    }
    @Test fun identityFocusAndUserFocusStaySeparate() {
        val c = Conversation()
        c.begin("My name is Priya."); c.chunk("Hello Priya."); c.complete(stats())
        val identity = c.begin("Tumhara naam kya hai?")
        assertEquals(JACK_SYSTEM, identity.first().text)
        assertEquals("My name is Priya.", identity[1].text)
        c.chunk("Mera naam JACK hai."); c.complete(stats())
        val recall = c.begin("What is my name?")
        assertEquals("What is my name?", recall.last().text)
        assertEquals("My name is Priya.", recall[1].text)
    }
    @Test fun failedOversizedTurnDoesNotErasePreviousSuccessfulTurn() {
        val c = Conversation()
        c.begin("Mera naam Anurag hai."); c.chunk("Theek hai."); c.complete(stats())
        c.begin("bad request"); c.fail("CONTEXT_OVERFLOW", "Too large", stats(trimmed = 1))
        val retry = c.begin("Mera naam kya hai?")
        assertEquals("Mera naam Anurag hai.", retry[1].text)
        assertEquals("Theek hai.", retry[2].text)
        assertFalse(retry.any { it.text == "bad request" })
    }
    @Test fun languageSwitchKeepsSameBaseSystemAndRoleOrder() {
        val c = Conversation()
        c.begin("Hello"); c.chunk("Hello!"); c.complete(stats())
        val prompt = c.begin("Mujhe apna naam batao.")
        assertEquals(JACK_SYSTEM, prompt.first().text.substringBefore("\n\nConversation grounding:"))
        assertEquals(listOf("system", "user", "assistant", "user"), prompt.map { it.role })
        assertEquals("Hello!", prompt[2].text)
    }
    @Test fun questionIsNotMistakenForANameDeclaration() {
        val prompt = Conversation().begin("Mera naam kya hai?")
        assertEquals(listOf(PromptMessage("system", JACK_SYSTEM), PromptMessage("user", "Mera naam kya hai?")), prompt)
        assertTrue(JACK_SYSTEM.contains("say it is unknown"))
    }
    @Test fun englishNameInsideARequestIsGroundedFromTheUserMessage() {
        val c = Conversation()
        c.begin("Remember: my name is Ravi. Acknowledge briefly."); c.chunk("Hello Ravi."); c.complete(stats())
        val prompt = c.begin("What is my name?")
        assertEquals("Remember: my name is Ravi. Acknowledge briefly.", prompt[1].text)
        assertFalse(prompt.filter { it.role == "system" }.any { it.text.contains("Ravi") })
    }
    @Test fun trimmingCommitsAgainstExactSubmittedSnapshotAndPreservesSystem() {
        val c = Conversation()
        repeat(3) { n -> c.begin("question$n"); c.chunk("answer$n"); c.complete(stats()) }
        c.begin("current"); c.chunk("answer"); c.complete(stats(trimmed = 2))
        val next = c.begin("next")
        assertEquals(JACK_SYSTEM, next.first().text.substringBefore("\n\nConversation grounding:"))
        assertEquals(listOf("question2", "answer2", "current", "answer", "next"), next.drop(1).map { it.text })
    }
    @Test fun stableMessageIdsSurviveStreamingAndDisplayHistoryEviction() {
        val c = Conversation()
        c.begin("first")
        val pendingId = c.state.value.messages.last().id
        c.chunk("part"); c.chunk(" two"); c.complete(stats())
        assertEquals(pendingId, c.state.value.messages.last().id)
        repeat(19) { n -> c.begin("q$n"); c.chunk("a$n"); c.complete(stats()) }
        val retained = c.state.value.messages.drop(2).map { it.id }
        c.begin("next")
        assertEquals(retained, c.state.value.messages.dropLast(2).map { it.id })
    }
}
