package com.anurag.jack.engine

import org.junit.Assert.*
import org.junit.Test

class Utf8StreamDecoderTest {
    @Test fun splitEmojiAndHinglishSurviveEveryByteBoundary() {
        val text = "Main JACK hoon \uD83D\uDE42 \u2014 \u0928\u092e\u0938\u094d\u0924\u0947"
        val bytes = text.toByteArray(Charsets.UTF_8)
        for (i in 0..bytes.size) {
            val decoder = Utf8StreamDecoder()
            assertEquals(text, decoder.append(bytes.copyOfRange(0, i)) + decoder.append(bytes.copyOfRange(i, bytes.size)) + decoder.finish())
        }
    }
    @Test fun incompleteCharacterIsNotDisplayedEarly() {
        val decoder = Utf8StreamDecoder(); val bytes = "\uD83D\uDE42".toByteArray()
        assertEquals("", decoder.append(bytes.copyOfRange(0, 2)))
        assertEquals("\uD83D\uDE42", decoder.append(bytes.copyOfRange(2, 4)))
        assertEquals("", decoder.finish())
    }
    @Test fun invalidFinalBytesAreReplacedRatherThanCorruptingUtf16() {
        val decoder = Utf8StreamDecoder()
        assertEquals("", decoder.append(byteArrayOf(0xF0.toByte())))
        assertEquals("\uFFFD", decoder.finish())
    }
    @Test fun limitedOrStoppedUtf8FragmentsDoNotInventReplacementCharacters() {
        for (reason in listOf("LIMIT", "STOPPED")) {
            val d = Utf8StreamDecoder()
            assertEquals("Visible ", d.append("Visible ".toByteArray() + byteArrayOf(0xF0.toByte(), 0x9F.toByte())))
            assertEquals("", d.finishResponse(reason))
        }
    }
    @Test fun completeEmojiAndNewlinesSurviveResponseFinalization() {
        val d = Utf8StreamDecoder()
        val text = "one\ntwo\nthree 🙂"
        assertEquals(text, d.append(text.toByteArray()) + d.finishResponse("EOG"))
    }
}

