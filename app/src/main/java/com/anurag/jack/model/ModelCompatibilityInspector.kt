package com.anurag.jack.model

import java.io.File
import java.io.DataInputStream

/** Profile schema checks in addition to, never instead of, bounded native structure validation.
 * Reads metadata/descriptors only. No tensor payload allocation, mapping or inference. */
object ModelCompatibilityInspector {
    private const val HEADER_LIMIT = 32L * 1024 * 1024
    fun inspect(file: File, profile: ModelProfile, cancelled: () -> Boolean): ModelMetadata =
        DataInputStream(file.inputStream().buffered(64 * 1024)).use { source ->
            var position = 0L
            val length = file.length()
            fun check(ok: Boolean, detail: String) { if (!ok) throw QualificationFailure("MODEL_COMPATIBILITY", detail) }
            fun bytes(n: Int): ByteArray {
                if (cancelled()) throw QualificationFailure("CANCELLED", "Metadata check cancelled")
                check(n >= 0 && n <= HEADER_LIMIT - position && n <= length - position, "Truncated or oversized GGUF header")
                return ByteArray(n).also { source.readFully(it); position += n }
            }
            fun number(width: Int): Long {
                var value = 0L
                bytes(width).forEachIndexed { i, b -> value = value or ((b.toLong() and 255) shl (i * 8)) }
                check(value >= 0, "Unsigned GGUF value exceeds supported range")
                return value
            }
            fun text(): String { val n = number(8); check(n <= 1024 * 1024, "GGUF string too long"); return bytes(n.toInt()).toString(Charsets.UTF_8) }
            check(number(4) == 0x46554747L && number(4) in 2L..3L, "Invalid GGUF header")
            val tensors = number(8)
            val count = number(8)
            check(tensors == profile.tensors.toLong() && count in 1..8192, "Unexpected tensor or metadata count")
            val metadata = mutableMapOf<String, Any>()
            val metadataTypes = mutableMapOf<String, Int>()
            var items = 0L
            fun scalar(type: Int): Any = when (type) {
                8 -> text()
                0, 1, 7 -> number(1)
                2, 3 -> number(2)
                4, 5 -> number(4)
                6 -> Float.fromBits(number(4).toInt())
                10, 11 -> number(8)
                12 -> bytes(8).let { 0L }
                else -> throw QualificationFailure("MODEL_COMPATIBILITY", "Unknown or nested metadata type")
            }
            val specialTokens = mutableMapOf<Int, String>()
            var vocabCount = 0L
            repeat(count.toInt()) {
                val key = text()
                check(key.length <= 256 && !metadata.containsKey(key), "Duplicate or oversized metadata key")
                val type = number(4).toInt()
                metadataTypes[key] = type
                if (type == 9) {
                    val element = number(4).toInt(); val size = number(8)
                    check(size <= 1024 * 1024 - items, "Metadata element budget exceeded")
                    items += size
                    if (key == "tokenizer.ggml.tokens") { check(element == 8, "Tokenizer tokens must be strings"); vocabCount = size }
                    repeat(size.toInt()) { index ->
                        val value = scalar(element)
                        if (key == "tokenizer.ggml.tokens" && index in 151643..151645) specialTokens[index] = value as String
                    }
                    metadata[key] = "array"
                } else {
                    check(++items <= 1024 * 1024, "Metadata element budget exceeded")
                    metadata[key] = scalar(type)
                }
            }
            fun expect(key: String, value: Any) {
                val expectedType = when (value) { is String -> 8; is Float -> 6; else -> if (key == "tokenizer.ggml.add_bos_token") 7 else 4 }
                check(metadataTypes[key] == expectedType && metadata[key] == value, "Missing, mistyped or incompatible $key")
            }
            expect("general.architecture", "qwen2"); expect("general.file_type", 15L)
            expect("general.quantization_version", 2L)
            expect("qwen2.block_count", profile.layers.toLong())
            expect("qwen2.embedding_length", profile.embedding.toLong())
            expect("qwen2.feed_forward_length", profile.feedForward.toLong())
            expect("qwen2.attention.head_count", profile.heads.toLong())
            expect("qwen2.attention.head_count_kv", profile.kvHeads.toLong())
            expect("qwen2.context_length", 32768L)
            expect("qwen2.rope.freq_base", 1000000f)
            expect("qwen2.attention.layer_norm_rms_epsilon", 0.000001f)
            expect("tokenizer.ggml.model", "gpt2"); expect("tokenizer.ggml.pre", "qwen2")
            expect("tokenizer.ggml.bos_token_id", 151643L); expect("tokenizer.ggml.eos_token_id", 151645L)
            expect("tokenizer.ggml.padding_token_id", 151643L); expect("tokenizer.ggml.add_bos_token", 0L)
            check(vocabCount == profile.vocabulary.toLong() && specialTokens == mapOf(151643 to "<|endoftext|>", 151644 to "<|im_start|>", 151645 to "<|im_end|>"), "Unexpected Qwen2 vocabulary or special tokens")
            val template = metadata["tokenizer.chat_template"] as? String
            check(!template.isNullOrBlank() && template.contains("<|im_start|>") && template.contains("<|im_end|>"), "Qwen ChatML template required")
            val expected = expectedShapes(profile).toMutableMap()
            val types = mutableMapOf<Int, Int>()
            repeat(tensors.toInt()) {
                val name = text(); val dims = number(4)
                check(dims in 1..4, "Invalid tensor rank")
                val shape = List(dims.toInt()) { number(8) }
                val type = number(4).toInt(); number(8) // native validator checks offsets and data bounds
                check(expected.remove(name) == shape, "Unexpected or duplicate tensor shape: $name")
                check(type in profile.tensorTypes, "Unsupported tensor encoding: $type")
                if (name.endsWith("bias") || name.contains("norm")) check(type == 0, "Norms and biases must be F32")
                types[type] = (types[type] ?: 0) + 1
            }
            check(expected.isEmpty() && types == profile.tensorTypes, "Unexpected Q4_K_M tensor inventory")
            ModelMetadata(profile.id, profile.layers, profile.embedding, tensors.toInt(), vocabCount.toInt())
        }

    internal fun expectedShapes(p: ModelProfile): Map<String, List<Long>> {
        val e = p.embedding.toLong(); val f = p.feedForward.toLong(); val kv = (p.embedding / p.heads * p.kvHeads).toLong()
        val shapes = mutableMapOf("token_embd.weight" to listOf(e, p.vocabulary.toLong()),
            "output.weight" to listOf(e, p.vocabulary.toLong()), "output_norm.weight" to listOf(e))
        repeat(p.layers) { layer ->
            val prefix = "blk.$layer."
            listOf("attn_norm.weight", "ffn_norm.weight").forEach { shapes[prefix + it] = listOf(e) }
            listOf("attn_q.weight", "attn_output.weight").forEach { shapes[prefix + it] = listOf(e, e) }
            listOf("attn_k.weight", "attn_v.weight").forEach { shapes[prefix + it] = listOf(e, kv) }
            shapes[prefix + "attn_q.bias"] = listOf(e)
            listOf("attn_k.bias", "attn_v.bias").forEach { shapes[prefix + it] = listOf(kv) }
            listOf("ffn_gate.weight", "ffn_up.weight").forEach { shapes[prefix + it] = listOf(e, f) }
            shapes[prefix + "ffn_down.weight"] = listOf(f, e)
        }
        return shapes
    }
}
