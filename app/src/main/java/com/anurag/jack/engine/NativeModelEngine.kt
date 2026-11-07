package com.anurag.jack.engine

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.lifecycle.AndroidViewModel
import com.anurag.jack.model.GgufValidator
import com.anurag.jack.model.ModelRepository
import com.anurag.jack.model.ModelQualifier
import com.anurag.jack.model.ModelMemoryPolicy
import com.anurag.jack.model.MemorySnapshot
import com.anurag.jack.model.QualificationFailure
import com.anurag.jack.model.RuntimeConfig
import com.anurag.jack.model.ModelProfile
import com.anurag.jack.chat.*
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking

class NativeModelEngine(context: Context) : ModelEngine {
    private val application = context.applicationContext
    private val models = File(context.applicationContext.noBackupFilesDir, "models").canonicalFile
    @Volatile private var used = false
    @Volatile private var activeConfig: RuntimeConfig? = null
    @Volatile private var activeProfile: ModelProfile? = null
    override val activeModelName get() = activeProfile?.name
    override val defaultOutputTokens get() = activeConfig?.outputDefault ?: 192
    private val owner = nextOwner.incrementAndGet()
    companion object { private val nextOwner = AtomicLong() }

    override fun load(file: File, cancelled: () -> Boolean, progress: (Float) -> Unit) {
        if (file.canonicalFile.parentFile != models || !file.isFile || !file.canRead() ||
            java.nio.file.Files.isSymbolicLink(file.toPath()))
            throw ModelLoadException("FILE_ACCESS", "Expected a readable private model")
        val qualified = try {
            ModelQualifier.qualify(file, cancelled) { progress(it * 0.1f) }.also { checked ->
                if (cancelled()) throw QualificationFailure("CANCELLED", "Loading cancelled")
                val validation = GgufValidator.validate(application, file)
                if (!validation.isValid) throw QualificationFailure("VALIDATION_${validation.code}", validation.detail)
                val memory = ActivityManager.MemoryInfo()
                (application.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
                ModelMemoryPolicy.check(checked.profile, MemorySnapshot(memory.availMem, memory.totalMem, memory.lowMemory, memory.threshold))
                runBlocking { ModelRepository.get(application).recordQualified(file, checked) }
            }
        } catch (e: QualificationFailure) { throw ModelLoadException(e.code, e.message ?: "Model check failed") }
        if (cancelled()) throw ModelLoadException("CANCELLED", "Loading cancelled")
        val config = qualified.profile.config
        used = true
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            val response = Bridge.load(descriptor.fd, owner, config.context, config.batch, config.microBatch, config.threads,
                Callbacks(cancelled) { progress(0.1f + it * 0.9f) })
            val parts = response.split('|', limit = 2)
            if (parts[0] != "OK") throw ModelLoadException(parts[0], parts.getOrElse(1) { "Native load failed" })
            activeConfig = config
            activeProfile = qualified.profile
        }
    }
    override fun unload() { if (used) Bridge.unload(owner); activeConfig = null; activeProfile = null }
    override fun query(): NativeLoadingState = if (!used) NativeLoadingState.OFFLINE else
        NativeLoadingState.valueOf(Bridge.query(owner))

    override fun stop() { if (used) Bridge.stop(owner) }
    override fun generate(messages: List<PromptMessage>, maxTokens: Int, cancelled: () -> Boolean,
        chunk: (String) -> Unit): GenerationStats {
        val config = activeConfig ?: throw GenerationFailure("NOT_READY", "Load a model before generating")
        if (maxTokens !in 1..config.outputMaximum) throw GenerationFailure("INPUT_LIMIT", "Output token limit exceeded")
        val decoder = Utf8StreamDecoder()
        val callbacks = GenerationCallbacks(cancelled) { bytes -> decoder.append(bytes).takeIf { it.isNotEmpty() }?.let(chunk) }
        val sampling = config.sampling
        val response = Bridge.generate(owner, messages.map { it.role }.toTypedArray(),
            messages.map { it.text }.toTypedArray(), maxTokens, sampling.temperature, sampling.topK,
            sampling.topP, sampling.minP, sampling.repeatPenalty, callbacks)
        val fields = response.split('|', limit = 8)
        if (fields.size != 8) throw GenerationFailure("NATIVE_RESULT", "Invalid native generation result")
        val stats = GenerationStats(fields[1].toInt(), fields[2].toInt(), fields[3].toLong(),
            fields[4].toLong().takeIf { it >= 0 }, fields[5].toInt(), fields[6], fields[7])
        if (fields[0] == "OK") decoder.finishResponse(stats.finishReason).takeIf { it.isNotEmpty() }?.let(chunk)
        if (fields[0] !in listOf("OK", "STOPPED")) throw GenerationFailure(fields[0], fields[7], stats)
        return stats
    }
    @androidx.annotation.Keep
    class GenerationCallbacks(private val cancelled: () -> Boolean, private val chunk: (ByteArray) -> Unit) {
        fun isStopped(): Boolean = cancelled()
        fun onChunk(bytes: ByteArray): Boolean { if (cancelled()) return false; chunk(bytes); return !cancelled() }
    }

    // Called synchronously on the native loading thread, never from a detached callback.
    @androidx.annotation.Keep
    class Callbacks(private val cancelled: () -> Boolean, private val progress: (Float) -> Unit) {
        fun onProgress(value: Float): Boolean {
            if (cancelled()) return false
            progress(value)
            return !cancelled()
        }
    }
    private object Bridge {
        init { System.loadLibrary("jack_native") }
        external fun load(fd: Int, owner: Long, context: Int, batch: Int, microBatch: Int, threads: Int, callbacks: Callbacks): String
        external fun unload(owner: Long)
        external fun query(owner: Long): String
        external fun generate(owner: Long, roles: Array<String>, texts: Array<String>, maxTokens: Int,
            temperature: Float, topK: Int, topP: Float, minP: Float, repeatPenalty: Float, callbacks: GenerationCallbacks): String
        external fun stop(owner: Long)
    }
}

class ModelLoadController(application: Application) : AndroidViewModel(application) {
    private val repository = ModelRepository.get(application)
    val coordinator = ModelLoadCoordinator(NativeModelEngine(application),
        selectedFile = { runBlocking { repository.selectedFile() } },
        prepare = {}) // NativeModelEngine performs cancellable hash/schema/memory checks on this same worker.
    val state = coordinator.state
    fun selectModel(filename: String?) = coordinator.changeSelection(select = {
        runBlocking {
            if (filename != null && repository.refresh().models.none { it.filename == filename })
                throw ModelLoadException("FILE_ACCESS", "Chosen model is missing; selection was preserved")
            repository.select(filename)
        }
    })
    override fun onCleared() { coordinator.close() }
}



