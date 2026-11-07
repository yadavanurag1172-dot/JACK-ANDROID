package com.anurag.jack.engine

import java.io.File
import com.anurag.jack.chat.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine

sealed interface ModelLoadState {
    data object Offline : ModelLoadState
    data class Loading(val filename: String? = null, val progress: Float? = null, val phase: String = "Checking selected model") : ModelLoadState
    data class Ready(val filename: String) : ModelLoadState
    data class Generating(val filename: String) : ModelLoadState
    data class Error(val code: String, val detail: String) : ModelLoadState
}
class ModelLoadException(val code: String, message: String) : Exception(message)
enum class NativeLoadingState { OFFLINE, LOADING, READY, ERROR, GENERATING }
interface ModelEngine {
    val defaultOutputTokens: Int get() = 192
    val activeModelName: String? get() = null
    fun load(file: File, cancelled: () -> Boolean, progress: (Float) -> Unit)
    fun unload()
    fun query(): NativeLoadingState
    fun generate(messages: List<PromptMessage>, maxTokens: Int, cancelled: () -> Boolean,
        chunk: (String) -> Unit): GenerationStats = throw GenerationFailure("UNSUPPORTED", "Generation unavailable")
    /** Only an atomic native cancellation signal; no resource access/free on the calling thread. */
    fun stop() {}
}

