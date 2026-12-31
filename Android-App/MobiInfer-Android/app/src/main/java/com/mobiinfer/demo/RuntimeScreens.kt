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
    var choosing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<ModelInfo?>(null) }
    var configuring by remember { mutableStateOf<ModelInfo?>(null) }
    var switching by remember { mutableStateOf<ModelInfo?>(null) }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        it?.let { uri -> store.inspect(uri,false) }
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        it?.let { uri -> store.inspect(uri,true) }
    }
    val enabled = !locked && state.phase != Phase.BUSY && state.preview == null
    val style = MaterialTheme.typography
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalAlignment=Alignment.CenterHorizontally, verticalArrangement=Arrangement.spacedBy(14.dp)) {
        if (state.phase != Phase.BUSY) {
            if (state.models.isEmpty()) {
                Spacer(Modifier.height(64.dp))
                AgentMark(false,Modifier.size(76.dp))
            }
            Button({ choosing=true }, enabled=enabled) { Text("Импорт") }
        }
        if (state.phase == Phase.BUSY) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.cancellable) TextButton(store::cancel) { Text("Отменить") }
        }
        if (state.message.isNotBlank()) Text(state.message,style=style.bodyMedium)
        if (locked) Text("Завершите задачу или закройте терминал, чтобы изменить модели.", style=style.bodySmall)
        if (state.models.isNotEmpty()) Text(store.device, style=style.bodySmall, color=colors.onSurfaceVariant)
        for (model in state.models.sortedByDescending { it == state.active }) {
            val active = state.active == model
            val tuning = store.tuning(model.id)
            Surface(Modifier.fillMaxWidth().widthIn(max=760.dp), shape=MaterialTheme.shapes.extraLarge,
                color=if (active) colors.primaryContainer else colors.surfaceContainer) {
                Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text(model.name, style=style.titleLarge)
                    Text(model.summary(),style=style.bodyMedium)
                    if (active) {
                        Text("${state.backend} · ${state.actualContext} токенов", style=style.labelLarge)
                        Button(chat, enabled=state.phase == Phase.ACTIVE) { Text("Открыть чат") }
                        OutlinedButton(store::release, enabled=enabled) { Text("Выгрузить") }
                    } else {
                        Text("Контекст · ${minOf(model.contextLimit,tuning.context)} токенов",style=style.bodySmall)
                        Button({
                            if (state.active == null) store.activate(model) else switching = model
                        },enabled=enabled) { Text(if (state.active == null) "Загрузить" else "Переключиться") }
                    }
                    Row {
                        TextButton({ configuring=model },enabled=enabled) { Text("Настройки") }
                        if (!active) TextButton({ deleting=model }, enabled=enabled) {
                            Text("Удалить",color=if (enabled) colors.error else colors.onSurfaceVariant)
                        }
                    }
                }
            }
            if (active && state.phase == Phase.ACTIVE) key(model.id) { Monitor(store,state,enabled) }
        }
    }
    if (choosing) AlertDialog(onDismissRequest={ choosing=false }, title={ Text("Импорт Qwen") },
        text={ Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text("Для одиночной модели выберите GGUF. Для нескольких частей или модели с экспертами выберите папку всего комплекта.")
            Button({ choosing=false; file.launch(arrayOf("*/*")) },Modifier.fillMaxWidth()) { Text("Файл GGUF") }
            OutlinedButton({ choosing=false; folder.launch(null) },Modifier.fillMaxWidth()) { Text("Папка с моделью") }
        } },confirmButton={ TextButton({ choosing=false }) { Text("Отмена") } })
    state.preview?.let { model ->
        AlertDialog(onDismissRequest={ store.confirm(false) },title={ Text(model.name) },
            text={ Text("${model.summary()}\n\nСвободно · ${LocalModelImport.mib(state.free)}\n\nБудет создана локальная копия. Используйте доверенные веса. Совместимость с Hexagon проверяется при запуске.") },
            confirmButton={ TextButton({ store.confirm(true) }) { Text("Скопировать") } },
            dismissButton={ TextButton({ store.confirm(false) }) { Text("Отмена") } })
    }
    deleting?.let { model ->
        Confirm("Удалить ${model.name}?", "Будет удалена только копия в приложении и её настройки.",
            "Удалить", { deleting=null }) { store.delete(model) }
    }
    switching?.let { model ->
        Confirm("Загрузить ${model.name}?", "Текущая модель будет выгружена. Её файлы останутся на устройстве.",
            "Переключиться", { switching=null }) { store.activate(model) }
    }
    configuring?.let { model ->
        TuningDialog(model,store,model == state.active,{ configuring=null })
    }
}

