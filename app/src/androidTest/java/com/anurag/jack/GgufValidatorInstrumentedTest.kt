package com.anurag.jack

import androidx.test.platform.app.InstrumentationRegistry
import com.anurag.jack.model.GgufValidator
import com.anurag.jack.model.GgufValidator.Code
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Tiny synthetic structure fixtures; no downloaded/bundled model or tokenizer. */
class GgufValidatorInstrumentedTest {
    private class Bytes {
        val out = ByteArrayOutputStream()
        fun num(value: Long, width: Int = 4) { repeat(width) { out.write((value ushr (it * 8)).toInt() and 255) } }
        fun text(value: String) { val bytes = value.toByteArray(); num(bytes.size.toLong(), 8); out.write(bytes) }
        fun data() = out.toByteArray()
    }
    private fun fixture(
        magic: Long = 0x46554747,
        version: Long = 3,
        architecture: String = "qwen2",
        architectureType: Long = 8,
        tensors: Long = 1,
        extra: (Bytes.() -> Unit)? = null,
        dimension: Long = 4,
        offset: Long = 0
    ): ByteArray = Bytes().apply {
        num(magic); num(version); num(tensors, 8); num(if (extra == null) 1 else 2, 8)
        text("general.architecture"); num(architectureType)
        if (architectureType == 8L) text(architecture) else num(0)
        extra?.invoke(this)
        if (tensors == 1L) {
            text("test.weight"); num(1); num(dimension, 8); num(0); num(offset, 8)
        }
        while (out.size() % 32 != 0) out.write(0)
        if (tensors == 1L) repeat(16) { out.write(0) }
    }.data()

    private fun check(bytes: ByteArray, expected: Code) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.noBackupFilesDir, "models").apply { mkdirs() }
        val file = File.createTempFile("validator-test-", ".gguf", dir)
        try {
            file.writeBytes(bytes)
            val result = GgufValidator.validate(context, file)
            assertEquals(result.detail, expected, result.code)
            assertEquals(expected == Code.VALID, result.isValid)
        } finally { assertTrue(file.delete()) }
    }
    @Test fun validV3Structure() = check(fixture(), Code.VALID)
    @Test fun validV2Structure() = check(fixture(version = 2), Code.VALID)
    @Test fun invalidMagic() = check(fixture(magic = 0), Code.HEADER)
    @Test fun unsupportedVersion() = check(fixture(version = 99), Code.VERSION)
    @Test fun truncatedHeader() = check(byteArrayOf(0x47, 0x47), Code.TRUNCATED)
    @Test fun truncatedTensorData() = check(fixture().dropLast(1).toByteArray(), Code.TRUNCATED)
    @Test fun unsupportedArchitecture() = check(fixture(architecture = "unknown"), Code.ARCHITECTURE)
    @Test fun wrongArchitectureType() = check(fixture(architectureType = 4), Code.METADATA)
    @Test fun vocabularyOnly() = check(fixture(tensors = 0), Code.VOCABULARY_ONLY)
    @Test fun splitFile() = check(fixture(extra = { text("split.count"); num(2); num(2, 2) }), Code.SPLIT)
    @Test fun wrongAlignmentType() = check(fixture(extra = { text("general.alignment"); num(8); text("32") }), Code.METADATA)
    @Test fun invalidAlignment() = check(fixture(extra = { text("general.alignment"); num(4); num(3) }), Code.METADATA)
    @Test fun duplicateMetadata() = check(fixture(extra = { text("general.architecture"); num(8); text("qwen2") }), Code.METADATA)
    @Test fun nestedArray() = check(fixture(extra = { text("invalid"); num(9); num(9); num(1, 8) }), Code.METADATA)
    @Test fun hugeArrayRejectedBeforeAllocation() = check(fixture(extra = { text("huge"); num(9); num(8); num(Long.MAX_VALUE, 8) }), Code.LIMIT)
    @Test fun hugeStringRejectedBeforeAllocation() = check(fixture(extra = { text("huge"); num(8); num(Long.MAX_VALUE, 8) }), Code.LIMIT)
    @Test fun tensorCountLimit() = check(fixture(tensors = 8193), Code.LIMIT)
    @Test fun tensorRangeOverflow() = check(fixture(offset = Long.MAX_VALUE), Code.TENSOR)
    @Test fun tensorShapeOverflow() = check(fixture(dimension = Long.MAX_VALUE), Code.TENSOR)
    @Test fun embeddedNulArchitecture() = check(fixture(architecture = "qwen2\u0000junk"), Code.METADATA)
    @Test fun rejectsFilesOutsidePrivateModels() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("validator-", ".gguf", context.cacheDir)
        try {
            file.writeBytes(fixture())
            assertEquals(Code.PRIVATE_FILE_REQUIRED, GgufValidator.validate(context, file).code)
        } finally { file.delete() }
    }
}
