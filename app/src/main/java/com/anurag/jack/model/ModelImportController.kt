package com.anurag.jack.model

import android.app.Application
import android.net.Uri
import android.os.CancellationSignal
import android.os.StatFs
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import java.io.File
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface ImportState {
    data object Idle : ImportState
    data class Copying(val bytes: Long, val total: Long?) : ImportState
    data object Cancelling : ImportState
    data object Cancelled : ImportState
    data class Success(val model: ImportedModel) : ImportState
    data class Error(val code: ImportError, val detail: String) : ImportState
}

/** Retained across rotation. Work uses application context, never an Activity or composable. */
class ModelImportController(application: Application) : AndroidViewModel(application) {
    private val directory = File(application.noBackupFilesDir, "models")
    private val importer = ModelImporter(directory, { StatFs(application.noBackupFilesDir.path).availableBytes })
    private val repository = ModelRepository.get(application)
    val models = repository.catalog
    private val mutableModelError = MutableStateFlow<String?>(null)
    val modelError = mutableModelError.asStateFlow()
    private val worker = Executors.newSingleThreadExecutor()
    private val closer = Executors.newSingleThreadExecutor()
    private val mutableState = MutableStateFlow<ImportState>(ImportState.Idle)
    val state = mutableState.asStateFlow()
    private var active = false
    private var cleared = false
    private var cancellation = AtomicBoolean(false)
    private var signal = CancellationSignal()
    @Volatile private var input: InputStream? = null

    init {
        worker.execute {
            try { importer.cleanupIncomplete() }
            catch (e: Exception) { mutableState.value = ImportState.Error(ImportError.CLEANUP, e.message ?: "Cleanup failed") }
            updateModels { repository.refresh() }
        }
    }

    @Synchronized
    fun importDocument(uri: Uri) {
        if (active || cleared) return
        active = true
        cancellation = AtomicBoolean(false)
        signal = CancellationSignal()
        val cancelled = cancellation
        val openSignal = signal
        mutableState.value = ImportState.Copying(0, null)
        worker.execute {
            try {
                if (uri.scheme != "content") throw ImportFailure(ImportError.INVALID_SELECTION, "Choose a document using the file picker")
                importer.cleanupIncomplete()
                val resolver = getApplication<Application>().contentResolver
                var size: Long? = null
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null, openSignal)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val name = if (nameIndex >= 0 && !cursor.isNull(nameIndex)) cursor.getString(nameIndex) else ""
                        if (!name.endsWith(".gguf", ignoreCase = true)) throw ImportFailure(ImportError.INVALID_SELECTION, "Choose a .gguf file")
                        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex).takeIf { it >= 0 }
                    } else throw ImportFailure(ImportError.INVALID_SELECTION, "Cannot read document details")
                } ?: throw ImportFailure(ImportError.INVALID_SELECTION, "Cannot read document details")
                val descriptor = resolver.openAssetFileDescriptor(uri, "r", openSignal)
                    ?: throw ImportFailure(ImportError.ACCESS, "Cannot open the selected document")
                val model = descriptor.use {
                    it.createInputStream().use { stream ->
                        input = stream
                        var lastUpdate = 0L
                        importer.copy(stream, size, { cancelled.get() }) { bytes, total ->
                            val now = System.nanoTime()
                            if (!cancelled.get() && (bytes == 0L || now - lastUpdate >= 100_000_000L)) {
                                mutableState.value = ImportState.Copying(bytes, total)
                                lastUpdate = now
                            }
                        }
                    }
                }
                mutableState.value = ImportState.Success(model)
                updateModels { repository.recordImported(model) }
            } catch (e: Exception) {
                mutableState.value = when {
                    e is ImportFailure && e.code == ImportError.CLEANUP -> ImportState.Error(e.code, e.message ?: "Cleanup failed")
                    cancelled.get() || e is ImportCancelled -> ImportState.Cancelled
                    e is ImportFailure -> ImportState.Error(e.code, e.message ?: "Import failed")
                    e is SecurityException -> ImportState.Error(ImportError.ACCESS, "Document access was denied; select it again")
                    else -> ImportState.Error(ImportError.IO, "Import failed: ${e.message ?: "Could not read or write the file"}")
                }
            } finally {
                input = null
                synchronized(this) { active = false }
            }
        }
    }

    @Synchronized
    fun cancel() {
        if (!active || cancellation.getAndSet(true)) return
        mutableState.value = ImportState.Cancelling
        // Provider cancellation and close may block: never execute them on the UI thread.
        val oldSignal = signal
        val oldInput = input
        closer.execute {
            runCatching { oldSignal.cancel() }
            runCatching { oldInput?.close() }
        }
    }

    // Invoked only on the controller worker; DataStore disk operations never block Compose.
    private fun updateModels(action: suspend () -> Unit) {
        try {
            runBlocking { action() }
            mutableModelError.value = null
        } catch (e: Exception) {
            mutableModelError.value = "Model list/selection could not be saved: ${e.message ?: "Storage error"}"
            // A completed import remains successful even if catalogue persistence fails.
        }
    }

    @Synchronized
    fun refreshModels() {
        if (active || cleared) return
        worker.execute { updateModels { repository.refresh() } }
    }

    override fun onCleared() {
        synchronized(this) { cleared = true }
        cancel()
        worker.shutdown()
        closer.shutdown()
    }
}