private fun ModelInfo.summary() = listOfNotNull(arch, quant.takeIf { it.isNotBlank() },
    LocalModelImport.mib(bytes), if (layers > 0) "MoE · $layers сл." else "GGUF",
    draft?.let { "Draft · $it" }).joinToString("  ·  ")

@Composable
private fun Option(label: String, value: Boolean, update: (Boolean) -> Unit) {
    Row(verticalAlignment=Alignment.CenterVertically) {
        Text(label,Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
        Switch(checked=value,onCheckedChange=update)
    }
}

@Composable
private fun Choice(label: String, value: String, options: List<String>, choose: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment=Alignment.CenterVertically) {
        Text(label,Modifier.weight(1f))
        Box {
            OutlinedButton({ expanded=true }) { Text(value) }
            DropdownMenu(expanded,{ expanded=false }) {
                options.forEach { option ->
                    DropdownMenuItem(text={ Text(option) }, onClick={ expanded=false; choose(option) })
                }
            }
        }
    }
}

@Composable
private fun TuningDialog(model: ModelInfo, store: ModelStore, active: Boolean, close: () -> Unit) {
    val original = remember(model.id) { store.tuning(model.id) }
    var t by remember(model.id) { mutableStateOf(original) }
    val cap = minOf(model.contextLimit, if (model.arch.startsWith("qwen4") && model.experts != null)
        1048576 else if (model.experts == null) 32768 else 131072)
    val contexts = (listOf(1024,2048,4096,8192,16384,32768,65536,131072,262144,524288,1048576)
        .filter { it <= cap } + cap).distinct().map { it.toString() }
    var advanced by remember { mutableStateOf(false) }
    val reload = active && original.needsReload(t)
    AlertDialog(onDismissRequest=close, title={ Text("Параметры модели") },
        text={ Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(model.name,style=MaterialTheme.typography.titleMedium)
            Text("Температура · %.1f".format(t.temperature))
            Slider(t.temperature, { t=t.copy(temperature=it) }, valueRange=0f..1.5f, steps=14)
            if (model.thinking) Option("Рассуждения",t.thinking) { t=t.copy(thinking=it) }
            Choice("Контекст",minOf(t.context,cap).toString(),contexts) { t=t.copy(context=it.toInt()) }
            Text("Большой контекст требует больше памяти. Движок может уменьшить его при загрузке.",
                style=MaterialTheme.typography.bodySmall)
            Choice("Сжатие истории", if (t.compact == 0) "Авто" else "${t.compact}%",
                listOf("Авто","60%","70%","80%","90%")) {
                t=t.copy(compact=it.removeSuffix("%").toIntOrNull() ?: 0)
            }
            Text("Порог автоматического сжатия в Qwen Code.",style=MaterialTheme.typography.bodySmall)
            if (model.experts != null) {
                Option("Бюджет RAM автоматически",t.budget == 0) {
                    t=t.copy(budget=if (it) 0 else store.autoBudget)
                }
                Text("Бюджет · ${if(t.budget == 0) store.autoBudget else t.budget} МБ")
                if (t.budget > 0 && store.maxBudget > 3800) {
                    Slider(t.budget.toFloat(), { t=t.copy(budget=(it.toInt()/100)*100) },
                        valueRange=3800f..store.maxBudget.toFloat())
                }
                Option("Эластичный кэш экспертов",t.elastic) { t=t.copy(elastic=it) }
            }
            Option("Сглаживание нагрузки DMA",t.dma) { t=t.copy(dma=it) }
            Choice("Точность KV",t.kv,listOf("auto","f16","q8_0","tq4_0")) { t=t.copy(kv=it) }
            if (t.kv == "tq4_0") Text("Экспериментальный режим",style=MaterialTheme.typography.bodySmall)
            Option("Снимки KV на диске",t.snapshots) { t=t.copy(snapshots=it) }
            if (t.snapshots) Text("До 2,5 ГиБ. Снимки могут содержать данные диалога. Использование зависит от движка.",
                style=MaterialTheme.typography.bodySmall)
            TextButton({ advanced = !advanced }) {
                Text(if (advanced) "Скрыть параметры генерации" else "Ещё параметры генерации")
            }
            if (advanced) {
                fun value(n: Number) = if (n.toFloat() == 0f) "Авто" else n.toString()
                Choice("Лимит ответа",value(t.limit),listOf("Авто","256","512","1024","2048","4096","8192")) {
                    t=t.copy(limit=it.toIntOrNull() ?: 0)
                }
                Choice("Top K",value(t.topK),listOf("Авто","10","20","40","64","100")) {
                    t=t.copy(topK=it.toIntOrNull() ?: 0)
                }
                Choice("Top P",value(t.topP),listOf("Авто","0.7","0.8","0.9","0.95","1.0")) {
                    t=t.copy(topP=it.toFloatOrNull() ?: 0f)
                }
                Choice("Min P",value(t.minP),listOf("Авто","0.01","0.05","0.1","0.2")) {
                    t=t.copy(minP=it.toFloatOrNull() ?: 0f)
                }
                Choice("Штраф повторов",value(t.penalty),listOf("Авто","1.0","1.05","1.1","1.2","1.3")) {
                    t=t.copy(penalty=it.toFloatOrNull() ?: 0f)
                }
                Text("Лимит ответа не увеличивает бюджет, выделенный агентом.",style=MaterialTheme.typography.bodySmall)
            }
            TextButton({ t=Tuning() }) { Text("Сбросить настройки") }
            if (reload) Text("Модель будет перезагружена.")
        } },
        confirmButton={ TextButton({ close(); store.configure(model,t) }) {
            Text(if (reload) "Перезагрузить" else "Сохранить")
        } },
        dismissButton={ TextButton(close) { Text("Отмена") } })
}

