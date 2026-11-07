package com.anurag.jack

import android.system.Os
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.anurag.jack.model.ModelRepository
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ModelRepositoryInstrumentedTest {
    @Test fun preMilestoneImportIsDiscoveredWithoutSelectionOrStoredHash() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.noBackupFilesDir, "repository-test-${UUID.randomUUID()}").apply { mkdirs() }
        val models = File(root, "models").apply { mkdirs() }
        // Reproduce the legacy importer layout: completed UUID.gguf, no catalogue metadata.
        // Synthetic bytes only; never touch the user's actual model directory.
        val existing = File(models, "6f118ac3-06dc-447b-a649-1baf1a07a864.gguf")
            .apply { writeText("legacy import fixture") }
        val originalBytes = existing.readBytes()
        File(models, "jack-import-unfinished.part").writeText("incomplete")
        val job = SupervisorJob()
        try {
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO),
                produceFile = { File(root, "model_selection.preferences_pb") })
            val repository = ModelRepository(models, store)
            val catalog = repository.refresh()
            assertEquals(1, catalog.models.size)
            assertEquals(existing.name, catalog.models.single().filename)
            assertEquals(existing.length(), catalog.models.single().bytes)
            assertNull(catalog.models.single().sha256)
            assertNull(catalog.selectedFilename)
            repository.select(existing.name)
            assertEquals(existing.canonicalFile, repository.selectedFile()?.canonicalFile)
            assertArrayEquals(originalBytes, existing.readBytes())
        } finally {
            job.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    @Test fun androidDataStoreRestoresSelectionAndRecoversDeletedFile() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.noBackupFilesDir, "repository-test-${UUID.randomUUID()}").apply { mkdirs() }
        val models = File(root, "models").apply { mkdirs() }
        val first = File(models, "first.gguf").apply { writeText("synthetic fixture") }
        val second = File(models, "second.gguf").apply { writeText("synthetic fixture") }
        val firstJob = SupervisorJob()
        try {
            val firstStore = PreferenceDataStoreFactory.create(scope = CoroutineScope(firstJob + Dispatchers.IO),
                produceFile = { File(root, "selection.preferences_pb") })
            val repository = ModelRepository(models, firstStore)
            repository.select(first.name)
            repository.select(second.name)
        } finally { firstJob.cancelAndJoin() }
        val secondJob = SupervisorJob()
        try {
            val secondStore = PreferenceDataStoreFactory.create(scope = CoroutineScope(secondJob + Dispatchers.IO),
                produceFile = { File(root, "selection.preferences_pb") })
            val restored = ModelRepository(models, secondStore)
            assertEquals(second.name, restored.refresh().selectedFilename)
            assertEquals(second.canonicalFile, restored.selectedFile()?.canonicalFile)
            assertTrue(second.delete())
            assertNull(restored.selectedFile())
            assertNull(restored.catalog.value.selectedFilename)
            assertTrue(first.exists())
        } finally {
            secondJob.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    @Test fun symbolicLinksAreExcludedOnAndroid() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.noBackupFilesDir, "repository-test-${UUID.randomUUID()}").apply { mkdirs() }
        val models = File(root, "models").apply { mkdirs() }
        val job = SupervisorJob()
        try {
            val outside = File(root, "outside.gguf").apply { writeText("synthetic fixture") }
            val link = File(models, "link.gguf")
            Os.symlink(outside.path, link.path)
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO),
                produceFile = { File(root, "selection.preferences_pb") })
            val repository = ModelRepository(models, store)
            assertTrue(repository.refresh().models.isEmpty())
            assertNull(repository.select(link.name).selectedFilename)
            assertNull(repository.selectedFile())
        } finally {
            job.cancelAndJoin()
            root.deleteRecursively()
        }
    }
}

