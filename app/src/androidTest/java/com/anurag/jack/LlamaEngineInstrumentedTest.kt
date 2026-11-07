package com.anurag.jack

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.anurag.jack.engine.*
import com.anurag.jack.model.GgufValidator
import com.anurag.jack.model.ModelRepository
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test

/** Opts into the user's EXISTING selected model; never imports, deletes or changes selection. */
class LlamaEngineInstrumentedTest {
    @Test fun selectedModelCreatesContextUnloadsAndReloads() = runBlocking<Unit> {
        val application = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val repository = ModelRepository.get(application)
        val selected = repository.selectedFile()
        assumeNotNull("An existing selected private GGUF is required", selected)
        val file = requireNotNull(selected)
        val beforeBytes = file.length()
        val beforeModified = file.lastModified()
        val controller = ModelLoadController(application)
        try {
            val first = withTimeout(120_000) { controller.coordinator.loadAndAwait() }
            assertTrue("Expected Ready, got $first", first is ModelLoadState.Ready)
            assertEquals(file.name, (first as ModelLoadState.Ready).filename)
            controller.coordinator.unload()
            withTimeout(30_000) { controller.state.first { it == ModelLoadState.Offline } }
            val second = withTimeout(120_000) { controller.coordinator.loadAndAwait() }
            assertTrue("Reload failed: $second", second is ModelLoadState.Ready)
        } finally {
            controller.coordinator.close()
            withTimeout(30_000) { controller.state.first { it == ModelLoadState.Offline } }
        }
        assertEquals(file.name, repository.selectedFile()?.name)
        assertEquals(beforeBytes, file.length())
        assertEquals(beforeModified, file.lastModified())
    }

    @Test fun nativeCancellationReturnsOfflineWithoutChangingSelection() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repository = ModelRepository.get(context)
        val selected = repository.selectedFile()
        assumeNotNull("An existing selected private GGUF is required", selected)
        val native = NativeModelEngine(context)
        val cancelledEngine = object : ModelEngine {
            override fun load(file: File, cancelled: () -> Boolean, progress: (Float) -> Unit) {
                native.load(file, { true }, progress) // Deterministic cancellation in the first JNI progress callback.
            }
            override fun unload() = native.unload()
            override fun query() = native.query()
        }
        val coordinator = ModelLoadCoordinator(cancelledEngine,
            { runBlocking { repository.selectedFile() } }, {
                val validation = GgufValidator.validate(context, it)
                assertTrue(validation.detail, validation.isValid)
            })
        try {
            assertEquals(ModelLoadState.Offline, withTimeout(30_000) { coordinator.loadAndAwait() })
            assertEquals(selected?.name, repository.selectedFile()?.name)
        } finally { coordinator.close() }
    }
}