/** Native lifetime belongs to this worker, never to a coroutine or a composable. */
class ModelLoadCoordinator(
    private val engine: ModelEngine,
    private val selectedFile: () -> File?,
    private val prepare: (File) -> Unit
) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "JACK-model-worker") }
    private val mutableState = MutableStateFlow<ModelLoadState>(ModelLoadState.Offline)
    val state = mutableState.asStateFlow()
    private var request: AtomicBoolean? = null
    private var closed = false
    private var unloadAfterRequest = false
    val conversation = Conversation { engine.activeModelName ?: JackIdentity.PRIMARY_MODEL }
    val chat = conversation.state

    fun load() { startLoad {} }

    /** Cancelling the waiting coroutine only requests cancellation; it never releases native handles. */
    suspend fun loadAndAwait(): ModelLoadState = suspendCancellableCoroutine { continuation ->
        val started = startLoad { if (continuation.isActive) continuation.resume(it) }
        if (!started && continuation.isActive) continuation.resume(state.value)
        if (started) continuation.invokeOnCancellation { cancel() }
    }

    @Synchronized
    private fun startLoad(finished: (ModelLoadState) -> Unit): Boolean {
        if (closed || request != null || (state.value is ModelLoadState.Ready || state.value is ModelLoadState.Generating)) return false
        val token = AtomicBoolean(false)
        unloadAfterRequest = false
        request = token
        mutableState.value = ModelLoadState.Loading()
        worker.execute {
            var terminal: ModelLoadState
            try {
                fun checkCancellation() { if (token.get()) throw ModelLoadException("CANCELLED", "Loading cancelled") }
                checkCancellation()
                val file = selectedFile() ?: throw ModelLoadException("NO_SELECTION", "Select an imported model first")
                if (!file.isFile || !file.canRead()) throw ModelLoadException("FILE_ACCESS", "Selected model is missing or unreadable")
                mutableState.value = ModelLoadState.Loading(file.name, phase = "Checking model")
                prepare(file)
                checkCancellation()
                if (selectedFile()?.canonicalFile != file.canonicalFile)
                    throw ModelLoadException("SELECTION_CHANGED", "Selection changed; load again")
                engine.load(file, { token.get() }) { progress ->
                    synchronized(this) {
                        if (!token.get()) mutableState.value = ModelLoadState.Loading(file.name,
                            progress.coerceIn(0f, 1f), when {
                                progress >= 1f -> "Creating context"
                                progress <= 0.1f -> "Verifying publisher hash, metadata and memory"
                                else -> "Loading weights"
                            })
                    }
                }
                checkCancellation()
                if (selectedFile()?.canonicalFile != file.canonicalFile)
                    throw ModelLoadException("SELECTION_CHANGED", "Selection changed while loading; unload completed, load the chosen model again")
                if (engine.query() != NativeLoadingState.READY)
                    throw ModelLoadException("NATIVE_STATE", "Model and context were not both created")
                terminal = ModelLoadState.Ready(file.name)
            } catch (e: Exception) {
                terminal = if (token.get() || (e is ModelLoadException && e.code == "CANCELLED")) ModelLoadState.Offline
                    else ModelLoadState.Error((e as? ModelLoadException)?.code ?: "LOAD_ERROR", e.message ?: "Model loading failed")
            } catch (e: LinkageError) {
                terminal = ModelLoadState.Error("NATIVE_LIBRARY", e.message ?: "Native library unavailable")
            }
            // Commit Ready atomically with the cancellation check. Otherwise release on THIS worker.
            val committed = synchronized(this) {
                if (terminal is ModelLoadState.Ready && !token.get() && !closed) {
                    mutableState.value = terminal
                    request = null
                    true
                } else false
            }
            if (!committed) {
                try { engine.unload() }
                catch (e: Exception) { terminal = ModelLoadState.Error("UNLOAD_ERROR", e.message ?: "Cleanup failed") }
                catch (e: LinkageError) { terminal = ModelLoadState.Error("NATIVE_LIBRARY", e.message ?: "Native library unavailable") }
                synchronized(this) {
                    if (terminal is ModelLoadState.Ready) terminal = ModelLoadState.Offline
                    mutableState.value = terminal
                    if (request === token) request = null
                }
            }
            finished(terminal)
        }
        return true
    }

    @Synchronized
    fun cancel() {
        request?.set(true)
        try { engine.stop() } catch (_: LinkageError) { /* Worker reports native-library failure. */ }
        if (state.value is ModelLoadState.Loading)
            mutableState.value = (state.value as ModelLoadState.Loading).copy(phase = "Cancelling; waiting for native work")
    }

    @Synchronized
    fun unload() {
        if (closed) return
        if (request != null) { unloadAfterRequest = true; cancel(); return }
        val token = AtomicBoolean(false)
        request = token
        mutableState.value = ModelLoadState.Loading(phase = "Unloading")
        worker.execute {
            val result = try { engine.unload(); ModelLoadState.Offline }
                catch (e: Exception) { ModelLoadState.Error("UNLOAD_ERROR", e.message ?: "Unload failed") }
                catch (e: LinkageError) { ModelLoadState.Error("NATIVE_LIBRARY", e.message ?: "Native library unavailable") }
            synchronized(this) { mutableState.value = result; if (request === token) request = null }
        }
    }

    /** Explicit selection change: unload first on the owner worker, then persist, then
     * discard the previous model's conversation. Never auto-load or choose a fallback. */
    @Synchronized
    fun changeSelection(select: () -> Unit, finished: (ModelLoadState) -> Unit = {}): Boolean {
        if (closed || request != null || chat.value.generating) return false
        val token = AtomicBoolean(false)
        request = token
        mutableState.value = ModelLoadState.Loading(phase = "Unloading before model selection")
        worker.execute {
            val terminal = try {
                engine.unload()
                if (!token.get()) { select(); conversation.clear() }
                ModelLoadState.Offline
            } catch (e: Exception) {
                ModelLoadState.Error((e as? ModelLoadException)?.code ?: "SELECTION_ERROR", e.message ?: "Selection failed")
            } catch (e: LinkageError) {
                ModelLoadState.Error("NATIVE_LIBRARY", e.message ?: "Native library unavailable")
            }
            synchronized(this) { mutableState.value = terminal; if (request === token) request = null }
            finished(terminal)
        }
        return true
    }

    fun send(text: String): Boolean = startGeneration(text, engine.defaultOutputTokens) {}
    fun stop() = cancel()

    suspend fun generateAndAwait(text: String, maxTokens: Int = 192): ConversationState = suspendCancellableCoroutine { continuation ->
        val started = startGeneration(text, maxTokens) { if (continuation.isActive) continuation.resume(it) }
        if (!started && continuation.isActive) continuation.resume(chat.value)
        if (started) continuation.invokeOnCancellation { stop() }
    }

    @Synchronized
    private fun startGeneration(raw: String, maxTokens: Int, finished: (ConversationState) -> Unit): Boolean {
        val text = raw.trim()
        if (closed || request != null || chat.value.generating) return false
        if (state.value !is ModelLoadState.Ready) { conversation.reject("Load a model before sending"); return false }
        if (text.isEmpty()) return false
        if (text.length > 4096 || maxTokens !in 1..256) { conversation.reject("INPUT_LIMIT: Use a shorter message (maximum 4096 characters)"); return false }
        val filename = (state.value as ModelLoadState.Ready).filename
        val token = AtomicBoolean(false)
        request = token
        val messages = conversation.begin(text)
        mutableState.value = ModelLoadState.Generating(filename)
        worker.execute {
            try {
                val stats = engine.generate(messages, maxTokens, { token.get() }) { conversation.chunk(it) }
                conversation.complete(stats)
            } catch (e: Exception) {
                val failure = e as? GenerationFailure
                conversation.fail(failure?.code ?: "GENERATION_ERROR", e.message ?: "Generation failed", failure?.stats)
            } catch (e: LinkageError) {
                conversation.fail("NATIVE_LIBRARY", e.message ?: "Native generation unavailable")
            }
            try { synchronized(this) {
                // All decoding has returned before unload. Other sends remain blocked until this finishes.
                if (closed || unloadAfterRequest) {
                    engine.unload()
                    mutableState.value = ModelLoadState.Offline
                } else {
                    mutableState.value = if (engine.query() == NativeLoadingState.READY) ModelLoadState.Ready(filename)
                        else ModelLoadState.Error("NATIVE_STATE", "Native context unavailable; unload and reload")
                }
                unloadAfterRequest = false
                if (request === token) request = null
            } } catch (e: Exception) {
                synchronized(this) {
                    mutableState.value = ModelLoadState.Error("CLEANUP_ERROR", e.message ?: "Native cleanup/state query failed")
                    if (request === token) request = null
                }
            } catch (e: LinkageError) {
                synchronized(this) {
                    mutableState.value = ModelLoadState.Error("NATIVE_LIBRARY", e.message ?: "Native library unavailable")
                    if (request === token) request = null
                }
            }
            finished(chat.value)
        }
        return true
    }
    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        request?.set(true)
        try { engine.stop() } catch (_: LinkageError) { /* Queued cleanup reports the error. */ }
        // Shutdown drains the queue. No shutdownNow, timeout-based free or coroutine-finally free.
        worker.execute {
            try { engine.unload(); mutableState.value = ModelLoadState.Offline }
            catch (e: Exception) { mutableState.value = ModelLoadState.Error("UNLOAD_ERROR", e.message ?: "Cleanup failed") }
            catch (e: LinkageError) { mutableState.value = ModelLoadState.Error("NATIVE_LIBRARY", e.message ?: "Native library unavailable") }
        }
        worker.shutdown()
    }
}

