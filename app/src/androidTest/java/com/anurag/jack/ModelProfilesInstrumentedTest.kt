package com.anurag.jack

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.anurag.jack.engine.*
import com.anurag.jack.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Existing files only. Never changes the real selected filename or imports/downloads a file. */
class ModelProfilesInstrumentedTest {
    @Test fun existingSelectedFileMatchesPublisherMetadataAndNativeStructure() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val repository = ModelRepository.get(app)
        val file = requireNotNull(repository.selectedFile()) { "Existing selected model required" }
        val modified = file.lastModified(); val size = file.length()
        val qualified = withContext(Dispatchers.IO) { ModelQualifier.qualify(file, { false }) }
        assertEquals(qualified.profile.publisherSha256, qualified.sha256)
        assertEquals(qualified.profile.tensors, qualified.metadata.tensors)
        val validation = withContext(Dispatchers.IO) { GgufValidator.validate(app, file) }
        assertTrue(validation.detail, validation.isValid)
        assertEquals(file.name, repository.selectedFile()?.name)
        assertEquals(size, file.length()); assertEquals(modified, file.lastModified())
    }

    @Test fun bothExistingProfilesCanLoadUnloadSwitchAndGenerateWithoutChangingRealSelection() = runBlocking<Unit> {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val repository = ModelRepository.get(app)
        val catalog = repository.refresh()
        val candidates = ModelProfiles.all.map { p -> catalog.models.firstOrNull { it.profile == p } }
        assumeTrue("Import BOTH official models manually before this qualification test", candidates.all { it != null })
        val realSelection = catalog.selectedFilename
        val directory = java.io.File(app.noBackupFilesDir, "models")
        val files = candidates.map { java.io.File(directory, requireNotNull(it).filename) }
        val before = files.map { it.length() to it.lastModified() }
        // A test-only in-memory selection feeds the coordinator. Real DataStore selection is untouched.
        var testSelection = files.first()
        val c = ModelLoadCoordinator(NativeModelEngine(app), { testSelection }, {})
        try {
            for (file in files + files.first()) {
                val done = CompletableDeferred<ModelLoadState>()
                assertTrue(c.changeSelection({ testSelection = file }) { done.complete(it) })
                assertEquals(ModelLoadState.Offline, withTimeout(30_000) { done.await() })
                assertTrue(c.chat.value.messages.isEmpty())
                val loaded = withTimeout(240_000) { c.loadAndAwait() }
                assertTrue("${file.name}: $loaded", loaded is ModelLoadState.Ready)
                val result = withTimeout(240_000) { c.generateAndAwait("Reply briefly in English.", 8) }
                assertNull(result.error)
                assertEquals("embedded", result.stats?.templateSource)
                assertTrue(requireNotNull(result.stats).promptTokens + 8 <= 2048)
            }
        } finally {
            c.close()
            withTimeout(60_000) { c.state.first { it == ModelLoadState.Offline } }
            assertEquals(realSelection, repository.refresh().selectedFilename)
            files.forEachIndexed { index, file ->
                assertEquals(before[index].first, file.length()); assertEquals(before[index].second, file.lastModified())
            }
        }
    }
}
