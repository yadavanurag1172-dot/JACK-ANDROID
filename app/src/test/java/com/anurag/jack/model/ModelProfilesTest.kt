package com.anurag.jack.model

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelProfilesTest {
    @get:Rule val folder = TemporaryFolder()
    private val gib = 1024L * 1024 * 1024
    private fun fails(code: String, action: () -> Unit) {
        try { action(); fail("Expected $code") } catch (e: QualificationFailure) { assertEquals(code, e.code) }
    }
    @Test fun exactOfficialIdentityRequiresSizeAndPublisherHashNotFilename() {
        for (p in ModelProfiles.all) {
            assertEquals(p, ModelProfiles.identify(p.bytes, p.publisherSha256.uppercase()))
            assertNull(ModelProfiles.identify(p.bytes + 1, p.publisherSha256))
            assertNull(ModelProfiles.identify(p.bytes, "0".repeat(64)))
            assertTrue(p.bytes <= MAX_MODEL_BYTES)
        }
        assertEquals(42550880L, MAX_MODEL_BYTES - ModelProfiles.LARGE.bytes)
        val misleading = folder.newFile(ModelProfiles.LARGE.officialFilename).apply { writeText("not a model") }
        fails("UNSUPPORTED_MODEL") { ModelQualifier.qualify(misleading, { false }) }
    }
    @Test fun configurationsStayConservativeAndDistinct() {
        assertNotEquals(ModelProfiles.SMALL.id, ModelProfiles.LARGE.id)
        assertNotEquals(ModelProfiles.SMALL.publisherSha256, ModelProfiles.LARGE.publisherSha256)
        ModelProfiles.all.forEach {
            assertEquals(2048, it.config.context); assertEquals(256, it.config.batch)
            assertEquals(128, it.config.microBatch); assertEquals(2, it.config.threads)
            assertEquals(256, it.config.outputMaximum)
            assertEquals("qwen2", it.architecture); assertEquals("Q4_K_M", it.quantization)
        }
        assertEquals(24L * 1024 * 1024, ModelProfiles.SMALL.kvBytes)
        assertEquals(72L * 1024 * 1024, ModelProfiles.LARGE.kvBytes)
        assertTrue(ModelProfiles.LARGE.license.startsWith("Qwen Research"))
        assertEquals(192, ModelProfiles.SMALL.config.outputDefault)
        assertEquals(0f, ModelProfiles.SMALL.config.sampling.temperature)
        assertEquals(256, ModelProfiles.LARGE.config.outputDefault)
        assertEquals(SamplingConfig(0.6f, 40, 0.9f, 0.05f, 1.05f), ModelProfiles.LARGE.config.sampling)
    }
    @Test fun memoryIncludesWeightsKvComputeProcessAndReserve() {
        val snapshot = MemorySnapshot(6 * gib, 8 * gib, false, 256L * 1024 * 1024)
        val budget = ModelMemoryPolicy.check(ModelProfiles.LARGE, snapshot)
        assertEquals(ModelProfiles.LARGE.bytes, budget.weights)
        assertEquals(72L * 1024 * 1024, budget.kv)
        assertTrue(budget.compute > 0 && budget.process > 0 && budget.reserve >= 512L * 1024 * 1024)
        assertTrue(budget.required > budget.weights + budget.kv)
        assertEquals(budget, ModelMemoryPolicy.check(ModelProfiles.LARGE, snapshot.copy(available = budget.required)))
        fails("LOW_MEMORY") { ModelMemoryPolicy.check(ModelProfiles.LARGE, snapshot.copy(available = budget.required - 1)) }
    }
    @Test fun pressureAndUnknownMemoryFailClosedAndFallbackCanFit() {
        val snapshot = MemorySnapshot(2 * gib, 8 * gib, false, 0)
        ModelMemoryPolicy.check(ModelProfiles.SMALL, snapshot)
        fails("LOW_MEMORY") { ModelMemoryPolicy.check(ModelProfiles.LARGE, snapshot) }
        fails("LOW_MEMORY") { ModelMemoryPolicy.check(ModelProfiles.SMALL, snapshot.copy(lowMemory = true)) }
        fails("MEMORY_UNKNOWN") { ModelMemoryPolicy.check(ModelProfiles.SMALL, snapshot.copy(total = 0)) }
        fails("MEMORY_UNKNOWN") { ModelMemoryPolicy.check(ModelProfiles.SMALL, snapshot.copy(available = -1)) }
    }
    @Test fun highSystemThresholdIsHonored() {
        val budget = ModelMemoryPolicy.budget(ModelProfiles.LARGE, MemorySnapshot(6 * gib, 8 * gib, false, gib))
        assertEquals(gib, budget.reserve)
    }
    @Test fun hashingIsIncrementalCancellableAndDoesNotAlterSource() {
        val f = folder.newFile().apply { writeBytes(ByteArray(300000) { (it % 251).toByte() }) }
        val before = f.readBytes()
        val expected = MessageDigest.getInstance("SHA-256").digest(before).joinToString("") { "%02x".format(it.toInt() and 255) }
        val progress = mutableListOf<Float>()
        assertEquals(expected, ModelQualifier.sha256(f, { false }) { progress += it })
        assertTrue(progress.size > 1); assertEquals(1f, progress.last())
        var cancel = false
        fails("CANCELLED") { ModelQualifier.sha256(f, { cancel }) { cancel = true } }
        assertArrayEquals(before, f.readBytes())
    }
    @Test fun importLimitAndReserveRemainUnchangedIncludingUnknownLength() {
        assertEquals(2147483648L, MAX_MODEL_BYTES)
        assertEquals(536870912L, STORAGE_RESERVE_BYTES)
        val importer = ModelImporter(File(folder.root, "models"), { ModelProfiles.LARGE.bytes + STORAGE_RESERVE_BYTES })
        // Unknown lengths conservatively reserve the full existing import limit.
        try { importer.copy(ByteArrayInputStream(byteArrayOf(1)), null, { false }) { _, _ -> }; fail() }
        catch (e: ImportFailure) { assertEquals(ImportError.LOW_STORAGE, e.code) }
    }
    @Test fun observedMetadataRoundTripsWithoutClaimingPublisherTrust() {
        val p = ModelProfiles.LARGE
        val m = ModelMetadata(p.id, p.layers, p.embedding, p.tensors, p.vocabulary)
        assertEquals(m, ModelMetadata.decode(m.encode()))
        assertNull(ModelMetadata.decode("garbage"))
        assertNull(ModelMetadata.decode(m.encode().replace("|36|", "|35|")))
    }

    /** Synthetic header-only fixtures: not weights or runnable/bundled models. */
    private fun fixture(p: ModelProfile, wrongType: Boolean = false, wrongShape: Boolean = false,
        wrongQuant: Boolean = false, wrongToken: Boolean = false): File {
        val out = ByteArrayOutputStream()
        fun num(value: Long, width: Int = 4) { repeat(width) { out.write((value ushr (it * 8)).toInt() and 255) } }
        fun text(value: String) { val b = value.toByteArray(); num(b.size.toLong(), 8); out.write(b) }
        val fields = linkedMapOf<String, Any>("general.architecture" to "qwen2", "general.file_type" to 15, "general.quantization_version" to 2,
            "qwen2.block_count" to p.layers, "qwen2.embedding_length" to p.embedding,
            "qwen2.feed_forward_length" to p.feedForward, "qwen2.attention.head_count" to p.heads,
            "qwen2.attention.head_count_kv" to p.kvHeads, "qwen2.context_length" to 32768,
            "qwen2.rope.freq_base" to 1000000f, "qwen2.attention.layer_norm_rms_epsilon" to 0.000001f,
            "tokenizer.ggml.model" to "gpt2", "tokenizer.ggml.pre" to "qwen2",
            "tokenizer.ggml.bos_token_id" to 151643, "tokenizer.ggml.eos_token_id" to 151645,
            "tokenizer.ggml.padding_token_id" to 151643, "tokenizer.ggml.add_bos_token" to false,
            "tokenizer.chat_template" to "<|im_start|>system\ntext<|im_end|>")
        num(0x46554747); num(3); num(p.tensors.toLong(), 8); num((fields.size + 1).toLong(), 8)
        fields.forEach { (key, value) ->
            text(key)
            when (value) {
                is String -> { num(8); text(value) }
                is Float -> { num(6); num(value.toRawBits().toLong()) }
                is Boolean -> { num(7); num(0, 1) }
                else -> { num(if (wrongType && key == "qwen2.block_count") 5 else 4); num((value as Int).toLong()) }
            }
        }
        text("tokenizer.ggml.tokens"); num(9); num(8); num(p.vocabulary.toLong(), 8)
        repeat(p.vocabulary) { index -> text(when (index) {
            151643 -> "<|endoftext|>"; 151644 -> if (wrongToken) "bad" else "<|im_start|>"; 151645 -> "<|im_end|>"; else -> ""
        }) }
        val weightTypes = p.tensorTypes.filterKeys { it != 0 }.flatMap { (type, count) -> List(count) { type } }.iterator()
        ModelCompatibilityInspector.expectedShapes(p).entries.forEachIndexed { index, (name, shape) ->
            text(name); num(shape.size.toLong())
            shape.forEach { num(if (wrongShape && index == 0) it + 1 else it, 8) }
            val type = if (name.contains("norm") || name.endsWith("bias")) 0 else weightTypes.next()
            num((if (wrongQuant && index == 0) 1 else type).toLong()); num(0, 8)
        }
        return folder.newFile().apply { writeBytes(out.toByteArray()) }
    }
    @Test fun bothProfileHeadersAndTensorInventoriesAreAccepted() {
        ModelProfiles.all.forEach { p ->
            val metadata = ModelCompatibilityInspector.inspect(fixture(p), p, { false })
            assertEquals(p.id, metadata.profileId); assertEquals(p.tensors, metadata.tensors)
        }
    }
    @Test fun mistypedArchitectureParametersAreRejected() {
        fails("MODEL_COMPATIBILITY") { ModelCompatibilityInspector.inspect(fixture(ModelProfiles.LARGE, wrongType = true), ModelProfiles.LARGE, { false }) }
    }
    @Test fun incorrectShapesAndQuantizationAreRejected() {
        fails("MODEL_COMPATIBILITY") { ModelCompatibilityInspector.inspect(fixture(ModelProfiles.SMALL, wrongShape = true), ModelProfiles.SMALL, { false }) }
        fails("MODEL_COMPATIBILITY") { ModelCompatibilityInspector.inspect(fixture(ModelProfiles.LARGE, wrongQuant = true), ModelProfiles.LARGE, { false }) }
    }
    @Test fun wrongTokenizerSpecialsAndTruncationAndCancellationAreRejected() {
        val p = ModelProfiles.SMALL
        fails("MODEL_COMPATIBILITY") { ModelCompatibilityInspector.inspect(fixture(p, wrongToken = true), p, { false }) }
        val truncated = fixture(p).apply { writeBytes(readBytes().copyOf(24)) }
        fails("MODEL_COMPATIBILITY") { ModelCompatibilityInspector.inspect(truncated, p, { false }) }
        fails("CANCELLED") { ModelCompatibilityInspector.inspect(fixture(p), p, { true }) }
    }
}
