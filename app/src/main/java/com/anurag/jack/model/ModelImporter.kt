package com.anurag.jack.model

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

const val MAX_MODEL_BYTES = 2L * 1024 * 1024 * 1024
const val STORAGE_RESERVE_BYTES = 512L * 1024 * 1024

enum class ImportError { TOO_LARGE, LOW_STORAGE, EMPTY_FILE, SIZE_MISMATCH, INVALID_SELECTION, ACCESS, IO, CLEANUP }
class ImportFailure(val code: ImportError, message: String) : IOException(message)
class ImportCancelled : IOException("Import cancelled")
data class ImportedModel(val file: File, val bytes: Long, val sha256: String)

/** Bounded streaming copy. Completion means copied, not GGUF/native validation. */
class ModelImporter(
    private val directory: File,
    private val availableBytes: () -> Long,
    private val maxBytes: Long = MAX_MODEL_BYTES,
    private val reserveBytes: Long = STORAGE_RESERVE_BYTES,
    private val complete: (File, File) -> Unit = { source, target ->
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        Unit
    }
) {
    fun cleanupIncomplete() {
        if (!directory.exists()) return
        val files = directory.listFiles() ?: throw IOException("Cannot inspect model storage")
        files.filter { it.name.startsWith("jack-import-") && it.name.endsWith(".part") }.forEach {
            if (!it.delete()) throw ImportFailure(ImportError.CLEANUP, "Could not remove an incomplete import")
        }
    }

    fun copy(
        input: InputStream,
        expectedBytes: Long?,
        cancelled: () -> Boolean,
        progress: (Long, Long?) -> Unit
    ): ImportedModel {
        fun checkCancelled() { if (cancelled()) throw ImportCancelled() }
        fun checkSpace(needed: Long) {
            val available = availableBytes()
            if (available < reserveBytes || needed > available - reserveBytes)
                throw ImportFailure(ImportError.LOW_STORAGE, "Not enough free space; keep 512 MiB available")
        }
        checkCancelled()
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create private model storage")
        val expected = expectedBytes?.takeIf { it >= 0 }
        if (expected != null && expected > maxBytes) throw ImportFailure(ImportError.TOO_LARGE, "File exceeds the 2 GiB limit")
        checkSpace(expected ?: maxBytes)
        val temporary = File.createTempFile("jack-import-", ".part", directory)
        try {
            var count = 0L
            val digest = MessageDigest.getInstance("SHA-256")
            progress(0, expected)
            FileOutputStream(temporary).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkCancelled()
                    val read = input.read(buffer)
                    checkCancelled()
                    if (read < 0) break
                    if (read == 0) continue
                    if (read.toLong() > maxBytes - count) throw ImportFailure(ImportError.TOO_LARGE, "File exceeds the 2 GiB limit")
                    checkSpace(maxOf(read.toLong(), (expected ?: 0L) - count))
                    output.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    count += read
                    progress(count, expected)
                }
                if (count == 0L) throw ImportFailure(ImportError.EMPTY_FILE, "The selected file is empty")
                if (expected != null && count != expected) throw ImportFailure(ImportError.SIZE_MISMATCH, "File size changed or the provider returned an incomplete file")
                checkCancelled()
                checkSpace(0)
                output.flush()
                output.fd.sync()
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            checkCancelled()
            // Commit boundary: cancellation arriving after this point may complete successfully.
            val target = File(directory, "${UUID.randomUUID()}.gguf")
            complete(temporary, target)
            return ImportedModel(target, count, hash)
        } finally {
            if (temporary.exists() && !temporary.delete())
                throw ImportFailure(ImportError.CLEANUP, "Incomplete file could not be removed; retry cleanup on next launch")
        }
    }
}
