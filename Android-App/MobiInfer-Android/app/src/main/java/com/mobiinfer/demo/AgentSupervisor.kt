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
internal data class PlanStep(val title: String, val status: String)
internal data class ToolEvent(val id: String, val title: String, val status: String)
internal data class Conversation(
    val turns: List<Turn> = emptyList(), val busy: Boolean = false,
    val project: String = "", val selected: String = "", val connected: Boolean = false, val status: String = "",
    val plan: List<PlanStep> = emptyList(), val tools: List<ToolEvent> = emptyList(),
    val terminal: Boolean = false, val shellReady: Boolean = false,
    val approval: Approval? = null, val stopping: Boolean = false,
    val recovery: Boolean = false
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

    val files = runtime.workspace
    private val ops = Operations(runtime)
    private var restoring = false
    @Volatile private var ready = false
    init {
        state.value = Conversation(busy=true,stopping=true,status="Preparing Linux…")
        scope.launch {
            try {
                runtime.prepare()
                val message = ops.recover()
                files.release()
                ready = true
                models.relinquish()
                RuntimeLogBuffer.log("linux","Готово")
                state.value = Conversation(status=message)
            } catch (e: Exception) {
                val pending = runCatching { runtime.journal.last()?.status == "pending" }.getOrDefault(true)
                if (!pending) models.relinquish()
                RuntimeLogBuffer.log("linux","Ошибка запуска · "+e.javaClass.simpleName)
                state.value = Conversation(status=e.message ?: "Initialization failed",recovery=pending)
            }
        }
    }

    fun history() = runtime.journal.history()
    fun sessions() = ops.sessions()

    @Synchronized fun select(id: String?, directory: String) {
        if (!ready || state.value.busy) return
        session = id.orEmpty()
        state.value = Conversation(project=directory, selected=session)
    }

    @Synchronized fun undo() {
        if (!ready || state.value.busy || !models.reserve()) return
        state.update { it.copy(busy=true,stopping=true,status="Restoring…") }
        scope.launch {
            val result = runCatching {
                files.acquire()
                try { ops.undo() } finally { files.release() }
            }
            models.relinquish()
            state.update { it.copy(busy=false,stopping=false,status=result.getOrElse { e -> e.message ?: "Restore failed" }) }
        }
    }

    @Synchronized fun send(text: String, web: Boolean, project: String): Boolean {
        val old = state.value
        if (!ready || old.busy || old.stopping || text.isBlank()) return false
        if (session.isNotBlank() && project != old.project) return false
        val model = models.acquire() ?: return false
        models.resources.begin()
        RuntimeLogBuffer.log("agent","Старт · восстановление="+session.isNotEmpty())
        state.value = old.copy(busy=true, tools=emptyList(), plan=emptyList(), status="Preparing…",project=project)
        scope.launch {
            var row: TaskJournal.Entry? = null
            var acquired = false
            var outcome = "interrupted"
            var message = ""
            try {
                files.acquire()
                acquired = true
                val cwd = files.project(project)
                val prefix = if (session.isEmpty()) "" else ops.changes(session)
                val task = ops.begin(project,session.ifEmpty { null },"prompt")
                row = task
                models.prepareChat(session)
                guard()
                connect(model,web,cwd)
                guard()
                models.prepareChat(session)
                task.sessionId = session
                runtime.journal.update(task)
                guard()
                state.update { it.copy(status="Working…",selected=session,
                    turns=it.turns + Turn(true,text) + Turn(false,"")) }
                val result = call("session/prompt",obj("sessionId" to session,
                    "prompt" to JSONArray().put(obj("type" to "text","text" to prefix+text))),task.taskId)
                guard()
                outcome = when(result.optString("stopReason")) {
                    "end_turn" -> "Completed"
                    "cancelled" -> "Stopped"
                    "max_tokens" -> "Token limit reached"
                    else -> "Interrupted"
                }
            } catch (e: Exception) {
                message = if (state.value.stopping) "Stopped" else
                    (e.message ?: "Session interrupted").take(300) +
                    if (restoring) ". Start a new chat with a summary and verify files." else ""
            } finally {
                val p = child
                state.update { it.copy(stopping=true,status="Stopping…",approval=null) }
                if (!drained(p)) {
                    models.resources.shell = true
                    ready = false
                    message = "Завершение Linux не подтверждено. Требуется восстановление."
                }
                child = null
                out = null
                inbox = null
                restoring = false
                if (ready && row != null) {
                    try {
                        message = message.ifBlank { outcome } + " " + ops.finish(row,outcome)
                    } catch (e: Exception) {
                        ready = false
                        message = "Cannot verify changes. " + e.message
                    }
                }
                if (ready && acquired) files.release()
                models.resources.finish()
                RuntimeLogBuffer.log("agent","$outcome · checkpoint=$ready")
                if (ready) models.relinquish()
                state.update { it.copy(busy=false,stopping=false,connected=false,status=message,
                    selected=session,recovery=!ready) }
            }
        }
        return true
    }

    private fun drained(process: Process?): Boolean {
        if (process == null) return true
        // Only the subreaper's exit 73 confirms that no writers survived.
        return runCatching {
            runCatching { process.outputStream.close() }
            if (!process.waitFor(5,TimeUnit.SECONDS)) process.destroyForcibly()
            process.waitFor(3,TimeUnit.SECONDS) && process.exitValue() == 73
        }.getOrDefault(false)
    }

    private fun guard() {
        if (state.value.stopping) throw CancellationException("Stopping")
    }

    private suspend fun connect(model: LlamaEngine.Session, web: Boolean, cwd: String) {
        guard()
        val p = runtime.start(model, web, cwd, models.tuning(model.modelId),
            checkNotNull(models.updates.value.active))
        child = p
        p.outputStream.write(model.bearer.toByteArray(Charsets.US_ASCII))
        p.outputStream.flush()
        scope.launch { runCatching {
            p.errorStream.use { stream ->
                val buffer = ByteArray(8192)
                while (stream.read(buffer) >= 0) Unit
            }
        } }
        inbox = p.inputStream.bufferedReader()
        out = p.outputStream.bufferedWriter()
        guard()
        val timeout = scope.launch { delay(120_000); if (child === p && !state.value.connected) p.destroyForcibly() }
        try {
            val init = call("initialize",obj("protocolVersion" to 1,
                "clientCapabilities" to obj("fs" to obj("readTextFile" to false,"writeTextFile" to true)),
                "clientInfo" to obj("name" to "local-agent","version" to "0.6.0")))
            check(init.getInt("protocolVersion")==1) { "Incompatible ACP version" }
            val params = obj("cwd" to cwd,"mcpServers" to JSONArray())
            if (session.isEmpty()) {
                session = call("session/new", params).getString("sessionId")
            } else {
                restoring = true
                check(init.getJSONObject("agentCapabilities").optBoolean("loadSession")) { "Restore unsupported" }
                state.update { it.copy(turns=emptyList(),plan=emptyList()) }
                call("session/load",params.put("sessionId",session))
                restoring = false
            }
            state.update { it.copy(connected=true) }
        } finally { timeout.cancel() }
    }

    private val writeLock = Any()
    private fun write(packet: JSONObject) = synchronized(writeLock) {
        val stream = out ?: throw IOException("ACP connection closed")
        stream.write(packet.put("jsonrpc","2.0").toString())
        stream.newLine()
        stream.flush()
    }

    private suspend fun call(method: String, params: JSONObject, taskId: String? = null): JSONObject {
        guard()
        val id = ++sequence
        write(obj("id" to id,"method" to method,"params" to params))
        while (true) {
            guard()
            val line = inbox?.readLine() ?: throw IOException("Qwen Code exited")
            if (line.isBlank()) continue
            val packet = JSONObject(line)
            val action = packet.optString("method")
            val payload = packet.optJSONObject("params") ?: JSONObject()
            if (action.isEmpty() && packet.optInt("id",-1)==id) {
                val error = packet.optJSONObject("error")
                val detail = error?.optJSONObject("data")
                if (detail?.optString("errorKind") == "loop_detected" || detail?.optString("code") == "LOOP_DETECTED") {
                    val reason = detail.optString("loopReason").ifBlank { detail.optString("loopType") }
                        .ifBlank { error.optString("message") }
                    throw IOException("Qwen Code остановил повторяющиеся действия. " + reason.take(120))
                }
                if (error != null) throw IOException("ACP error in $method (${error.optInt("code")})")
                return packet.getJSONObject("result")
            }
            if (action=="session/update" && payload.optString("sessionId")==session) {
                event(payload.getJSONObject("update"))
            } else if (packet.has("id") && action.isNotEmpty()) {
                val requestId = packet.get("id")
                if (action=="fs/write_text_file" && taskId != null && session.isNotBlank() &&
                    payload.optString("sessionId")==session) {
                    guard()
                    val response = try {
                        files.writeAcp(taskId,payload)
                        models.resources.task?.edited(android.os.SystemClock.elapsedRealtime())
                        obj("id" to requestId,"result" to JSONObject())
                    } catch (e: Exception) {
                        obj("id" to requestId,"error" to obj("code" to -32000,
                            "message" to "Write refused. Re-read the UTF-8 file and check path, version and storage."))
                    }
                    write(response)
                } else if (action=="session/request_permission" && session.isNotBlank() && payload.optString("sessionId")==session) {
                    val response = permission(payload)
                    write(obj("id" to requestId,"result" to obj("outcome" to response)))
                } else {
                    write(obj("id" to requestId,"error" to obj("code" to -32601,"message" to "Unsupported method")))
                }
            }
        }
    }

    private fun event(update: JSONObject) {
        if (!restoring && update.optString("sessionUpdate") in listOf("tool_call","tool_call_update")) {
            models.resources.task?.tool(update,android.os.SystemClock.elapsedRealtime())
            val status = update.optString("status")
            if (status == "failed" || status == "completed") RuntimeLogBuffer.log("tool",status)
        }
        when (update.optString("sessionUpdate")) {
            "agent_thought_chunk" -> state.update { it.copy(status="Обдумываю…") }
            "agent_message_chunk", "user_message_chunk" -> {
                val user = update.optString("sessionUpdate") == "user_message_chunk"
                val content = update.optJSONObject("content") ?: return
                if (content.optString("type")!="text") return
                val delta = content.optString("text")
                state.update { s ->
                    val last = s.turns.lastOrNull()
                    if (last == null || last.user != user) return@update s.copy(turns=s.turns + Turn(user,delta))
                    s.copy(turns=s.turns.dropLast(1) + last.copy(text=last.text+delta), status="Responding…")
                }
            }
            "plan" -> {
                val entries = update.optJSONArray("entries") ?: return
                val tasks = (0 until entries.length()).mapNotNull { entries.optJSONObject(it) }
                val steps = tasks.map { PlanStep(it.optString("content").take(500), it.optString("status")) }
                state.update { it.copy(plan=steps) }
            }
            "tool_call", "tool_call_update" -> state.update { chat ->
                val tools = chat.tools.mergeTool(update)
                chat.copy(tools=tools, status=tools.last().title)
            }
        }
    }

    private suspend fun permission(payload: JSONObject): JSONObject {
        val choices = payload.getJSONArray("options")
        val opts = (0 until choices.length()).map { choices.getJSONObject(it) }
        val tool = payload.getJSONObject("toolCall")
        val request = Approval(tool.optString("title","Agent action"),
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
        RuntimeLogBuffer.log("agent","Остановлено пользователем")
        state.value = old.copy(stopping=true,status="Stopping…",approval=null)
        old.approval?.answer?.complete(false)
        val p = child ?: return
        scope.launch {
            if (!old.terminal && session.isNotEmpty()) runCatching {
                if (child === p) write(obj("method" to "session/cancel","params" to obj("sessionId" to session)))
            }
        }
        scope.launch {
            if (!old.terminal) delay(1500)
            if (child === p) runCatching { p.outputStream.close() }
            delay(5000)
            if (child === p && p.isAlive) p.destroyForcibly()
        }
    }

    private val console = MutableStateFlow("")
    val output = console.asStateFlow()
    private fun appendOutput(chunk: String) {
        console.update { (it + chunk).takeLast(32768) }
    }

    @Synchronized fun openShell(directory: String) {
        if (!ready || state.value.busy || !models.reserve()) return
        models.resources.shell = true
        RuntimeLogBuffer.log("terminal","Старт")
        state.update { it.copy(terminal=true, busy=true, status="Starting Bash…") }
        console.value = ""
        scope.launch {
            var acquired = false
            var row: TaskJournal.Entry? = null
            var message = "Shell closed"
            try {
                files.acquire()
                acquired = true
                val cwd = files.project(directory)
                row = ops.begin(directory, null, "terminal")
                guard()
                val process = runtime.start(null, false, cwd)
                child = process
                guard()
                state.update { it.copy(shellReady=true, status="Bash · $cwd") }
                process.inputStream.bufferedReader().use { reader ->
                    val buffer = CharArray(4096)
                    while (true) {
                        val count = reader.read(buffer)
                        if (count < 0) break
                        appendOutput(String(buffer, 0, count))
                    }
                }
            } catch (e: Exception) {
                if (!state.value.stopping) message = e.message ?: "Shell interrupted"
            } finally {
                state.update { it.copy(shellReady=false, stopping=true, status="Closing Bash…") }
                val process = child
                if (!drained(process)) {
                    ready = false
                    message = "Завершение Linux не подтверждено. Требуется восстановление."
                }
                child = null
                if (ready && row != null) {
                    runCatching { ops.finish(row, message) }.onFailure {
                        ready = false
                        message = "Cannot verify shell operation. Reboot before writing."
                    }
                }
                if (ready && acquired) files.release()
                RuntimeLogBuffer.log("terminal","Завершение · checkpoint=$ready")
                if (ready) {
                    models.resources.shell = false
                    models.relinquish()
                }
                state.update { it.copy(terminal=false, busy=false, stopping=false, status=message,recovery=!ready) }
            }
        }
    }

    private val shellWriter = Dispatchers.IO.limitedParallelism(1)
    fun writeLine(input: String) {
        val process = child ?: return
        if (!state.value.shellReady || state.value.stopping) return
        scope.launch(shellWriter) {
            if (child === process && state.value.shellReady && !state.value.stopping) {
                runCatching {
                    process.outputStream.write((input + "\n").toByteArray())
                    process.outputStream.flush()
                }.onFailure { appendOutput("\nInput closed\n") }
            }
        }
    }

    fun newChat() = select(null,"")
}

// ACP updates may omit the title or arrive for an earlier call.
internal fun List<ToolEvent>.mergeTool(update: JSONObject): List<ToolEvent> {
    val id = update.optString("toolCallId").take(160)
    val existing = lastOrNull { id.isNotEmpty() && it.id == id }
    val title = update.optString("title").take(200).ifBlank { existing?.title ?: "Project tool" }
    val status = update.optString("status").ifBlank { existing?.status ?: "pending" }
    return (filterNot { it === existing } + ToolEvent(id, title, status)).takeLast(80)
}
