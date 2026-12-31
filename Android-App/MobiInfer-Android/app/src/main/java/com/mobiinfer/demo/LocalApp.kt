package com.mobiinfer.demo

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.List
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal enum class Page(val title: String, val label: String = title) {
    Agent("Agent"), Workspace("Workspace", "Files"), Editor("Editor"), Terminal("Terminal"), Models("Models")
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
internal fun LocalApp(store: ModelStore, agent: AgentSupervisor, editor: EditorState, appearance: () -> Unit) {
    val model by store.updates.collectAsStateWithLifecycle()
    val chat by agent.updates.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf(Page.Agent) }
    var text by rememberSaveable { mutableStateOf("") }
    var trust by remember { mutableStateOf(false) }
    var undo by remember { mutableStateOf<String?>(null) }
    var reset by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(false) }
    var leave by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val holder = rememberSaveableStateHolder()
    fun go(next: Page) {
        focus.clearFocus()
        page = next
    }
    BackHandler(page != Page.Agent || editor.dirty) {
        if (page != Page.Agent) go(Page.Agent) else leave = true
    }
    val ime = WindowInsets.isImeVisible
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.safeDrawingPadding().imePadding()) {
            if (!ime) {
                Row(Modifier.fillMaxWidth().padding(start=20.dp, end=8.dp, top=6.dp, bottom=6.dp),
                    verticalAlignment=Alignment.CenterVertically) {
                    AnimatedContent(page, Modifier.weight(1f), label="Heading") {
                        Text(it.title, style=MaterialTheme.typography.headlineMedium)
                    }
                    if (page == Page.Agent) {
                        IconButton({ progress=true }) { Icon(Icons.AutoMirrored.Rounded.List, "Plan and tools") }
                        IconButton({ reset=true }, enabled=!chat.busy) { Icon(Icons.Rounded.Add, "New chat") }
                    }
                    IconButton(appearance) { Icon(Icons.Rounded.Settings, "Appearance") }
                }
            }
            AnimatedContent(page, Modifier.weight(1f).fillMaxWidth(), transitionSpec={ pageMotion() },
                label="Section") { section ->
                holder.SaveableStateProvider(section.name) {
                    when (section) {
                        Page.Agent -> ChatScreen(store, chat, model, text, { text=it }, {
                            focus.clearFocus()
                            trust=true
                        }, { go(Page.Workspace) }, { go(Page.Models) })
                        Page.Workspace -> WorkspaceScreen(agent, chat, editor, { undo=it }, {
                            go(Page.Editor)
                        }) { id, dir ->
                            agent.select(id, dir)
                            text=""
                            go(Page.Agent)
                        }
                        Page.Editor -> EditorScreen(editor, chat.busy) { go(Page.Workspace) }
                        Page.Terminal -> TerminalScreen(agent, chat, editor.dirty)
                        Page.Models -> ModelsScreen(store, model, chat.busy || chat.connected || chat.recovery) { go(Page.Agent) }
                    }
                }
            }
            if (chat.recovery) {
                TextButton({ go(Page.Models) },Modifier.fillMaxWidth()) {
                    Text("Восстановление · сохраните диагностику, перезагрузите устройство и проверьте историю файлов.")
                }
            }
            if (chat.busy || (page == Page.Agent && chat.status.isNotBlank())) {
                TaskBar(chat, { if (chat.terminal) go(Page.Terminal) else progress=true }, agent::stop)
            }
            if (!ime) NavigationBar(windowInsets=WindowInsets(0), tonalElevation=0.dp) {
                Page.entries.forEach { destination ->
                    val selected = page == destination
                    NavigationBarItem(selected, { go(destination) }, icon={
                        BadgedBox(badge={
                            if (destination == Page.Editor && editor.dirty) Badge()
                        }) { PageIcon(destination, selected) }
                    }, label={ Text(destination.label, maxLines=1, overflow=TextOverflow.Ellipsis) })
                }
            }
        }
    }
    val recoveryText = chat.resumeDraft
    if (!chat.busy && !chat.recovery && recoveryText != null && page == Page.Agent) {
        Confirm("Не удалось восстановить сеанс", "Открыть новый чат с черновиком задачи? Сначала проверьте историю изменений. Команды не будут повторены автоматически.",
            "Создать черновик",{ agent.dismissResume() }) {
            text=recoveryText
            agent.select(null,chat.project)
        }
    }
    if (trust) TrustDialog(chat, editor.dirty, { trust=false }) { web, project ->
        if (agent.send(text, web, project)) text=""
        trust=false
    }
    undo?.let { id ->
        Confirm("Откатить выбранную операцию?", Workspace.SCOPE + " Более поздние изменения останутся на месте.",
            "Откатить", { undo=null }) { agent.undo(id) }
    }
    if (reset) Confirm("Close this chat?", "The conversation and unsent prompt will be cleared. Files in /workspace stay in place.",
        "New chat", { reset=false }) { text=""; agent.newChat() }
    if (leave) Confirm("Unsaved changes", "Save or discard your draft before leaving.", "Open editor", { leave=false }) { go(Page.Editor) }
    if (progress && chat.approval == null) ActivityDialog(chat, { progress=false }, agent::stop)
    chat.approval?.let { request ->
        AlertDialog(onDismissRequest={request.answer.complete(false)}, title={Text(request.title)},
            text={SelectionContainer { Text(request.detail,Modifier.verticalScroll(rememberScrollState())) }},
            confirmButton={TextButton({request.answer.complete(true)}) {Text("Allow once")}},
            dismissButton={TextButton({request.answer.complete(false)}) {Text("Deny")}})
    }
}

