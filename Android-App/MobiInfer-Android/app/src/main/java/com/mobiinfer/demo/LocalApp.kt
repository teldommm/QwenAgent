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
import kotlinx.coroutines.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
internal fun LocalApp(store: ModelStore, agent: AgentSupervisor) {
    val model by store.updates.collectAsStateWithLifecycle()
    val chat by agent.updates.collectAsStateWithLifecycle()
    var models by rememberSaveable { mutableStateOf(false) }
    var text by rememberSaveable { mutableStateOf("") }
    var web by remember { mutableStateOf(false) }
    var trust by remember { mutableStateOf(false) }
    var browse by remember { mutableStateOf(false) }
    var project by remember(chat.project) { mutableStateOf(chat.project) }
    var undo by remember { mutableStateOf(false) }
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
                TextButton(onClick={browse=true}) { Text("Files") }
                TextButton(onClick={reset=true},enabled=!chat.busy) { Text("New chat") }
            }
            if (models) {
                ModelsScreen(store,locked)
            } else {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text("/workspace/$project " + chat.selected.take(8),Modifier.weight(1f).padding(start=16.dp))
                    TextButton({undo=true},enabled=!chat.busy) { Text("Undo edits") }
                }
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
                if (chat.plan.isNotBlank()) Text(chat.plan,Modifier.padding(horizontal=20.dp),
                    maxLines=2,style=type.bodySmall,color=colors.primary)
                if (chat.status.isNotBlank()) Text(chat.status,Modifier.heightIn(max=160.dp).verticalScroll(rememberScrollState()).padding(horizontal=20.dp),style=type.bodySmall)
                Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(text,{text=it},Modifier.weight(1f), enabled=active && !chat.busy,
                        placeholder={Text("Describe your task")},maxLines=6,shape=RoundedCornerShape(24.dp))
                    if (chat.busy) OutlinedButton(agent::stop,enabled=!chat.stopping) { Text("Stop") }
                    else Button({
                        trust=true
                    },enabled=active && text.isNotBlank()) { Text("Send") }
                }
            }
        }
    }
    if (trust) AlertDialog(onDismissRequest={ trust=false; web=false },
        title={Text("Trust this project for one task?")},
        text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(project,{project=it},singleLine=true,enabled=chat.selected.isEmpty(),
                    label={Text("Folder relative to /workspace")})
                Text("Only open trusted projects. Shell commands can change any project and access the network. Undo covers agent text edits only.")
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(checked=web, onCheckedChange={ web=it })
                    Text("Enable search, page access and downloads for this task")
                }
                Text("Search sends queries to DuckDuckGo. Requests may include project data.", style=type.bodySmall)
            }
        },
        confirmButton={ TextButton({trust=false; agent.send(text,web,project); web=false; text=""}) { Text("Trust and run") } },
        dismissButton={ TextButton({trust=false; web=false}) { Text("Cancel") } })
    if (browse) FilesDialog(agent,chat.busy,{browse=false}) { id, dir ->
        project=dir
        agent.select(id,dir)
        browse=false
    }
    if (undo) AlertDialog(onDismissRequest={undo=false},title={Text("Undo the latest agent edits across chats?")},
        text={Text("Only files written through the agent editor are covered. Shell changes and created folders stay. Later edits are skipped.")},
        confirmButton={TextButton({undo=false; agent.undo()}) { Text("Restore") }},
        dismissButton={TextButton({undo=false}) { Text("Cancel") }})
    if (reset) AlertDialog(onDismissRequest={reset=false},title={Text("Close this chat?")},
        text={Text("This clears the conversation from the screen. Files in /workspace will stay in place.")},
        confirmButton={ TextButton({reset=false; project=""; agent.newChat()}) { Text("New chat") } },
        dismissButton={ TextButton({reset=false}) { Text("Cancel") } })
    chat.approval?.let { request ->
        AlertDialog(onDismissRequest={request.answer.complete(false)},title={Text(request.title)},
            text={SelectionContainer { Text(request.detail,Modifier.verticalScroll(rememberScrollState())) }},
            confirmButton={TextButton({request.answer.complete(true)}) {Text("Allow once")}},
            dismissButton={TextButton({request.answer.complete(false)}) {Text("Deny")}})
    }
}

@Composable
private fun FilesDialog(agent: AgentSupervisor, busy: Boolean, close: () -> Unit,
                        select: (String?,String) -> Unit) {
    val files = agent.files
    var path by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf(listOf<String>()) }
    var sessions by remember { mutableStateOf(listOf<Pair<String,String>>()) }
    var document by remember { mutableStateOf<Workspace.Document?>(null) }
    var body by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var dirty by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(folder,busy,document) {
        withContext(Dispatchers.IO) {
            entries = runCatching { files.list(folder) }.getOrDefault(emptyList())
            sessions = runCatching { agent.sessions() }.getOrDefault(emptyList())
        }
    }
    DisposableEffect(path) {
        val key = path
        onDispose { files.draft(key,false) }
    }
    fun open(name: String) {
        path = name
        message = ""
        runCatching { files.read(name) }.onSuccess {
            document=it
            body=it.text
        }.onFailure { message=it.message ?: "Cannot open" }
    }
    AlertDialog(onDismissRequest={if (!dirty && !saving) close()},
        title={Text("Workspace")},
        text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (document == null) {
                    OutlinedTextField(path,{path=it},singleLine=true,label={Text("Relative file path")})
                    TextButton({open(path)},enabled=path.isNotEmpty()) { Text("Open or create") }
                    TextButton({
                        runCatching { files.mkdir(path) }.onSuccess {
                            folder=path
                            path=""
                            message=""
                        }.onFailure { message=it.message ?: "Cannot create folder" }
                    },enabled=!busy && path.isNotEmpty()) { Text("Create folder") }
                    Text("/workspace/$folder")
                    Row {
                        TextButton({folder=folder.substringBeforeLast('/',"")}) { Text("Up") }
                        TextButton({select(null,folder)},enabled=!busy) { Text("New chat here") }
                    }
                    sessions.forEach { (id,dir) ->
                        TextButton({select(id,dir)},enabled=!busy) { Text("Resume $dir · " + id.take(8)) }
                    }
                    entries.forEach { item ->
                        val name = if (folder.isBlank()) item else "$folder/$item"
                        TextButton({
                            if (item.endsWith('/')) folder=name.dropLast(1) else open(name)
                        }) { Text(item) }
                    }
                } else {
                    Text(path)
                    OutlinedTextField(body,{ value ->
                        val changed = value != document?.text
                        runCatching { files.draft(path,changed) }.onSuccess { dirty=changed; body=value }
                            .onFailure { message="Writes paused" }
                    },readOnly=busy || saving,maxLines=12)
                    TextButton({
                        saving=true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { files.save(path,document?.version,body) }
                            }
                            saving=false
                            result.onSuccess { dirty=false; document=null; message="Saved" }
                                .onFailure { error ->
                                    message=error.message.orEmpty() + "\nDisk version:\n" +
                                        runCatching { files.read(path).text }.getOrDefault("(unavailable)")
                                }
                        }
                    },enabled=!busy && !saving && (dirty || document?.version==null)) { Text("Save") }
                    TextButton({files.draft(path,false); dirty=false; document=null; message=""},enabled=!saving) {
                        Text(if (dirty) "Discard edits" else "Back")
                    }
                }
                SelectionContainer { Text(message) }
            }
        },
        confirmButton={TextButton(close,enabled=!dirty && !saving) { Text("Close") }})
}
