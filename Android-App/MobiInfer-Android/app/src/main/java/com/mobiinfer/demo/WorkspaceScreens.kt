package com.mobiinfer.demo

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.text.DateFormat

@Composable
internal fun WorkspaceScreen(agent: AgentSupervisor, chat: Conversation, editor: EditorState,
                            undo: (String) -> Unit, edit: () -> Unit, select: (String?,String) -> Unit) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var entries by remember { mutableStateOf(emptyList<String>()) }
    var sessions by remember { mutableStateOf(emptyList<Pair<String,String>>()) }
    var history by remember { mutableStateOf(emptyList<TaskJournal.Entry>()) }
    var failure by remember { mutableStateOf("") }
    var create by remember { mutableStateOf(false) }
    var importFolder by rememberSaveable { mutableStateOf("") }
    var switch by remember { mutableStateOf<Pair<String?,String>?>(null) }
    val folder = editor.folder
    val canWrite = !chat.busy && !chat.recovery && !editor.pending
    val resolver = androidx.compose.ui.platform.LocalContext.current.contentResolver
    var importing by remember { mutableStateOf(false) }
    var importName by rememberSaveable { mutableStateOf("") }
    var exportPath by rememberSaveable { mutableStateOf("") }
    var manage by remember { mutableStateOf<String?>(null) }
    var forget by remember { mutableStateOf<String?>(null) }
    fun receive(uri: android.net.Uri?, tree: Boolean) {
        if (uri == null) return
        val name = relativeName(importFolder,importName)
        agent.projectAction("import") { files,stop ->
            require(uri.scheme == "content")
            files.importProject(name,stop) { transfer ->
                if (tree) transfer.tree(resolver,uri)
                else checkNotNull(resolver.openInputStream(uri)).use(transfer::unzip)
            }
        }
    }
    val archive = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { receive(it,false) }
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { receive(it,true) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val dir = exportPath
        if (uri != null) agent.projectAction("export") { files,stop ->
            require(uri.scheme == "content")
            checkNotNull(resolver.openOutputStream(uri,"wt")).use { files.exportProject(dir,it,stop) }
        }
    }
    val exportTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val dir = exportPath
        if (uri != null) agent.projectAction("export") { files,stop ->
            files.exportTree(dir,resolver,uri,stop)
        }
    }
    var exporting by remember { mutableStateOf(false) }
    if (exporting) AlertDialog(onDismissRequest={exporting=false},title={Text("Экспорт /workspace/$folder")},
        text={Column {
            Text("Без ссылок, специальных файлов и папок " + Workspace.EXCLUDED.joinToString() + ". При прерывании проверьте неполную копию.")
            TextButton({ exporting=false; exportTree.launch(null) }) { Text("В новую папку") }
            TextButton({ exporting=false; export.launch((exportPath.substringAfterLast('/').ifEmpty { "workspace" })+".zip") }) {
                Text("В ZIP")
            }
        }},confirmButton={TextButton({exporting=false}) { Text("Отмена") }})
    if (importing) {
        val valid = canWrite && !editor.dirty && runCatching { projectPart(importName) }.isSuccess
        AlertDialog(onDismissRequest={importing=false},title={Text("Импорт проекта")},
            text={ Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Новая папка в /workspace/$folder. Импорт ничего не запускает. При выборе папки исключения пропускаются. Из ZIP уберите их заранее. " + Workspace.EXCLUDED.joinToString() + ". До 128 МиБ и 10 000 записей.")
                OutlinedTextField(importName,{importName=it},singleLine=true,label={Text("Имя новой папки")})
                TextButton({ importing=false; tree.launch(null) },enabled=valid) { Text("Выбрать папку") }
                TextButton({ importing=false; archive.launch(arrayOf("*/*")) },enabled=valid) { Text("Выбрать ZIP") }
            } },confirmButton={TextButton({importing=false}) { Text("Закрыть") }})
    }
    manage?.let { name ->
        var target by remember(name) { mutableStateOf(name) }
        var deleting by remember(name) { mutableStateOf(false) }
        if (deleting) Confirm("Удалить /workspace/$name?",Workspace.SCOPE,"Удалить",{deleting=false}) {
            manage=null
            agent.projectAction("delete") { files,_ -> files.relocate(name,null) }
        } else AlertDialog(onDismissRequest={manage=null},title={Text("Перемещение и переименование")},
            text={ Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("/workspace/$name")
                OutlinedTextField(target,{target=it},label={Text("Новый путь от /workspace")},singleLine=true)
                Text("Родительская папка должна существовать. Перезаписи нет.")
                TextButton({deleting=true},enabled=canWrite) { Text("Удалить",color=MaterialTheme.colorScheme.error) }
            } },confirmButton={ TextButton({
                manage=null
                val next=target
                agent.projectAction("move") { files,_ -> files.relocate(name,next) }
            },enabled=canWrite && target.isNotBlank() && target!=name) { Text("Переместить") } },
            dismissButton={TextButton({manage=null}) { Text("Отмена") }})
    }
    forget?.let { id ->
        Confirm("Удалить диалог ${id.take(8)}?","История и план диалога будут удалены. Проекты, журнал операций и резервные копии останутся.",
            "Удалить",{forget=null}) { agent.forget(id) }
    }


    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if (it != null) editor.importText(it, importFolder)
    }
    val list = rememberLazyListState()
    fun up() = editor.navigate(folder.substringBeforeLast('/',""))
    BackHandler(tab==0 && folder.isNotBlank()) { up() }
    LaunchedEffect(folder, tab) { list.scrollToItem(0) }
    LaunchedEffect(folder, tab, chat.busy, editor.revision) {
        failure=""
        try {
            when (tab) {
                0 -> {
                    entries=emptyList()
                    entries=withContext(Dispatchers.IO) { agent.files.list(folder).sortedBy { !it.endsWith('/') } }
                }
                1 -> sessions=withContext(Dispatchers.IO) { agent.sessions() }
                2 -> history=withContext(Dispatchers.IO) { agent.history() }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failure=e.message ?: "Cannot read workspace" }
    }
    fun open(name: String, checkpoint: String? = null) {
        if (!editor.dirty) editor.open(name,checkpoint)
        edit()
    }
    Column(Modifier.fillMaxSize()) {
        PrimaryTabRow(tab) {
            listOf("Файлы","Чаты","История").forEachIndexed { index, title ->
                Tab(tab==index,{tab=index},text={Text(title)})
            }
        }
        if (tab==0) {
            Row(Modifier.fillMaxWidth().padding(horizontal=8.dp),verticalAlignment=Alignment.CenterVertically) {
                IconButton(::up,enabled=folder.isNotEmpty()) { Icon(Icons.AutoMirrored.Rounded.ArrowBack,"Parent folder") }
                Text("/workspace/$folder", Modifier.weight(1f), maxLines=1, overflow=TextOverflow.Ellipsis)
                IconButton({editor.navigate(folder)}) { Icon(Icons.Rounded.Refresh,"Refresh") }
                IconButton({create=true},enabled=canWrite) { Icon(Icons.Rounded.Add,"New file or folder") }
            }
            Row(Modifier.padding(horizontal=16.dp), horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                FilledTonalButton({switch=null to folder},enabled=canWrite) { Text("New chat here") }
                TextButton({importFolder=folder; picker.launch(arrayOf("*/*"))},enabled=canWrite) { Text("Import text") }
            }
            Row(Modifier.padding(horizontal=16.dp)) {
                TextButton({importFolder=folder; importName=""; importing=true},enabled=canWrite && !editor.dirty) {
                    Text("Импорт проекта")
                }
                TextButton({exportPath=folder; exporting=true},
                    enabled=canWrite && !editor.dirty) { Text("Экспорт") }
            }
        }
        if (!chat.busy && chat.status.isNotBlank()) Text(chat.status,Modifier.padding(horizontal=16.dp)
            .heightIn(max=96.dp).verticalScroll(rememberScrollState()),style=MaterialTheme.typography.bodySmall)
        if (editor.dirty) TextButton(edit,Modifier.padding(horizontal=12.dp)) { Text("Return to unsaved draft") }
        if (editor.pending) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (failure.isNotBlank() || editor.message.isNotBlank()) Text(failure.ifBlank {editor.message},
            Modifier.padding(horizontal=16.dp), style=MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.weight(1f), state=list, contentPadding=PaddingValues(16.dp),
            verticalArrangement=Arrangement.spacedBy(6.dp)) {
            when (tab) {
                0 -> {
                    if (entries.isEmpty() && failure.isBlank()) item { Text("This folder is empty.") }
                    items(entries,key={it}) { item ->
                        val directory = item.endsWith('/')
                        val name = relativeName(folder,item.removeSuffix("/"))
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                FileRow(item.removeSuffix("/"), if (directory) "Folder" else null,
                                    enabled=directory || (!editor.dirty && !editor.pending)) {
                                    if (directory) editor.navigate(name) else open(name)
                                }
                            }
                            IconButton({manage=name},enabled=canWrite && !editor.dirty && item!=".git/") {
                                Icon(Icons.Rounded.MoreVert,"Переместить или удалить")
                            }
                        }
                    }
                }
                1 -> {
                    if (sessions.isEmpty()) item { Text("Saved chats will appear here.") }
                    items(sessions) { (id,dir) ->
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                FileRow("/workspace/$dir","Resume · " + id.take(8),canWrite && !editor.dirty) { switch=id to dir }
                            }
                            IconButton({forget=id},enabled=canWrite) { Icon(Icons.Rounded.Delete,"Удалить чат") }
                        }
                    }
                }
                2 -> {
                    item { Text("Последние изменения. Доступны три снимка для отката. " + Workspace.SCOPE,
                        style=MaterialTheme.typography.bodyMedium) }
                    history.forEach { row ->
                        val backup = row.checkpoint?.takeIf { it.isNotBlank() && it == row.taskId }
                        item {
                            Text(DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(row.started) +
                                " · ${row.result} · ${row.status}", Modifier.padding(top=12.dp),style=MaterialTheme.typography.labelLarge)
                            if (backup != null) TextButton({undo(backup)},enabled=canWrite && !editor.dirty) { Text("Откат") }
                        }
                        items(row.paths.orEmpty().lines().filter { it.isNotBlank() }) { path ->
                            FileRow(path,if (backup!=null) "Compare with original" else "Open current file",
                                !editor.pending && !editor.dirty) { open(path,backup) }
                        }
                    }
                }
            }
        }
    }
    if (create) {
        var name by remember { mutableStateOf("") }
        val valid = name.isNotBlank() && name !in listOf(".","..") && '/' !in name && canWrite
        AlertDialog(onDismissRequest={create=false},title={Text("New in /workspace/$folder")},
            text={ OutlinedTextField(name,{name=it},singleLine=true,label={Text("Name")}) },
            confirmButton={ TextButton({ create=false; open(relativeName(folder,name)) },
                enabled=valid && !editor.dirty) { Text("Open file") } },
            dismissButton={ TextButton({ create=false; editor.mkdir(relativeName(folder,name)) },
                enabled=valid) { Text("Create folder") } })
    }
    switch?.let { (id,dir) ->
        Confirm(if (id==null) "New chat here?" else "Resume chat?",
            "Switch to /workspace/$dir and clear the current conversation and prompt from the screen? Files stay in place.",
            "Continue", {switch=null}) { select(id,dir) }
    }
}

