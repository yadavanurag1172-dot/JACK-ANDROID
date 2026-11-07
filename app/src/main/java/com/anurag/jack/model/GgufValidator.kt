package com.anurag.jack.model

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.File

/** Structure only: no weight-value, inference, memory-fit or provenance guarantee. Call off the UI thread. */
object GgufValidator {
    enum class Code { VALID, PRIVATE_FILE_REQUIRED, IO, HEADER, VERSION, LIMIT, METADATA, ARCHITECTURE, SPLIT, VOCABULARY_ONLY, TENSOR, TRUNCATED, NATIVE_ERROR }
    data class Result(val code: Code, val detail: String) {
        val isValid: Boolean get() = code == Code.VALID
    }

    fun validate(context: Context, file: File): Result {
        return try {
            val models = File(context.noBackupFilesDir, "models").canonicalFile
            val canonical = file.canonicalFile
            if (canonical.parentFile != models || java.nio.file.Files.isSymbolicLink(file.toPath()) ||
                !canonical.isFile || !canonical.name.endsWith(".gguf", true)) {
                Result(Code.PRIVATE_FILE_REQUIRED, "Select a completed file in JACK private model storage")
            } else {
                ParcelFileDescriptor.open(canonical, ParcelFileDescriptor.MODE_READ_ONLY).use {
                    val parts = Bridge.validateFd(it.fd).split('|', limit = 2)
                    val code = Code.entries.firstOrNull { code -> code.name == parts[0] } ?: Code.NATIVE_ERROR
                    Result(code, parts.getOrElse(1) { "Invalid native response" })
                }
            }
        } catch (_: LinkageError) {
            Result(Code.NATIVE_ERROR, "Native validator unavailable")
        } catch (_: SecurityException) {
            Result(Code.IO, "Private file access denied")
        } catch (_: java.io.IOException) {
            Result(Code.IO, "Cannot open private model file")
        }
    }

    private object Bridge {
        init { System.loadLibrary("jack_native") }
        external fun validateFd(fd: Int): String
    }
}