@Composable
private fun Monitor(store: ModelStore, state: ModelState, enabled: Boolean) {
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
    var report by remember { mutableStateOf("") }
    var clear by remember { mutableStateOf(false) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) {
        it?.let { uri -> store.export(uri,report) }
    }
    Card(shape=MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("Диагностика",style=MaterialTheme.typography.titleLarge)
            if (stats == null) Text("Ожидание данных…")
            else {
                val summary = buildString {
                    appendLine("Запросы · ${stats.requests} / активны ${stats.running} / ошибки ${stats.errors}")
                    if (stats.freeMb > 0) appendLine("Свободно RAM · ${stats.freeMb} МБ")
                    if (stats.maxSlots > 0) appendLine("Слоты MoE · ${stats.slots} / ${stats.maxSlots}")
                    if (stats.requests > 0) {
                        appendLine("Ввод · ${stats.prompt} ток. · %.1f ток/с".format(stats.prefill))
                        appendLine("Ответ · ${stats.tokens} ток. · %.1f ток/с".format(stats.speed))
                        appendLine("Время запроса · ${stats.duration} мс")
                    }
                    append("Снимки KV · ${stats.snapshotCount} · ${LocalModelImport.mib(stats.snapshotBytes)}")
                }
                Text(summary,style=MaterialTheme.typography.bodyMedium)
                val log = stats.recent.joinToString("\n")
                if (log.isNotEmpty()) Text(log,style=MaterialTheme.typography.bodySmall)
                TextButton({ store.benchmark() },enabled=enabled) { Text("Тест скорости") }
                TextButton({
                    report = listOf(store.device,state.active?.summary(),state.backend,
                        "Контекст · ${state.actualContext}",summary,log).joinToString("\n")
                    export.launch("QwenAgent-diagnostics.txt")
                },enabled=enabled) { Text("Экспорт диагностики") }
                TextButton({ clear=true },enabled=enabled) { Text("Очистить снимки KV") }
            }
        }
    }
    if (clear) Confirm("Очистить снимки KV?", "История чатов останется на устройстве.",
        "Очистить", { clear=false }, store::clearCache)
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
