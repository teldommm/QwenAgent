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
        Text("Модели", style = type.displaySmall)
        Card(shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Qwen4-35B-A3B", style = type.headlineSmall)
                Text("Hexagon NPU  ·  4 096 токенов", style = type.labelLarge)
                when (state.phase) {
                    Phase.EMPTY -> {
                        Text("Выберите папку с каталогами models и experts-htp-tiled. Для локальной копии понадобится столько же свободного места, сколько занимает комплект.")
                        Button({ picker.launch(null) }) { Text("Импортировать модель") }
                    }
                    Phase.BUSY -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(state.message)
                    }
                    Phase.READY -> {
                        Text("Модель сохранена на устройстве")
                        Button(store::activate) { Text("Загрузить в память") }
                        TextButton({ confirm = true }) { Text("Удалить копию") }
                    }
                    Phase.ACTIVE -> {
                        Text("Модель загружена", color = MaterialTheme.colorScheme.primary)
                        if (locked) Text("Завершите сеанс в разделе «Агент», чтобы выгрузить модель.")
                        OutlinedButton(store::release, enabled = !locked) { Text("Выгрузить из памяти") }
                    }
                }
            }
        }
        if (state.phase != Phase.BUSY && state.message.isNotBlank())
            Text(state.message, color = MaterialTheme.colorScheme.error)
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Удалить копию модели?") },
        text = { Text("Файлы в исходной папке сохранятся.") },
        confirmButton = { TextButton({ confirm = false; store.delete() }) { Text("Удалить") } },
        dismissButton = { TextButton({ confirm = false }) { Text("Отмена") } }
    )
}
