package com.anurag.jack.model

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelImporterTest {
    @get:Rule val folder = TemporaryFolder()
    private fun directory() = File(folder.root, "models")
    private fun importer(max: Long = 16, free: () -> Long = { 1000 }, complete: ((File, File) -> Unit)? = null): ModelImporter {
        return if (complete == null) ModelImporter(directory(), free, max, 10)
        else ModelImporter(directory(), free, max, 10, complete)
    }
    private fun noParts() = assertTrue(directory().listFiles().orEmpty().none { it.extension == "part" })
    private fun failure(code: ImportError, block: () -> Unit) {
        try { block(); fail("Expected $code") } catch (e: ImportFailure) { assertEquals(code, e.code) }
        noParts()
    }

    @Test fun hashesAndAtomicallyCompletesWithoutReplacingPreviousFile() {
        directory().mkdirs()
        val previous = File(directory(), "previous.gguf").apply { writeText("previous") }
        val result = importer().copy(ByteArrayInputStream("abc".toByteArray()), 3, { false }) { _, _ -> }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", result.sha256)
        assertEquals("abc", result.file.readText())
        assertEquals(3L, result.bytes)
        assertEquals("previous", previous.readText())
        noParts()
    }
    @Test fun acceptsExactLimitAndReportsProgress() {
        val progress = mutableListOf<Long>()
        val result = importer(max = 3).copy(ByteArrayInputStream(byteArrayOf(1, 2, 3)), 3, { false }) { n, _ -> progress += n }
        assertEquals(3L, result.bytes)
        assertEquals(listOf(0L, 3L), progress)
        noParts()
    }
    @Test fun enforcesActualLimitEvenWithUnderreportedSize() {
        failure(ImportError.TOO_LARGE) { importer(max = 2).copy(ByteArrayInputStream(byteArrayOf(1, 2, 3)), 1, { false }) { _, _ -> } }
    }
    @Test fun rejectsOversizedDeclaredSizeBeforeReading() {
        failure(ImportError.TOO_LARGE) { importer(max = 2).copy(object : InputStream() { override fun read(): Int = error("Must not read") }, 3, { false }) { _, _ -> } }
    }
    @Test fun unknownLengthStillHasActualLimit() {
        failure(ImportError.TOO_LARGE) { importer(max = 2).copy(ByteArrayInputStream(byteArrayOf(1, 2, 3)), null, { false }) { _, _ -> } }
    }
    @Test fun cancellationAfterPartialCopyCleansUp() {
        var cancelled = false
        try {
            importer().copy(ByteArrayInputStream(byteArrayOf(1, 2)), null, { cancelled }) { n, _ -> if (n > 0) cancelled = true }
            fail("Expected cancellation")
        } catch (_: ImportCancelled) { noParts() }
        assertTrue(directory().listFiles().orEmpty().isEmpty())
    }
    @Test fun insufficientStorageFailsBeforeRead() {
        failure(ImportError.LOW_STORAGE) { importer(free = { 12 }).copy(ByteArrayInputStream(byteArrayOf(1, 2, 3)), 3, { false }) { _, _ -> } }
    }
    @Test fun storageDropDuringCopyCleansUp() {
        var checks = 0
        failure(ImportError.LOW_STORAGE) { importer(free = { if (checks++ == 0) 1000 else 10 }).copy(ByteArrayInputStream(byteArrayOf(1)), 1, { false }) { _, _ -> } }
    }
    @Test fun rejectsEmptyAndTruncatedFiles() {
        failure(ImportError.EMPTY_FILE) { importer().copy(ByteArrayInputStream(byteArrayOf()), null, { false }) { _, _ -> } }
        failure(ImportError.SIZE_MISMATCH) { importer().copy(ByteArrayInputStream(byteArrayOf(1)), 2, { false }) { _, _ -> } }
    }
    @Test fun readFailureRemovesTemporaryFile() {
        try {
            importer().copy(object : InputStream() { override fun read(): Int = throw IOException("Provider disconnected") }, null, { false }) { _, _ -> }
            fail("Expected read failure")
        } catch (_: IOException) { noParts() }
    }
    @Test fun renameFailureDoesNotPublishFile() {
        try {
            importer(complete = { _, _ -> throw IOException("Rename failed") }).copy(ByteArrayInputStream(byteArrayOf(1)), 1, { false }) { _, _ -> }
            fail("Expected rename failure")
        } catch (_: IOException) { noParts() }
        assertTrue(directory().listFiles().orEmpty().isEmpty())
    }
    @Test fun startupCleanupPreservesCompletedFiles() {
        directory().mkdirs()
        File(directory(), "jack-import-old.part").writeText("partial")
        val complete = File(directory(), "keep.gguf").apply { writeText("keep") }
        importer().cleanupIncomplete()
        assertTrue(complete.exists())
        noParts()
    }
    @Test fun productionLimitsUseLongByteCounts() {
        assertEquals(2147483648L, MAX_MODEL_BYTES)
        assertEquals(536870912L, STORAGE_RESERVE_BYTES)
    }
}
