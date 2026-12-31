package com.mobiinfer.demo

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal fun InferenceStats.summary() = buildString {
    appendLine("DMA pacing · "+dmaLabel(dma))
    appendLine("Запросы · $requests / активны $running / ошибки $errors")
    if (maxSlots > 0) appendLine("Слоты MoE · $slots / $maxSlots · окно "+mibOrUnknown(moe))
    if (requests > 0) {
        appendLine("Ввод · $prompt ток. · %.1f ток/с".format(prefill))
        appendLine("Ответ · $tokens ток. · %.1f ток/с".format(speed))
        appendLine("Время запроса · $duration мс")
    }
    appendLine("Первый токен · "+(ttft.takeIf { it > 0 }?.let { "$it мс" } ?: NA))
    appendLine("KV · "+mibOrUnknown(kv)+" · "+if (capacity > 0 && used >= 0) "$used / $capacity ток." else NA)
    appendLine("Draft · тензоры "+mibOrUnknown(draftTensors)+" · KV "+mibOrUnknown(draftKv))
    appendLine("KV освобождено · "+mibOrUnknown(trimmed)+" · выгружено "+mibOrUnknown(offloaded))
    append("Снимки KV · $snapshotCount · "+mibOrUnknown(snapshotBytes))
}

private fun diagnostics(store: ModelStore, state: ModelState, sample: ResourceSample?,
                        stats: InferenceStats?, logcat: Boolean): String {
    val monitor = store.resources
    val header = buildString {
        appendLine("QwenAgent · "+java.util.Date())
        appendLine(monitor.last("startup") ?: store.device)
        appendLine(sample?.summary() ?: NA)
        appendLine("Активная модель · "+(state.active?.let { it.id.take(8)+" · "+it.arch+" · "+it.quant } ?: NA))
        appendLine("Backend · "+state.backend.ifBlank { NA }+" · ctx="+state.actualContext)
        appendLine("Draft · "+state.draftFamily.ifBlank { "Off" })
        state.activeTuning?.let { appendLine(it) }
        stats?.let { appendLine(it.summary()); appendLine(it.recent.joinToString("\n")) }
        for (key in listOf("model","import","task","benchmark")) {
            appendLine("\n[$key]")
            appendLine(monitor.last(key) ?: NA)
        }
    }
    return RuntimeLogBuffer.collectSnapshot(logcat,header)
}

@Composable
internal fun Monitor(store: ModelStore, state: ModelState, enabled: Boolean) {
    val monitor = store.resources
    val sample by monitor.updates.collectAsStateWithLifecycle()
    var stats by remember(state.phase,state.active?.id) { mutableStateOf<InferenceStats?>(null) }
    var clear by remember { mutableStateOf(false) }
    var benchmark by remember { mutableStateOf(false) }
    var showing by remember { mutableStateOf<String?>(null) }
    var includeLogcat by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<String?>(null) }
    var more by remember { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner,store,state.phase) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (state.phase == Phase.ACTIVE) {
                stats = store.telemetry()
                delay(2000)
            }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) {
        store.finishExport(it)
    }
    val report = monitor.last("benchmark")
    Card(shape=MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("Ресурсы и диагностика",style=MaterialTheme.typography.titleLarge)
            Text(sample?.summary() ?: "Сбор метрик…",style=MaterialTheme.typography.bodyMedium)
            if (sample?.critical == true || sample?.low == true)
                Text("Мало памяти или перегрев. После сохранения задачи модель будет выгружена.",
                    color=MaterialTheme.colorScheme.error)
            if (state.phase == Phase.ACTIVE) {
                Text(stats?.summary() ?: "Ожидание движка…",style=MaterialTheme.typography.bodyMedium)
                OutlinedButton({ benchmark=true },enabled=enabled) { Text("Benchmark") }
            }
            if (report != null) TextButton({ showing="benchmark" }) { Text("Последний Benchmark") }
            TextButton({ more=!more }) { Text(if (more) "Свернуть" else "Задача и запросы") }
            if (more) {
                Text(monitor.last("task") ?: "Пока нет завершённых задач")
                Text(stats?.recent?.joinToString("\n").orEmpty(),style=MaterialTheme.typography.bodySmall)
                Text("н/д · нет данных. RSS может повторно учитывать общие страницы. Процент CPU дан на одно ядро.",
                    style=MaterialTheme.typography.bodySmall)
            }
            TextButton({ includeLogcat=false; showing="logs" }) { Text("Просмотр журналов · Runtime logs") }
            TextButton({ includeLogcat=false; showing="report" }) { Text("Экспорт диагностики") }
            if (state.active != null)
                TextButton({ clear=true },enabled=enabled) { Text("Очистить снимки KV") }
        }
    }
    if (clear) Confirm("Очистить снимки KV?", "История чатов останется на устройстве.",
        "Очистить", { clear=false }, store::clearCache)
    if (benchmark) AlertDialog(onDismissRequest={ benchmark=false },title={ Text("Benchmark MobiInfer") },
        text={ Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("Фиксированный запрос, до 64 токенов за проход. Тест временно выключит рассуждения и очистит KV. История чата сохранится.")
            Text("Сравнение DMA занимает два прохода. Тест без Draft может дважды перезагрузить веса.")
            BenchMode.entries.forEach { mode ->
                if (mode != BenchMode.BASELINE || state.draftFamily.isNotEmpty())
                    OutlinedButton({ benchmark=false; store.benchmark(mode) },Modifier.fillMaxWidth(),enabled=enabled) {
                        Text(mode.label)
                    }
            }
        } },confirmButton={ TextButton({ benchmark=false }) { Text("Отмена") } })
    showing?.let { kind ->
        LaunchedEffect(kind,includeLogcat,refresh) {
            preview = null
            preview = withContext(Dispatchers.IO) {
                when (kind) {
                    "benchmark" -> report ?: NA
                    "logs" -> RuntimeLogBuffer.collectSnapshot(includeLogcat)
                    else -> diagnostics(store,state,sample,stats,includeLogcat)
                }
            }
        }
        fun close() { showing=null; preview=null }
        AlertDialog(onDismissRequest={ close() },title={ Text(when(kind) {
            "logs" -> "Runtime logs"
            "benchmark" -> "Benchmark"
            else -> "Экспорт диагностики"
        }) },text={ Column(Modifier.fillMaxWidth().heightIn(max=480.dp)) {
            if (kind != "benchmark") {
                Row {
                    Checkbox(includeLogcat,{ preview=null; includeLogcat=it })
                    Text("Logcat приложения · может содержать личные данные. Проверьте текст перед экспортом.",
                        style=MaterialTheme.typography.bodySmall)
                }
                Row {
                    TextButton({ preview=null; refresh++ }) { Text("Обновить") }
                    if (kind == "logs") TextButton({
                        RuntimeLogBuffer.clear(); preview=null; refresh++
                    }) { Text("Очистить события") }
                }
            }
            if (preview == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            SelectionContainer {
                Text(preview.orEmpty(),Modifier.verticalScroll(rememberScrollState()),
                    style=MaterialTheme.typography.bodySmall,fontFamily=FontFamily.Monospace)
            }
        } },confirmButton={ TextButton({
            store.pendingReport = preview
            close()
            export.launch("QwenAgent-$kind.txt")
        },enabled=preview != null) { Text("Сохранить TXT") } },
            dismissButton={ TextButton({ close() }) { Text("Закрыть") } })
    }
}
