package com.mobiinfer.demo

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun LocalApp(store: ModelStore, agent: AgentSupervisor) {
    val model by store.updates.collectAsStateWithLifecycle()
    val chat by agent.updates.collectAsStateWithLifecycle()
    var models by rememberSaveable { mutableStateOf(false) }
    var text by rememberSaveable { mutableStateOf("") }
    var web by remember { mutableStateOf(false) }
    var trust by remember { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    val active = model.phase == Phase.ACTIVE
    val locked = chat.busy || chat.connected
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal=20.dp, vertical=8.dp),
                horizontalArrangement=Arrangement.SpaceBetween, verticalAlignment=Alignment.CenterVertically) {
                TextButton(onClick={ models=false }) {
                    Text("Agent", color=if (!models) colors.primary else colors.onSurfaceVariant)
                }
                TextButton(onClick={ models=true }) {
                    Text("Models", color=if (models) colors.primary else colors.onSurfaceVariant)
                }
                TextButton(onClick={reset=true},enabled=!chat.busy && chat.turns.isNotEmpty()) { Text("New chat") }
            }
            if (models) {
                ModelsScreen(store,locked)
            } else {
                if (chat.turns.isEmpty()) {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement=Arrangement.spacedBy(14.dp)) {
                        Text("Local Agent",style=type.displaySmall)
                        Text(if (active) "Qwen4-35B-A3B  ·  /workspace"
                            else "Load a model to start working on a project.",style=type.bodyLarge)
                        if (!active) Button({ models=true }) { Text("Open models") }
                    }
                } else {
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(),state=list,
                        contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        items(chat.turns) { turn ->
                            if (turn.text.isNotEmpty()) Row(Modifier.fillMaxWidth(),
                                horizontalArrangement=if (turn.user) Arrangement.End else Arrangement.Start) {
                                Surface(shape=RoundedCornerShape(20.dp),
                                    color=if(turn.user) colors.secondaryContainer else colors.surfaceContainer) {
                                    SelectionContainer { Text(turn.text, Modifier.padding(16.dp)) }
                                }
                            }
                        }
                    }
                    LaunchedEffect(chat.turns.size) { list.scrollToItem(chat.turns.lastIndex) }
                }
                if (chat.status.isNotBlank()) Text(chat.status,Modifier.padding(horizontal=20.dp),style=type.bodySmall)
                Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(text,{text=it},Modifier.weight(1f), enabled=active && !chat.busy,
                        placeholder={Text("Describe your task")},maxLines=6,shape=RoundedCornerShape(24.dp))
                    if (chat.busy) OutlinedButton(agent::stop,enabled=!chat.stopping) { Text("Stop") }
                    else Button({
                        if (chat.connected) { agent.send(text); text="" } else trust=true
                    },enabled=active && text.isNotBlank()) { Text("Send") }
                }
            }
        }
    }
    if (trust) AlertDialog(onDismissRequest={ trust=false; web=false },
        title={Text("Start a session in /workspace?")},
        text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Only open trusted projects. Commands can change files across /workspace and use the network with the app’s permissions.")
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(checked=web, onCheckedChange={ web=it })
                    Text("Enable web search and page access for this session")
                }
                Text("Web tools require a network connection. Requests may include project data.", style=type.bodySmall)
            }
        },
        confirmButton={ TextButton({trust=false; agent.send(text, web); web=false; text=""}) { Text("Start session") } },
        dismissButton={ TextButton({trust=false; web=false}) { Text("Cancel") } })
    if (reset) AlertDialog(onDismissRequest={reset=false},title={Text("Close this chat?")},
        text={Text("This clears the conversation from the screen. Files in /workspace will stay in place.")},
        confirmButton={ TextButton({reset=false; agent.newChat()}) { Text("New chat") } },
        dismissButton={ TextButton({reset=false}) { Text("Cancel") } })
    chat.approval?.let { request ->
        AlertDialog(onDismissRequest={request.answer.complete(false)},title={Text(request.title)},
            text={SelectionContainer { Text(request.detail,Modifier.verticalScroll(rememberScrollState())) }},
            confirmButton={TextButton({request.answer.complete(true)}) {Text("Allow once")}},
            dismissButton={TextButton({request.answer.complete(false)}) {Text("Deny")}})
    }
}
