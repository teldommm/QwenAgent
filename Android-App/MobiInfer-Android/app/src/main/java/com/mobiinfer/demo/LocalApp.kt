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
                    Text("Агент", color=if (!models) colors.primary else colors.onSurfaceVariant)
                }
                TextButton(onClick={ models=true }) {
                    Text("Модели", color=if (models) colors.primary else colors.onSurfaceVariant)
                }
                TextButton(onClick={reset=true},enabled=!chat.busy && chat.turns.isNotEmpty()) { Text("Новый чат") }
            }
            if (models) {
                ModelsScreen(store,locked)
            } else {
                if (chat.turns.isEmpty()) {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                        verticalArrangement=Arrangement.spacedBy(14.dp)) {
                        Text("Local Agent",style=type.displaySmall)
                        Text(if (active) "Qwen4-35B-A3B  ·  /workspace"
                            else "Загрузите модель, чтобы начать работу с проектом.",style=type.bodyLarge)
                        if (!active) Button({ models=true }) { Text("Открыть модели") }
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
                        placeholder={Text("Задача для агента")},maxLines=6,shape=RoundedCornerShape(24.dp))
                    if (chat.busy) OutlinedButton(agent::stop,enabled=!chat.stopping) { Text("Стоп") }
                    else Button({
                        if (chat.connected) { agent.send(text); text="" } else trust=true
                    },enabled=active && text.isNotBlank()) { Text("Отправить") }
                }
            }
        }
    }
    if (trust) AlertDialog(onDismissRequest={ trust=false; web=false },
        title={Text("Начать сеанс в /workspace?")},
        text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Используйте только доверенные проекты. Команды могут менять файлы во всей /workspace и обращаться к сети с правами приложения.")
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Checkbox(checked=web, onCheckedChange={ web=it })
                    Text("Веб-поиск и чтение страниц для этого сеанса")
                }
                Text("Веб-инструментам нужен доступ к сети. Запросы могут содержать данные проекта.", style=type.bodySmall)
            }
        },
        confirmButton={ TextButton({trust=false; agent.send(text, web); web=false; text=""}) { Text("Начать сеанс") } },
        dismissButton={ TextButton({trust=false; web=false}) { Text("Отмена") } })
    if (reset) AlertDialog(onDismissRequest={reset=false},title={Text("Закрыть текущий чат?")},
        text={Text("Переписка исчезнет с экрана. Файлы в /workspace сохранятся.")},
        confirmButton={ TextButton({reset=false; agent.newChat()}) { Text("Новый чат") } },
        dismissButton={ TextButton({reset=false}) { Text("Отмена") } })
    chat.approval?.let { request ->
        AlertDialog(onDismissRequest={request.answer.complete(false)},title={Text(request.title)},
            text={SelectionContainer { Text(request.detail,Modifier.verticalScroll(rememberScrollState())) }},
            confirmButton={TextButton({request.answer.complete(true)}) {Text("Разрешить один раз")}},
            dismissButton={TextButton({request.answer.complete(false)}) {Text("Отклонить")}})
    }
}
