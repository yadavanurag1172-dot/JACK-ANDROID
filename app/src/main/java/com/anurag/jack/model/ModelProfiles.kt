package com.anurag.jack.model

import java.io.File
import java.io.IOException
import java.security.MessageDigest

private const val MIB = 1024L * 1024
data class SamplingConfig(val temperature: Float = 0f, val topK: Int = 40,
    val topP: Float = 0.9f, val minP: Float = 0.05f, val repeatPenalty: Float = 1.05f) {
    init {
        require(temperature.isFinite() && temperature in 0f..1f && topK in 1..100)
        require(topP.isFinite() && topP > 0f && topP <= 1f && minP.isFinite() && minP in 0f..1f)
        require(repeatPenalty.isFinite() && repeatPenalty in 1f..1.2f)
    }
}
data class RuntimeConfig(val context: Int = 2048, val batch: Int = 256,
    val microBatch: Int = 128, val threads: Int = 2, val outputDefault: Int = 192, val outputMaximum: Int = 256,
    val sampling: SamplingConfig = SamplingConfig())
data class ModelProfile(val id: String, val name: String, val officialFilename: String,
    val bytes: Long, val publisherSha256: String, val layers: Int, val embedding: Int,
    val feedForward: Int, val heads: Int, val kvHeads: Int, val tensorTypes: Map<Int, Int>,
    val computeBudget: Long, val license: String, val config: RuntimeConfig = RuntimeConfig()) {
    val vocabulary = 151936
    val tensors get() = layers * 12 + 3
    val kvBytes get() = layers.toLong() * config.context * kvHeads * (embedding / heads) * 2 * 2
    val quantization = "Q4_K_M"
    val architecture = "qwen2"
}

/** Audited official-file references, not filename guesses or an automatic downloader. */
object ModelProfiles {
    val SMALL = ModelProfile("qwen25-05b-q4km", "Qwen2.5-0.5B-Instruct",
        "qwen2.5-0.5b-instruct-q4_k_m.gguf", 491400032L,
        "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db",
        24, 896, 4864, 14, 2, mapOf(0 to 121, 6 to 133, 8 to 13, 12 to 12, 14 to 12),
        256 * MIB, "Apache-2.0")
    val LARGE = ModelProfile("qwen25-3b-q4km", "Qwen2.5-3B-Instruct",
        "qwen2.5-3b-instruct-q4_k_m.gguf", 2104932768L,
        "626b4a6678b86442240e33df819e00132d3ba7dddfe1cdc4fbb18e0a9615c62d",
        36, 2048, 11008, 16, 2, mapOf(0 to 181, 12 to 217, 14 to 37),
        512 * MIB, "Qwen Research License (commercial use requires separate permission)",
        RuntimeConfig(outputDefault = 256, sampling = SamplingConfig(temperature = 0.6f)))
    val all = listOf(SMALL, LARGE)
    fun identify(bytes: Long, sha256: String?): ModelProfile? = all.singleOrNull {
        it.bytes == bytes && it.publisherSha256.equals(sha256, ignoreCase = true)
    }
    fun byId(id: String?) = all.singleOrNull { it.id == id }
}

class QualificationFailure(val code: String, detail: String) : IOException(detail)
data class QualifiedModel(val profile: ModelProfile, val metadata: ModelMetadata, val sha256: String)
data class ModelMetadata(val profileId: String, val layers: Int, val embedding: Int,
    val tensors: Int, val vocabulary: Int) {
    fun encode() = listOf("1", profileId, layers, embedding, tensors, vocabulary).joinToString("|")
    companion object {
        fun decode(value: String?): ModelMetadata? = runCatching {
            val parts = value!!.split('|')
            require(parts.size == 6 && parts[0] == "1")
            val p = requireNotNull(ModelProfiles.byId(parts[1]))
            ModelMetadata(p.id, parts[2].toInt(), parts[3].toInt(), parts[4].toInt(), parts[5].toInt())
                .also { require(it.layers == p.layers && it.embedding == p.embedding && it.tensors == p.tensors && it.vocabulary == p.vocabulary) }
        }.getOrNull()
    }
}

/** Full current-byte verification; cached importer fingerprints never authorize loading. */
object ModelQualifier {
    fun sha256(file: File, cancelled: () -> Boolean, progress: (Float) -> Unit = {}): String {
        val size = file.length()
        if (size <= 0 || size > MAX_MODEL_BYTES) throw QualificationFailure("MODEL_SIZE", "Model must be nonempty and at most 2 GiB")
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        file.inputStream().buffered(128 * 1024).use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                if (cancelled()) throw QualificationFailure("CANCELLED", "Model check cancelled")
                val n = input.read(buffer)
                if (n < 0) break
                count += n
                if (count > size) throw QualificationFailure("FILE_CHANGED", "Model changed during verification")
                digest.update(buffer, 0, n)
                progress(count.toFloat() / size)
            }
        }
        if (cancelled()) throw QualificationFailure("CANCELLED", "Model check cancelled")
        if (count != size) throw QualificationFailure("FILE_CHANGED", "Incomplete model read")
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    fun qualify(file: File, cancelled: () -> Boolean, progress: (Float) -> Unit = {}): QualifiedModel {
        val size = file.length()
        if (ModelProfiles.all.none { it.bytes == size })
            throw QualificationFailure("UNSUPPORTED_MODEL", "Import the official Qwen2.5 0.5B or 3B Q4_K_M file; unexpected file size")
        val modified = file.lastModified()
        val hash = sha256(file, cancelled, progress)
        val profile = ModelProfiles.identify(size, hash)
            ?: throw QualificationFailure("PUBLISHER_HASH", "File does not match either audited official Q4_K_M SHA-256; it is preserved but will not be loaded")
        val metadata = ModelCompatibilityInspector.inspect(file, profile, cancelled)
        if (file.length() != size || file.lastModified() != modified)
            throw QualificationFailure("FILE_CHANGED", "Model changed during verification")
        return QualifiedModel(profile, metadata, hash)
    }
}

data class MemorySnapshot(val available: Long, val total: Long, val lowMemory: Boolean, val systemThreshold: Long)
data class MemoryBudget(val weights: Long, val kv: Long, val compute: Long,
    val process: Long, val reserve: Long) {
    val required get() = weights + kv + compute + process + reserve
}
object ModelMemoryPolicy {
    fun budget(profile: ModelProfile, memory: MemorySnapshot) = MemoryBudget(profile.bytes, profile.kvBytes,
        profile.computeBudget, 384 * MIB, maxOf(512 * MIB, memory.systemThreshold))
    fun check(profile: ModelProfile, memory: MemorySnapshot): MemoryBudget {
        if (memory.available < 0 || memory.total <= 0 || memory.total > Long.MAX_VALUE / 4 || memory.available > memory.total || memory.systemThreshold < 0 || memory.systemThreshold > memory.total)
            throw QualificationFailure("MEMORY_UNKNOWN", "Cannot establish available device memory safely")
        val budget = budget(profile, memory)
        if (memory.lowMemory || memory.available < budget.required)
            throw QualificationFailure("LOW_MEMORY", "${profile.name} needs an estimated ${budget.required / MIB} MiB available including weights, KV cache, compute, app overhead and reserve; ${memory.available / MIB} MiB available. Close other apps or select the 0.5B fallback.")
        return budget
    }
}
