package com.anurag.jack.model

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class StoredModel(val filename: String, val bytes: Long, val sha256: String?,
    val metadata: ModelMetadata? = null, val publisherVerified: Boolean = false) {
    // A reference match is distinct from a fresh verification of current bytes.
    val profile get() = ModelProfiles.identify(bytes, sha256)
}
data class ModelCatalog(val models: List<StoredModel> = emptyList(), val selectedFilename: String? = null)

/** Discovery/selection only. A selected file is not loaded, validated or trusted. */
class ModelRepository(
    private val directory: File,
    private val preferences: DataStore<Preferences>
) {
    private val lock = Mutex()
    private val mutableCatalog = MutableStateFlow(ModelCatalog())
    val catalog = mutableCatalog.asStateFlow()

    private fun completedFile(name: String): File? {
        if (name.isBlank() || '/' in name || '\\' in name || !name.endsWith(".gguf", true)) return null
        val candidate = File(directory, name)
        if (Files.isSymbolicLink(candidate.toPath()) || !candidate.isFile ||
            candidate.canonicalFile.parentFile != directory.canonicalFile) return null
        return candidate
    }

    private suspend fun scan(): ModelCatalog {
        val files = if (!directory.exists()) emptyList() else {
            if (!directory.isDirectory) throw IOException("Model storage is not a directory")
            (directory.listFiles() ?: throw IOException("Cannot list model storage"))
                .mapNotNull { completedFile(it.name) }.sortedBy { it.name }
        }
        val prefs = preferences.data.first()
        val selected = prefs[SELECTED]?.takeIf { name -> files.any { it.name == name } }
        if (selected == null && prefs[SELECTED] != null) preferences.edit { it.remove(SELECTED) }
        val result = ModelCatalog(files.map { file ->
            // Invalidate stale fingerprints if the file's observed size/mtime changes.
            val hash = prefs[hashKey(file.name)]?.takeIf {
                SHA256.matches(it) && prefs[sizeKey(file.name)] == file.length() &&
                    prefs[modifiedKey(file.name)] == file.lastModified()
            }
            val metadata = ModelMetadata.decode(prefs[metadataKey(file.name)])?.takeIf {
                hash != null && it.profileId == ModelProfiles.identify(file.length(), hash)?.id
            }
            StoredModel(file.name, file.length(), hash, metadata,
                metadata != null && hash != null && prefs[verifiedKey(file.name)] == hash)
        }, selected)
        mutableCatalog.value = result
        return result
    }

    suspend fun refresh(): ModelCatalog = withContext(Dispatchers.IO) { lock.withLock { scan() } }

    /** Invalid/deleted selections clear the previous selection; never pick a substitute. */
    suspend fun select(filename: String?): ModelCatalog = withContext(Dispatchers.IO) {
        lock.withLock {
            val name = filename?.takeIf { completedFile(it) != null }
            preferences.edit { if (name == null) it.remove(SELECTED) else it[SELECTED] = name }
            scan()
        }
    }

    /** Rechecks disk on every call; callers must still handle deletion after this returns. */
    suspend fun selectedFile(): File? = withContext(Dispatchers.IO) {
        lock.withLock {
            val name = scan().selectedFilename ?: return@withLock null
            val file = completedFile(name)
            if (file == null) {
                preferences.edit { it.remove(SELECTED) }
                mutableCatalog.value = mutableCatalog.value.copy(selectedFilename = null)
            }
            file
        }
    }

    /** Records the importer's calculated fingerprint, without claiming source verification. */
    suspend fun recordImported(model: ImportedModel): ModelCatalog = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = completedFile(model.file.name) ?: throw IOException("Imported model no longer exists")
            if (file.canonicalFile != model.file.canonicalFile || file.length() != model.bytes ||
                !SHA256.matches(model.sha256)) throw IOException("Import metadata does not match the private file")
            preferences.edit {
                it[hashKey(file.name)] = model.sha256.lowercase()
                it[sizeKey(file.name)] = model.bytes
                it[modifiedKey(file.name)] = file.lastModified()
            }
            scan()
        }
    }

    /** Separate observed metadata and publisher-byte verification from import fingerprints. */
    suspend fun recordQualified(file: File, result: QualifiedModel): ModelCatalog = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = completedFile(file.name) ?: throw IOException("Model no longer exists")
            if (current.canonicalFile != file.canonicalFile || current.length() != result.profile.bytes ||
                ModelProfiles.identify(current.length(), result.sha256) != result.profile || result.metadata.profileId != result.profile.id)
                throw IOException("Qualification does not match private model")
            preferences.edit {
                it[hashKey(file.name)] = result.sha256
                it[sizeKey(file.name)] = current.length()
                it[modifiedKey(file.name)] = current.lastModified()
                it[metadataKey(file.name)] = result.metadata.encode()
                it[verifiedKey(file.name)] = result.sha256
            }
            scan()
        }
    }

    companion object {
        private val SELECTED = stringPreferencesKey("selected_model_filename")
        private val SHA256 = Regex("[0-9a-fA-F]{64}")
        private fun hashKey(name: String) = stringPreferencesKey("sha256:$name")
        private fun sizeKey(name: String) = longPreferencesKey("bytes:$name")
        private fun modifiedKey(name: String) = longPreferencesKey("modified:$name")
        private fun metadataKey(name: String) = stringPreferencesKey("observed_metadata:$name")
        private fun verifiedKey(name: String) = stringPreferencesKey("publisher_verified_sha256:$name")
        @Volatile private var instance: ModelRepository? = null

        // One process-wide DataStore instance, independent of Activity/ViewModel recreation.
        fun get(context: Context): ModelRepository = instance ?: synchronized(this) {
            instance ?: run {
                val root = context.applicationContext.noBackupFilesDir
                val store = PreferenceDataStoreFactory.create(
                    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                    produceFile = { File(root, "model_selection.preferences_pb") }
                )
                ModelRepository(File(root, "models"), store).also { instance = it }
            }
        }
    }
}
