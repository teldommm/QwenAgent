package com.mobiinfer.demo

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val store = (application as LocalAgent).models
        val agent = (application as LocalAgent).agent
        setContent {
            val scheme = if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xFFBFC2FF))
                else lightColorScheme(primary = Color(0xFF50559A))
            MaterialTheme(colorScheme = scheme) {
                LocalApp(store, agent)
            }
        }
    }
}

@Composable
internal fun ModelsScreen(store: ModelStore, locked: Boolean) {
    val state by store.updates.collectAsStateWithLifecycle()
    var confirm by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        it?.let(store::install)
    }
    val type = MaterialTheme.typography
    Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Spacer(Modifier.height(16.dp))
        Text("Models", style = type.displaySmall)
        Card(shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Qwen4-35B-A3B", style = type.headlineSmall)
                Text("Hexagon NPU  ·  4,096 tokens", style = type.labelLarge)
                when (state.phase) {
                    Phase.EMPTY -> {
                        Text("Choose the folder containing models and experts-htp-tiled. Importing creates a local copy, so you need enough free space for the entire model.")
                        Button({ picker.launch(null) }) { Text("Import model") }
                    }
                    Phase.BUSY -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(state.message)
                    }
                    Phase.READY -> {
                        Text("Model stored on this device")
                        Button(store::activate) { Text("Load model") }
                        TextButton({ confirm = true }) { Text("Delete local copy") }
                    }
                    Phase.ACTIVE -> {
                        Text("Model loaded", color = MaterialTheme.colorScheme.primary)
                        if (locked) Text("Close the current chat in Agent before unloading the model.")
                        OutlinedButton(store::release, enabled = !locked) { Text("Unload model") }
                    }
                }
            }
        }
        if (state.phase != Phase.BUSY && state.message.isNotBlank())
            Text(state.message, color = MaterialTheme.colorScheme.error)
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Delete local model copy?") },
        text = { Text("Files in the original folder will stay in place.") },
        confirmButton = { TextButton({ confirm = false; store.delete() }) { Text("Delete") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Cancel") } }
    )
}
