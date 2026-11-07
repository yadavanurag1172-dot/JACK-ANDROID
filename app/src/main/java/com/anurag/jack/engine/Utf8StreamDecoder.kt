package com.anurag.jack.engine

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/** Carries incomplete UTF-8 bytes across native token pieces; never decodes pieces independently. */
class Utf8StreamDecoder {
    private val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pending = byteArrayOf()
    fun append(bytes: ByteArray): String = decode(bytes, false)
    fun finish(): String = decode(byteArrayOf(), true)
    // LIMIT/Stop can cut through a multibyte token piece. Discard that unfinished
    // character rather than inventing a replacement; an EOG response is fully flushed.
    fun finishResponse(reason: String): String = if (reason == "EOG") finish() else ""
    private fun decode(bytes: ByteArray, end: Boolean): String {
        val input = ByteBuffer.wrap(pending + bytes)
        val output = CharBuffer.allocate(input.remaining() + 4)
        decoder.decode(input, output, end).throwExceptionIfError()
        pending = ByteArray(input.remaining()).also { input.get(it) }
        if (end) decoder.flush(output).throwExceptionIfError()
        output.flip()
        return output.toString()
    }
    private fun java.nio.charset.CoderResult.throwExceptionIfError() { if (isError) throwException() }
}
