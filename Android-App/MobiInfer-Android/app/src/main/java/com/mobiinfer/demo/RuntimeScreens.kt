package com.mobiinfer.demo

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

@Composable
internal fun ModelsScreen(store: ModelStore, state: ModelState, locked: Boolean, chat: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    var temperature by remember { mutableFloatStateOf(store.temperature) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        it?.let(store::install)
    }
    val active = state.phase == Phase.ACTIVE
    val c = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val tone by animateColorAsState(if (active) c.primaryContainer else c.surfaceContainer, tween(300), label="Model state")
    val shadow by animateDpAsState(if (active) 4.dp else 1.dp, spring(.65f,400f), label="Model elevation")
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement=Arrangement.spacedBy(16.dp)) {
        Surface(Modifier.fillMaxWidth(), shape=MaterialTheme.shapes.extraLarge, color=tone,
            contentColor=if (active) c.onPrimaryContainer else c.onSurface, shadowElevation=shadow) {
            Column(Modifier.padding(20.dp).animateContentSize(), verticalArrangement=Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    AgentMark(state.phase == Phase.BUSY, Modifier.size(44.dp))
                    Text("Qwen4-35B-A3B", style=type.headlineSmall)
                }
                Text("Hexagon NPU  ·  4,096 tokens", style=type.labelLarge)
                Text("Memory budget  ·  10,200 MB", style=type.bodySmall)
                when (state.phase) {
                    Phase.EMPTY -> {
                        Text("Choose the folder containing models and experts-htp-tiled. Importing creates a local copy. Allow space for the entire model.")
                        Button({ picker.launch(null) }) { Text("Import model") }
                    }
                    Phase.BUSY -> {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(state.message.ifBlank { "Checking local files…" })
                    }
                    Phase.READY -> {
                        Text("Stored on this device")
                        Button(store::activate) { Text("Load model") }
                        TextButton({ confirm=true }) { Text("Delete local copy", color=c.error) }
                    }
                    Phase.ACTIVE -> {
                        Text("Loaded on Hexagon NPU", style=type.titleMedium)
                        Button(chat) { Text("Open chat") }
                        OutlinedButton(store::release, enabled=!locked) { Text("Unload model") }
                        if (locked) Text("Finish the current task before unloading.",style=type.bodySmall)
                    }
                }
            }
        }
        if (state.phase != Phase.BUSY && state.message.isNotBlank()) Text(state.message, color=c.error)
        Card(shape=MaterialTheme.shapes.large) {
            Column(Modifier.padding(20.dp)) {
                Text("Generation",style=type.titleLarge)
                Spacer(Modifier.height(10.dp))
                Text("Temperature  ·  %.1f".format(temperature),style=type.titleMedium)
                Slider(temperature, { temperature=it }, valueRange=0f..1.5f, steps=14,
                    onValueChangeFinished={ store.adjustTemperature(temperature) }, enabled=!locked)
                Text("Lower values make answers more predictable. Applies to the next task.",style=type.bodySmall)
            }
        }
        if (active) Monitor(store)
    }
    if (confirm) Confirm("Delete local model copy?", "Files in the original folder will stay in place.",
        "Delete", { confirm=false }, store::delete)
}

@Composable
private fun Monitor(store: ModelStore) {
    var last by remember { mutableStateOf<InferenceStats?>(null) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, store) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                last=store.telemetry()
                delay(1500)
            }
        }
    }
    val stats = last
    Card(shape=MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text("Local inference", style=MaterialTheme.typography.titleLarge)
            if (stats == null) Text("Waiting for telemetry…")
            else {
                Text("Active requests  ·  ${stats.running}")
                if (stats.freeMb > 0) Text("Available RAM  ·  ${stats.freeMb} MB")
                if (stats.requests > 0 && stats.speed > 0) {
                    Text("%.1f tokens/s".format(stats.speed), style=MaterialTheme.typography.headlineSmall,
                        color=MaterialTheme.colorScheme.primary)
                    Text("Last response  ·  ${stats.tokens} tokens")
                } else Text("No measured generation speed yet")
            }
        }
    }
}

@Composable
internal fun TerminalScreen(agent: AgentSupervisor, chat: Conversation, dirty: Boolean) {
    var confirm by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    val output by agent.output.collectAsStateWithLifecycle()
    val scroll = rememberScrollState()
    val c = MaterialTheme.colorScheme
    val ready = chat.shellReady && !chat.stopping
    var follow by remember { mutableStateOf(true) }
    LaunchedEffect(scroll.isScrollInProgress) {
        if (!scroll.isScrollInProgress) follow = !scroll.canScrollForward
    }
    LaunchedEffect(output, scroll.maxValue) {
        if (follow && !scroll.isScrollInProgress) scroll.scrollTo(scroll.maxValue)
    }
    fun submit() {
        if (ready) {
            agent.writeLine(input)
            input=""
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal=16.dp, vertical=8.dp),
        verticalArrangement=Arrangement.spacedBy(10.dp)) {
        if (!chat.terminal) {
            Button({ confirm=true },enabled=!chat.busy && !dirty) { Text("Start Bash") }
            if (dirty) Text("Save or discard your draft before starting Bash.")
        }
        Surface(Modifier.weight(1f).fillMaxWidth(),shape=MaterialTheme.shapes.large,
            color=c.surfaceContainerHighest) {
            SelectionContainer {
                Text(output.ifBlank { "Bash  ·  /workspace/${chat.project}\nLine input only. No PTY or job control." },
                    Modifier.padding(14.dp).verticalScroll(scroll), fontFamily=FontFamily.Monospace,
                    style=MaterialTheme.typography.bodySmall)
            }
        }
        if (!chat.busy && chat.status.isNotBlank()) Text(chat.status,style=MaterialTheme.typography.bodySmall,maxLines=2)
        OutlinedTextField(input,{input=it},Modifier.fillMaxWidth(), enabled=ready, singleLine=true,
            textStyle=MaterialTheme.typography.bodyMedium.copy(fontFamily=FontFamily.Monospace),
            placeholder={ Text("Command or input") },shape=MaterialTheme.shapes.large,
            keyboardOptions=KeyboardOptions(imeAction=ImeAction.Send, autoCorrectEnabled=false),
            keyboardActions=KeyboardActions(onSend={submit()}),
            trailingIcon={ IconButton(::submit, enabled=ready) { Icon(Icons.AutoMirrored.Rounded.Send,"Enter") } })
    }
    if (confirm) Confirm("Start a trusted shell?",
        "Bash starts in /workspace/${chat.project}. Commands can access the network and change any project. Shell changes cannot be undone. Input may be visible in the log. Stop the shell before editing or running the agent.",
        "Start", {confirm=false}) { agent.openShell(chat.project) }
}
