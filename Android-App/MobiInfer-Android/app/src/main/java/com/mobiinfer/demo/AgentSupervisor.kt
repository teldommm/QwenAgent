package com.mobiinfer.demo

import java.io.BufferedWriter
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject

internal data class Turn(val user: Boolean, val text: String)
internal data class Approval(val title: String, val detail: String, val answer: CompletableDeferred<Boolean>)
internal data class Conversation(
    val turns: List<Turn> = emptyList(), val busy: Boolean = false,
    val connected: Boolean = false, val status: String = "",
    val approval: Approval? = null, val stopping: Boolean = false
)

private fun obj(vararg pairs: Pair<String,Any>): JSONObject =
    JSONObject().apply { pairs.forEach { (k,v) -> put(k,v) } }

internal class AgentSupervisor(private val runtime: AgentRuntime, private val models: ModelStore) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val state = MutableStateFlow(Conversation())
    val updates = state.asStateFlow()
    @Volatile private var child: Process? = null
    private var inbox: java.io.BufferedReader? = null
    @Volatile private var out: BufferedWriter? = null
    @Volatile private var session = ""
    private var sequence = 0
    private var leased = false

    @Synchronized fun send(text: String, web: Boolean = false) {
        val old = state.value
        if (old.busy || old.stopping || text.isBlank()) return
        val model = if (!leased) models.acquire() else models.session
        if (model == null) {
            state.value = old.copy(status = "Загрузите модель в разделе «Модели»")
            return
        }
        leased = true
        state.value = old.copy(busy=true, status="Подготовка…",
            turns=old.turns + Turn(true,text) + Turn(false,""))
        scope.launch {
            try {
                if (child == null) connect(model, web)
                guard()
                state.update { it.copy(status="Выполнение…") }
                val result = call("session/prompt",obj("sessionId" to session,
                    "prompt" to JSONArray().put(obj("type" to "text","text" to text))))
                val reason = result.optString("stopReason")
                synchronized(this@AgentSupervisor) {
                    guard()
                    state.update { it.copy(busy=false, status=when(reason) {
                        "end_turn" -> ""
                        "cancelled" -> "Остановлено"
                        "max_tokens" -> "Достигнут лимит токенов"
                        else -> "Ответ прерван ($reason)"
                    }) }
                }
            } catch (e: Exception) {
                val msg = if (state.value.stopping) "Задача остановлена. Сеанс закрыт."
                    else "Сеанс прерван. " + (e.message ?: "Не удалось запустить Qwen Code").take(300)
                close(msg)
            }
        }
    }

    private fun guard() {
        if (state.value.stopping) throw CancellationException("Остановка")
    }

    private suspend fun connect(model: LlamaEngine.Session, web: Boolean) {
        guard()
        val p = runtime.start(model, web)
        child = p
        scope.launch { runCatching {
            p.errorStream.use { stream ->
                val buffer = ByteArray(8192)
                while (stream.read(buffer) >= 0) Unit
            }
        } }
        inbox = p.inputStream.bufferedReader()
        out = p.outputStream.bufferedWriter()
        guard()
        val timeout = scope.launch { delay(120_000); if (session.isEmpty() && child === p) p.destroyForcibly() }
        try {
            val init = call("initialize",obj("protocolVersion" to 1,
                "clientCapabilities" to JSONObject(),
                "clientInfo" to obj("name" to "local-agent","version" to "0.2.0")))
            check(init.getInt("protocolVersion")==1) { "Несовместимая версия ACP" }
            val created = call("session/new",obj("cwd" to "/workspace","mcpServers" to JSONArray()))
            session = created.getString("sessionId")
            state.update { it.copy(connected=true) }
        } finally { timeout.cancel() }
    }

    private val writeLock = Any()
    private fun write(packet: JSONObject) = synchronized(writeLock) {
        val stream = out ?: throw IOException("Канал ACP закрыт")
        stream.write(packet.put("jsonrpc","2.0").toString())
        stream.newLine()
        stream.flush()
    }

    private suspend fun call(method: String, params: JSONObject): JSONObject {
        guard()
        val id = ++sequence
        write(obj("id" to id,"method" to method,"params" to params))
        while (true) {
            guard()
            val line = inbox?.readLine() ?: throw IOException("Qwen Code завершил работу")
            if (line.isBlank()) continue
            val packet = JSONObject(line)
            val action = packet.optString("method")
            val payload = packet.optJSONObject("params") ?: JSONObject()
            if (action.isEmpty() && packet.optInt("id",-1)==id) {
                val error = packet.optJSONObject("error")
                if (error != null) throw IOException("Ошибка ACP $method (${error.optInt("code")})")
                return packet.getJSONObject("result")
            }
            if (action=="session/update" && payload.optString("sessionId")==session) {
                event(payload.getJSONObject("update"))
            } else if (packet.has("id") && action.isNotEmpty()) {
                val requestId = packet.get("id")
                if (action=="session/request_permission" && session.isNotBlank() && payload.optString("sessionId")==session) {
                    val response = permission(payload)
                    write(obj("id" to requestId,"result" to obj("outcome" to response)))
                } else {
                    write(obj("id" to requestId,"error" to obj("code" to -32601,"message" to "Unsupported method")))
                }
            }
        }
    }

    private fun event(update: JSONObject) {
        when (update.optString("sessionUpdate")) {
            "agent_message_chunk" -> {
                val content = update.optJSONObject("content") ?: return
                if (content.optString("type")!="text") return
                val delta = content.optString("text")
                state.update { s ->
                    val last = s.turns.last()
                    s.copy(turns=s.turns.dropLast(1) + last.copy(text=last.text+delta), status="Ответ…")
                }
            }
            "tool_call", "tool_call_update" -> state.update {
                it.copy(status=update.optString("title").ifBlank { "Работа с проектом…" }.take(200))
            }
        }
    }

    private suspend fun permission(payload: JSONObject): JSONObject {
        val choices = payload.getJSONArray("options")
        val opts = (0 until choices.length()).map { choices.getJSONObject(it) }
        val tool = payload.getJSONObject("toolCall")
        val request = Approval(tool.optString("title","Действие агента"),
            tool.opt("rawInput")?.toString() ?: "", CompletableDeferred())
        synchronized(this) {
            guard()
            state.update { it.copy(approval=request) }
        }
        val allowed = try { request.answer.await() } finally { state.update { it.copy(approval=null) } }
        val kind = if (allowed) "allow_once" else "reject_once"
        val choice = opts.firstOrNull { it.optString("kind")==kind }
            ?: return obj("outcome" to "cancelled")
        return obj("outcome" to "selected","optionId" to choice.getString("optionId"))
    }

    @Synchronized fun stop() {
        val old = state.value
        if (old.stopping || !old.busy) return
        state.value = old.copy(stopping=true,status="Остановка…",approval=null)
        old.approval?.answer?.complete(false)
        val p = child ?: return
        scope.launch {
            if (session.isNotEmpty()) runCatching {
                if (child === p) write(obj("method" to "session/cancel","params" to obj("sessionId" to session)))
            }
        }
        scope.launch { delay(1500); if (child === p) p.destroyForcibly() }
    }

    @Synchronized fun newChat() {
        if (state.value.busy || state.value.stopping) return
        state.update { it.copy(busy=true,stopping=true,status="Завершение сеанса…") }
        scope.launch { close("", true) }
    }

    private fun close(message: String, clear: Boolean = false) {
        val p = child
        if (p != null) {
            p.destroy()
            if (!p.waitFor(2,TimeUnit.SECONDS)) p.destroyForcibly()
            p.waitFor()
        }
        synchronized(this) {
            child = null
            out = null
            inbox = null
            session = ""
            if (leased) models.relinquish()
            leased = false
            state.value = Conversation(turns=if (clear) emptyList() else state.value.turns, status=message)
        }
    }
}