@Composable
internal fun Confirm(title: String, body: String, action: String, close: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest=close, title={ Text(title) },
        text={ Text(body, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton={ TextButton({ close(); confirm() }) { Text(action) } },
        dismissButton={ TextButton(close) { Text("Cancel") } })
}

@Composable
internal fun PageIcon(page: Page, selected: Boolean) {
    val color = LocalContentColor.current
    val scale by animateFloatAsState(if (selected) 1.08f else .94f,
        spring(dampingRatio=.52f, stiffness=420f), label="Navigation icon")
    Canvas(Modifier.size(24.dp).graphicsLayer { scaleX=scale; scaleY=scale }) {
        val stroke = Stroke(width=1.9f, cap=StrokeCap.Round, join=StrokeJoin.Round)
        fun line(x: Float, y: Float, u: Float, v: Float) =
            drawLine(color, Offset(x,y), Offset(u,v), stroke.width, StrokeCap.Round)
        scale(size.width / 24f, pivot=Offset.Zero) {
            when (page) {
                Page.Agent -> {
                    drawPath(Path().apply {
                        moveTo(3f,21f); lineTo(3f,7f); quadraticTo(3f,3f,7f,3f)
                        lineTo(17f,3f); quadraticTo(21f,3f,21f,7f); lineTo(21f,14f)
                        quadraticTo(21f,18f,17f,18f); lineTo(8f,18f); close()
                    }, color, style=stroke)
                    for (x in listOf(8f,12f,16f)) drawCircle(color,1.15f,Offset(x,10.5f))
                }
                Page.Workspace -> {
                    drawRoundRect(color, Offset(2f,6f), Size(20f,14f), CornerRadius(3f), style=stroke)
                    line(4f,6f,4f,4f); line(4f,4f,10f,4f); line(10f,4f,12f,6f); line(3f,10f,21f,10f)
                }
                Page.Editor -> {
                    line(7f,7f,2f,12f); line(2f,12f,7f,17f)
                    line(17f,7f,22f,12f); line(22f,12f,17f,17f); line(14f,4f,10f,20f)
                }
                Page.Terminal -> {
                    drawRoundRect(color, Offset(2f,4f), Size(20f,16f), CornerRadius(3f), style=stroke)
                    line(6f,9f,9f,12f); line(9f,12f,6f,15f); line(12f,15f,17f,15f)
                }
                Page.Models -> {
                    drawRoundRect(color, Offset(5f,5f), Size(14f,14f), CornerRadius(3f), style=stroke)
                    drawRoundRect(color, Offset(9f,9f), Size(6f,6f), CornerRadius(1f), style=stroke)
                    for (i in listOf(9f,15f)) {
                        line(i,2f,i,5f); line(i,19f,i,22f); line(2f,i,5f,i); line(19f,i,22f,i)
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatScreen(store: ModelStore, chat: Conversation, model: ModelState, draft: String, edit: (String) -> Unit,
                       send: () -> Unit, files: () -> Unit, models: () -> Unit) {
    val active = model.phase == Phase.ACTIVE
    val c = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val list = rememberLazyListState()
    Column(Modifier.fillMaxSize()) {
        Surface(onClick=files, modifier=Modifier.padding(horizontal=16.dp).fillMaxWidth(),
            shape=MaterialTheme.shapes.large, color=c.surfaceContainerLow) {
            Row(Modifier.padding(horizontal=16.dp, vertical=12.dp), verticalAlignment=Alignment.CenterVertically) {
                PageIcon(Page.Workspace, false)
                Text("/workspace/" + chat.project, Modifier.weight(1f).padding(horizontal=10.dp),
                    style=type.labelLarge, maxLines=1, overflow=TextOverflow.Ellipsis)
                if (chat.selected.isNotBlank()) Text(chat.selected.take(8), color=c.primary, style=type.labelMedium)
                Icon(Icons.Rounded.ArrowDropDown, null)
            }
        }
        if (chat.turns.isEmpty()) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment=Alignment.CenterHorizontally,
                verticalArrangement=Arrangement.spacedBy(14.dp, Alignment.CenterVertically)) {
                AgentMark(chat.busy && !chat.terminal, Modifier.size(92.dp))
                Text(if (chat.selected.isNotEmpty()) "Resume chat" else "Local Agent", style=type.displaySmall)
                Text(when {
                    model.models.isEmpty() -> "Импортируйте модель для локальной работы."
                    !active -> "Загрузите модель в разделе Models."
                    chat.selected.isNotEmpty() -> "Your next message will reload this session."
                    else -> "${model.active?.name} · Модель готова к работе"
                }, style=type.bodyLarge, color=c.onSurfaceVariant, textAlign=TextAlign.Center)
                if (!active) Button(models) { Text("Open models") }
                else if (draft.isBlank() && !chat.busy) {
                    listOf("Explain this project", "Find and run the tests").forEach { prompt ->
                        OutlinedButton({ edit(prompt) }) { Text(prompt) }
                    }
                }
            }
        } else {
            // New text grows downwards at the anchored end. Reading older messages keeps the scroll position.
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state=list, reverseLayout=true,
                contentPadding=PaddingValues(16.dp), verticalArrangement=Arrangement.spacedBy(14.dp, Alignment.Bottom)) {
                items(chat.turns.size, key={ chat.turns.lastIndex-it }) { index ->
                    val turn = chat.turns[chat.turns.lastIndex-index]
                    if (turn.text.isNotBlank()) {
                        Column(Modifier.fillMaxWidth().animateItem(), horizontalAlignment=
                            if (turn.user) Alignment.End else Alignment.Start) {
                            if (!turn.user) Text("Agent", Modifier.padding(start=4.dp,bottom=4.dp),
                                style=type.labelLarge, color=c.primary)
                            Surface(shape=if (turn.user) RoundedCornerShape(22.dp,22.dp,6.dp,22.dp)
                                else RoundedCornerShape(6.dp,22.dp,22.dp,22.dp),
                                color=if (turn.user) c.primaryContainer else c.surfaceContainerLow,
                                modifier=Modifier.widthIn(max=640.dp)) {
                                SelectionContainer { Text(turn.text, Modifier.padding(16.dp)) }
                            }
                        }
                    }
                }
            }
            LaunchedEffect(chat.turns.size) {
                if (chat.turns.lastOrNull()?.text.isNullOrEmpty()) list.scrollToItem(0)
            }
        }
        val selected = model.active
        val tuning = model.activeTuning
        if (selected != null && tuning != null && active) {
            val stats by produceState<InferenceStats?>(null,selected.id,chat.busy) {
                do {
                    value = store.telemetry()
                    if (chat.busy) kotlinx.coroutines.delay(2000)
                } while (chat.busy)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                if (selected.thinking) FilterChip(selected=tuning.thinking,
                    onClick={ store.configure(selected,tuning.copy(thinking=!tuning.thinking)) },
                    enabled=!chat.busy && !chat.connected && model.preview == null,
                    label={ Text("Deep Thinking") })
                val prompt = stats?.prompt ?: 0
                Text(if (prompt > 0) "Последний ввод · $prompt / ${model.actualContext}"
                    else "Контекст · ${model.actualContext}",style=MaterialTheme.typography.labelSmall)
            }
            if (model.message.isNotBlank() && model.message != "Настройки сохранены")
                Text(model.message,Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.bodySmall)
        }
        Surface(Modifier.padding(12.dp).fillMaxWidth(), shape=MaterialTheme.shapes.extraLarge,
            color=c.surfaceContainerHigh) {
            Row(Modifier.padding(6.dp), verticalAlignment=Alignment.CenterVertically) {
                TextField(draft, edit, Modifier.weight(1f), enabled=active && !chat.busy,
                    placeholder={ Text("Describe your task") }, maxLines=4,
                    colors=TextFieldDefaults.colors(focusedContainerColor=Color.Transparent,
                        unfocusedContainerColor=Color.Transparent, disabledContainerColor=Color.Transparent,
                        focusedIndicatorColor=Color.Transparent, unfocusedIndicatorColor=Color.Transparent,
                        disabledIndicatorColor=Color.Transparent))
                FilledIconButton(send, enabled=active && !chat.busy && !chat.recovery && draft.isNotBlank()) {
                    Icon(Icons.AutoMirrored.Rounded.Send, "Send")
                }
            }
        }
    }
}

@Composable
private fun TaskBar(chat: Conversation, open: () -> Unit, stop: () -> Unit) {
    val steps = if (chat.terminal) emptyList() else chat.plan
    val current = steps.firstOrNull { it.status == "in_progress" }?.takeIf { chat.busy && !chat.stopping }
    val done = steps.count { it.status == "completed" }
    val fraction by animateFloatAsState(done.toFloat()/steps.size.coerceAtLeast(1), tween(300), label="Task progress")
    Surface(onClick=open, color=MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            if (steps.isNotEmpty() && chat.busy) LinearProgressIndicator({fraction}, Modifier.fillMaxWidth())
            else if (chat.busy && !chat.shellReady) LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth().padding(horizontal=12.dp, vertical=6.dp),
                verticalAlignment=Alignment.CenterVertically, horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                AgentMark(chat.busy, Modifier.size(32.dp))
                Column(Modifier.weight(1f)) {
                    if (current != null && !chat.terminal) Text("$done/${steps.size} · ${current.title}",
                        style=MaterialTheme.typography.labelLarge, maxLines=1, overflow=TextOverflow.Ellipsis)
                    Text(chat.status, style=MaterialTheme.typography.bodySmall, maxLines=2, overflow=TextOverflow.Ellipsis)
                }
                if (chat.busy && !chat.stopping) Button(stop, colors=ButtonDefaults.buttonColors(
                    containerColor=MaterialTheme.colorScheme.error, contentColor=MaterialTheme.colorScheme.onError)) {
                    Text("Stop")
                } else Icon(Icons.Rounded.KeyboardArrowUp,"Details")
            }
        }
    }
}

@Composable
private fun ActivityDialog(chat: Conversation, close: () -> Unit, stop: () -> Unit) {
    AlertDialog(onDismissRequest=close, title={ Text("Task activity") },
        text={
            SelectionContainer {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    Text(chat.status.ifBlank { "No task yet" })
                    if (chat.plan.isNotEmpty()) Text("Plan", style=MaterialTheme.typography.titleLarge)
                    chat.plan.forEach {
                        Text(when (it.status) {
                            "completed" -> "✓  "
                            "in_progress" -> "▶  "
                            else -> "○  "
                        } + it.title)
                    }
                    Text("Tools", style=MaterialTheme.typography.titleLarge)
                    if (chat.tools.isEmpty()) Text("No tools used")
                    chat.tools.asReversed().forEach {
                        Text(it.status.replace('_',' '), style=MaterialTheme.typography.labelLarge,
                            color=if (it.status=="failed") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                        Text(it.title)
                    }
                }
            }
        },
        confirmButton={ TextButton(close) { Text("Close") } },
        dismissButton={ if (chat.busy && !chat.stopping) TextButton(stop) { Text("Stop") } })
}

@Composable
private fun TrustDialog(chat: Conversation, dirty: Boolean, close: () -> Unit, run: (Boolean,String) -> Unit) {
    var web by remember { mutableStateOf(false) }
    var project by remember { mutableStateOf(chat.project) }
    AlertDialog(onDismissRequest=close, title={Text("Trust this project for one task?")},
        text={
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(project,{project=it},singleLine=true,enabled=chat.selected.isEmpty(),
                    label={Text("Folder relative to /workspace")})
                Text("Доверяйте только проверенному проекту. Shell может менять файлы во всей /workspace и выходить в сеть даже при выключенном веб-поиске. " + Workspace.SCOPE)
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(web,{web=it})
                    Text("Enable search, page access and downloads for this task")
                }
                Text("Search sends queries to DuckDuckGo. Requests may include project data.", style=MaterialTheme.typography.bodySmall)
                if (dirty) Text("Save or discard your edits first.",color=MaterialTheme.colorScheme.error)
            }
        },
        confirmButton={ TextButton({ run(web, project) }, enabled=!dirty && !chat.busy) { Text("Trust and run") } },
        dismissButton={ TextButton(close) { Text("Cancel") } })
}
