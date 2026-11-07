package com.anurag.jack

import android.os.Bundle
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.anurag.jack.engine.ModelLoadController
import androidx.lifecycle.ViewModelProvider
import com.anurag.jack.model.ModelImportController
import com.anurag.jack.ui.ModelImportPanel
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import com.anurag.jack.ui.JackScreen
import com.anurag.jack.ui.theme.JACKTheme

class MainActivity : ComponentActivity() {
    private lateinit var modelLoad: ModelLoadController
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        val modelImport = ViewModelProvider(this)[ModelImportController::class.java]
        modelLoad = ViewModelProvider(this)[ModelLoadController::class.java]
        setContent {
            val loadState by modelLoad.state.collectAsState()
            val chat by modelLoad.coordinator.chat.collectAsState()
            JACKTheme {
                JackScreen(importPanel = { ModelImportPanel(modelImport, modelLoad) }, modelState = loadState,
                    chat = chat, onSend = modelLoad.coordinator::send, onStop = modelLoad.coordinator::stop)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Keep the session through rotation; cancel/unload when leaving the foreground.
        if (!isChangingConfigurations) modelLoad.coordinator.unload()
    }
}





