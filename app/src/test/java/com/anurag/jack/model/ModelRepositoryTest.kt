package com.anurag.jack.model

import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferencesSerializer
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelRepositoryTest {
    @get:Rule val folder = TemporaryFolder()
    private val models get() = File(folder.root, "models").apply { mkdirs() }
    private fun file(name: String, text: String = "fixture") = File(models, name).apply { writeText(text) }
    private fun store(job: Job = SupervisorJob()) = PreferenceDataStoreFactory.create(
        scope = CoroutineScope(job + Dispatchers.IO),
        // Android FileStorage uses renameTo, which cannot replace files on Windows.
        // Exercise real persistence with DataStore's existing portable Okio backend.
        storage = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer,
            producePath = { File(folder.root, "selection.preferences_pb").toOkioPath() })
    )
    private fun test(block: suspend (ModelRepository) -> Unit) = runBlocking {
        val job = SupervisorJob()
        try { block(ModelRepository(models, store(job))) }
        finally { job.cancelAndJoin() }
    }

    @Test fun discoversMultipleFilesWithNamesSizesAndNoInventedHashes() = test { repository ->
        file("b.gguf", "12345"); file("a.GGUF", "abc")
        val catalog = repository.refresh()
        assertEquals(listOf("a.GGUF", "b.gguf"), catalog.models.map { it.filename })
        assertEquals(listOf(3L, 5L), catalog.models.map { it.bytes })
        assertTrue(catalog.models.all { it.sha256 == null })
        assertNull(catalog.selectedFilename)
    }
    @Test fun filenamesNeverCreateProfileOrPublisherTrustAndSelectionKeepsBothFiles() = test { repository ->
        val small = file(ModelProfiles.SMALL.officialFilename)
        val large = file(ModelProfiles.LARGE.officialFilename)
        var catalog = repository.select(small.name)
        assertTrue(catalog.models.all { it.profile == null && it.metadata == null && !it.publisherVerified })
        catalog = repository.select(large.name)
        assertEquals(large.name, catalog.selectedFilename)
        assertTrue(small.exists() && large.exists())
        assertEquals(small.name, repository.select(small.name).selectedFilename)
    }
    @Test fun filtersTemporaryFilesDirectoriesAndOtherFiles() = test { repository ->
        file("jack-import-123.part"); file("model.gguf.part"); file("notes.txt")
        File(models, "directory.gguf").mkdir()
        file("complete.gguf")
        assertEquals(listOf("complete.gguf"), repository.refresh().models.map { it.filename })
    }
    @Test fun missingDirectoryIsAnEmptyCatalog() = test { repository ->
        models.delete()
        assertTrue(repository.refresh().models.isEmpty())
        assertNull(repository.selectedFile())
    }
    @Test fun selectionPersistsAcrossRealDataStoreRestart() = runBlocking {
        val model = file("chosen.gguf")
        val firstJob = SupervisorJob()
        try {
            ModelRepository(models, store(firstJob)).select(model.name)
        } finally { firstJob.cancelAndJoin() }
        val secondJob = SupervisorJob()
        try {
            val restored = ModelRepository(models, store(secondJob))
            assertEquals(model.name, restored.refresh().selectedFilename)
            assertEquals(model.canonicalFile, restored.selectedFile()?.canonicalFile)
        } finally { secondJob.cancelAndJoin() }
    }
    @Test fun deletedSelectionIsClearedWithoutChoosingAnotherFile() = test { repository ->
        val selected = file("selected.gguf"); file("other.gguf")
        repository.select(selected.name)
        assertTrue(selected.delete())
        assertNull(repository.selectedFile())
        assertNull(repository.refresh().selectedFilename)
        assertEquals(1, repository.catalog.value.models.size)
    }
    @Test fun staleSelectionRemainsClearedAfterRestart() = runBlocking {
        val selected = file("selected.gguf")
        val firstJob = SupervisorJob()
        try {
            val repo = ModelRepository(models, store(firstJob))
            repo.select(selected.name)
            selected.delete()
            assertNull(repo.selectedFile())
        } finally { firstJob.cancelAndJoin() }
        val secondJob = SupervisorJob()
        try { assertNull(ModelRepository(models, store(secondJob)).refresh().selectedFilename) }
        finally { secondJob.cancelAndJoin() }
    }
    @Test fun missingOrUnsafeSelectionIsNeverReturned() = test { repository ->
        file("exists.gguf")
        repository.select("exists.gguf")
        assertNull(repository.select("../exists.gguf").selectedFilename)
        assertNull(repository.select("missing.gguf").selectedFilename)
        assertNull(repository.selectedFile())
    }
    @Test fun userCanClearSelection() = test { repository ->
        repository.select(file("model.gguf").name)
        repository.select(null)
        assertNull(repository.selectedFile())
    }
    @Test fun importFingerprintPersistsAndIsInvalidatedAfterFileChange() = test { repository ->
        val model = file("model.gguf", "abc")
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        repository.recordImported(ImportedModel(model, 3, hash))
        assertEquals(hash, repository.refresh().models.single().sha256)
        model.appendText("changed")
        assertNull(repository.refresh().models.single().sha256)
    }
    @Test fun storedFingerprintRestoresAcrossRepositoryRecreation() = runBlocking {
        val model = file("model.gguf", "abc")
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val job = SupervisorJob()
        try {
            val preferences = store(job)
            ModelRepository(models, preferences).recordImported(ImportedModel(model, 3, hash))
            assertEquals(hash, ModelRepository(models, preferences).refresh().models.single().sha256)
        } finally { job.cancelAndJoin() }
    }
    @Test fun maliciousStoredSelectionIsCleared() = runBlocking {
        val job = SupervisorJob()
        try {
            val preferences = store(job)
            preferences.edit { it[stringPreferencesKey("selected_model_filename")] = "../outside.gguf" }
            assertNull(ModelRepository(models, preferences).selectedFile())
        } finally { job.cancelAndJoin() }
    }
    @Test fun symbolicLinksAreNotDiscoveredOrSelected() = test { repository ->
        val outside = File(folder.root, "outside.gguf").apply { writeText("outside") }
        val link = File(models, "link.gguf")
        try { Files.createSymbolicLink(link.toPath(), outside.toPath()) }
        catch (e: java.nio.file.FileSystemException) { org.junit.Assume.assumeNoException("Symlink privilege unavailable", e) }
        assertTrue(repository.refresh().models.isEmpty())
        assertNull(repository.select(link.name).selectedFilename)
    }
}

