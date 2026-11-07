package com.anurag.jack.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anurag.jack.model.*
import com.anurag.jack.engine.ModelLoadController
import com.anurag.jack.engine.ModelLoadState

@Composable
fun ModelImportPanel(controller: ModelImportController, loader: ModelLoadController) {
    val loadState by loader.state.collectAsState()
    val state by controller.state.collectAsState()
    val catalog by controller.models.collectAsState()
    val modelError by controller.modelError.collectAsState()
    var choosingModel by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(controller::importDocument)
    }
    val importing = state is ImportState.Copying || state is ImportState.Cancelling
    val busy = importing || loadState is ModelLoadState.Loading || loadState is ModelLoadState.Generating
    val importBusy = busy || loadState is ModelLoadState.Ready
    val keyboardOpen = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !importBusy) { Text("Import .gguf") }
            Box {
                TextButton(onClick = { controller.refreshModels(); choosingModel = true }, enabled = !busy) {
                    Text("Select model")
                }
                DropdownMenu(expanded = choosingModel, onDismissRequest = { choosingModel = false }, modifier = Modifier.heightIn(max = 280.dp)) {
                    DropdownMenuItem(text = { Text("No model selected") }, onClick = {
                        loader.selectModel(null)
                        choosingModel = false
                    })
                    catalog.models.forEach { model ->
                        DropdownMenuItem(text = {
                            Text((if (model.filename == catalog.selectedFilename) "Selected: " else "") +
                                "${model.profile?.name ?: "Unidentified GGUF"} · ${model.profile?.quantization ?: "unchecked"}\n${model.filename}\n${model.bytes / 1024} KiB", fontSize = 11.sp)
                        }, onClick = {
                            loader.selectModel(model.filename)
                            choosingModel = false
                        })
                    }
                }
            }
            if (importing) TextButton(onClick = controller::cancel, enabled = state !is ImportState.Cancelling) { Text("Cancel") }
            else when (loadState) {
                is ModelLoadState.Loading -> TextButton(onClick = { loader.coordinator.cancel() }) { Text("Cancel load") }
                is ModelLoadState.Generating -> TextButton(onClick = { loader.coordinator.stop() }) { Text("Stop") }
                is ModelLoadState.Ready -> TextButton(onClick = { loader.coordinator.unload() }) { Text("Unload") }
                else -> TextButton(onClick = { loader.coordinator.load() }, enabled = catalog.selectedFilename != null) { Text("Load") }
            }
        }
        val selected = catalog.models.firstOrNull { it.filename == catalog.selectedFilename }
        Text(if (selected == null) "${catalog.models.size} imported model(s) · none selected"
            else "Selected: ${selected.profile?.name ?: "Unidentified GGUF"} · ${selected.profile?.quantization ?: "unchecked"}\n${selected.filename}\n${selected.bytes / 1024} KiB · selection retained",
            fontSize = 11.sp, maxLines = if (keyboardOpen) 1 else 3, overflow = TextOverflow.Ellipsis)
        if (selected != null && !keyboardOpen) Text(selected.sha256?.let { "Stored SHA-256: $it (fingerprint only)" }
            ?: "SHA-256 unavailable for this existing file", fontSize = 10.sp)
        if (selected != null && !keyboardOpen) {
            Text(if (selected.publisherVerified) "Publisher SHA and metadata matched when checked; current bytes rechecked on Load."
                else "Compatibility and publisher bytes checked on Load; filename alone is not trusted.", fontSize = 10.sp)
            selected.profile?.let { profile -> Text("${profile.license}\nCPU · context ${profile.config.context} · select another model to unload and clear this conversation; then Load.", fontSize = 10.sp) }
        }
        when (val loading = loadState) {
            is ModelLoadState.Loading -> {
                loading.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
                    ?: LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(loading.phase, fontSize = 11.sp)
            }
            is ModelLoadState.Ready -> Text("Ready: ${loading.filename}\nModel + context loaded. Local inference is available.", fontSize = 11.sp)
            is ModelLoadState.Error -> Text("${loading.code}: ${loading.detail}", color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
            is ModelLoadState.Generating -> Text("Generating on device…", fontSize = 11.sp)
            ModelLoadState.Offline -> Unit
        }
        modelError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 11.sp) }
        when (val current = state) {
            is ImportState.Copying -> {
                // Provider length is advisory; bytes are always enforced by the copy loop.
                val total = current.total
                if (total != null && total > 0) LinearProgressIndicator(progress = { (current.bytes.toFloat() / total).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Copying ${current.bytes / 1024} KiB" + (total?.let { " / ${it / 1024} KiB" } ?: ""), fontSize = 11.sp)
            }
            ImportState.Cancelling -> Text("Cancelling import…", fontSize = 11.sp)
            ImportState.Cancelled -> Text("Import cancelled. Temporary file removed.", fontSize = 11.sp)
            is ImportState.Error -> Text("${current.code}: ${current.detail}", color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
            is ImportState.Success -> {
                Text("File imported · ${current.model.bytes / 1024} KiB\nImport complete. Select and load the model to start chatting.", fontSize = 11.sp)
                Text("SHA-256: ${current.model.sha256}\nFingerprint calculated; source not verified.", fontSize = 10.sp)
            }
            ImportState.Idle -> Unit
        }
    }
}