@Composable
private fun FileRow(name: String, subtitle: String?, enabled: Boolean, click: () -> Unit) {
    Surface(onClick=click,enabled=enabled,shape=MaterialTheme.shapes.medium,
        color=MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) {
                PageIcon(when (subtitle) {
                    "Folder" -> Page.Workspace
                    null -> Page.Editor
                    else -> if (subtitle.startsWith("Resume")) Page.Agent else Page.Editor
                }, false)
            }
            Column(Modifier.weight(1f)) {
                Text(name, maxLines=2,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleMedium)
                if (subtitle!=null) Text(subtitle,style=MaterialTheme.typography.bodySmall,
                    color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun EditorScreen(editor: EditorState, busy: Boolean, browse: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val doc = editor.original
    var discard by remember { mutableStateOf(false) }
    var diff by rememberSaveable(editor.path) { mutableStateOf(editor.comparison!=null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) {
        if (it!=null) editor.exportText(it)
    }
    LaunchedEffect(editor.comparison) { if (editor.comparison!=null) diff=true }
    Column(Modifier.fillMaxSize().padding(horizontal=14.dp,vertical=6.dp),
        verticalArrangement=Arrangement.spacedBy(6.dp)) {
        if (editor.pending) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (editor.message.isNotBlank()) Text(editor.message, Modifier.heightIn(max=72.dp).verticalScroll(rememberScrollState()),
            style=MaterialTheme.typography.bodySmall)
        if (doc == null && !editor.pending) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),horizontalAlignment=Alignment.CenterHorizontally,
                verticalArrangement=Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
                AgentMark(false,Modifier.size(72.dp))
                Text("Open a text file",style=MaterialTheme.typography.headlineSmall)
                Text("UTF-8 · Up to 256 KiB", color=c.onSurfaceVariant)
                Button(browse) { Text("Browse workspace") }
            }
        } else if (doc != null) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                Text((if (editor.dirty) "● " else "") + editor.path,Modifier.weight(1f), maxLines=1,
                    overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleMedium)
                TextButton({diff=!diff}) { Text(if (diff) "Code" else "Diff") }
                IconButton({export.launch(editor.path.substringAfterLast('/'))},enabled=!editor.pending) {
                    Icon(Icons.Rounded.Share,"Export text")
                }
                IconButton({if (editor.dirty) discard=true else {editor.clear(); browse()}},enabled=!editor.pending) {
                    Icon(Icons.Rounded.Close,"Close file")
                }
            }
            if (diff) {
                val baseline = editor.comparison ?: doc.text
                val lines by produceState<List<DiffLine>?>(null,baseline,editor.body) {
                    val text=editor.body
                    value=withContext(Dispatchers.Default) { compareLines(baseline,text) }
                }
                Text("− Baseline    + Current",style=MaterialTheme.typography.labelMedium)
                LazyColumn(Modifier.weight(1f)) {
                    if (lines==null) item { Text("Comparing…") }
                    if (lines?.isEmpty()==true) item { Text("No differences") }
                    items(lines.orEmpty()) { line ->
                        Surface(color=when(line.prefix) {
                            '-' -> c.errorContainer
                            '+' -> c.tertiaryContainer
                            else -> c.surfaceContainerLow
                        }) {
                            Text("${line.prefix} ${line.content}",Modifier.fillMaxWidth().padding(4.dp),
                                fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            } else {
                val highlighter=remember(c) { SyntaxColors(c.primary,c.tertiary,c.onSurfaceVariant) }
                OutlinedTextField(editor.body,editor::edit,Modifier.weight(1f).fillMaxWidth(),
                    readOnly=busy || editor.pending,visualTransformation=highlighter,shape=MaterialTheme.shapes.medium,
                    keyboardOptions=KeyboardOptions(autoCorrectEnabled=false,keyboardType=KeyboardType.Ascii),
                    textStyle=MaterialTheme.typography.bodyMedium.copy(fontFamily=FontFamily.Monospace))
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                TextButton({editor.compareDisk(); diff=true},enabled=!editor.pending) { Text("Compare disk") }
                Button({editor.save(); diff=false},enabled=!busy && !editor.pending &&
                    (editor.dirty || doc.version==null)) { Text("Save") }
            }
        }
    }
    if (discard) Confirm("Discard unsaved edits?",editor.path,"Discard",{discard=false}) {
        editor.clear()
        browse()
    }
}

private val syntax = Regex("""(//[^\n]*|#[^\n]*)|("[^"\n]*"|'[^'\n]*')|\b(fun|val|var|def|class|if|else|when|for|while|return|try|catch|except|import|from|const|let|function|async|await|true|false|null|None|in|private|public|int|void|String)\b""")

private class SyntaxColors(val keyword: Color,val literal: Color,val comment: Color) : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        if (text.length>65536) return TransformedText(text, OffsetMapping.Identity)
        val result=buildAnnotatedString {
            append(text)
            for (hit in syntax.findAll(text.text).take(4000)) {
                val style=when {
                    hit.groups[1]!=null -> SpanStyle(color=comment,fontStyle=FontStyle.Italic)
                    hit.groups[2]!=null -> SpanStyle(color=literal)
                    else -> SpanStyle(color=keyword,fontWeight=FontWeight.Bold)
                }
                addStyle(style,hit.range.first,hit.range.last+1)
            }
        }
        return TransformedText(result,OffsetMapping.Identity)
    }
}
