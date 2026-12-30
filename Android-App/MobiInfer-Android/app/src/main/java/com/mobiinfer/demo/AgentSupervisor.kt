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
    val project: String = "", val selected: String = "", val connected: Boolean = false, val status: String = "",
    val plan: String = "",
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
                state.value = Conversation(status=message)
            } catch (e: Exception) {
                state.value = Conversation(status=e.message ?: "Initialization failed")
            }
        }
    }

    fun sessions() = ops.sessions()

    @Synchronized fun select(id: String?, directory: String) {
        if (!ready || state.value.busy) return
        session = id.orEmpty()
        state.value = Conversation(project=directory, selected=session)
    }

    @Synchronized fun undo() {
        if (!ready || state.value.busy) return
        state.update { it.copy(busy=true,stopping=true,status="Restoring…") }
        scope.launch {
            val result = runCatching {
                files.acquire()
                try { ops.undo() } finally { files.release() }
            }
            state.update { it.copy(busy=false,stopping=false,status=result.getOrElse { e -> e.message ?: "Restore failed" }) }
        }
    }

    @Synchronized fun send(text: String, web: Boolean, project: String) {
        val old = state.value
        if (!ready || old.busy || old.stopping || text.isBlank()) return
        if (session.isNotBlank() && project != old.project) return
        val model = models.acquire() ?: return
        state.value = old.copy(busy=true, status="Preparing…",project=project)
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
                connect(model,web,cwd)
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
                if (p != null) {
                    runCatching { p.outputStream.close() }
                    if (!p.waitFor(5,TimeUnit.SECONDS)) p.destroyForcibly()
                    if (p.waitFor() != 73) {
                        ready = false
                        message = "Process status unknown. Reboot before writing."
                    }
                }
                child = null
                out = null
                inbox = null
                restoring = false
                models.relinquish()
                if (ready && row != null) {
                    try {
                        message = message.ifBlank { outcome } + " " + ops.finish(row,outcome)
                    } catch (e: Exception) {
                        ready = false
                        message = "Cannot verify changes. " + e.message
                    }
                }
                if (ready && acquired) files.release()
                state.update { it.copy(busy=false,stopping=false,connected=false,status=message,selected=session) }
            }
        }
    }

    private fun guard() {
        if (state.value.stopping) throw CancellationException("Stopping")
    }

    private suspend fun connect(model: LlamaEngine.Session, web: Boolean, cwd: String) {
        guard()
        val p = runtime.start(model, web, cwd)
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
                "clientInfo" to obj("name" to "local-agent","version" to "0.2.0")))
            check(init.getInt("protocolVersion")==1) { "Incompatible ACP version" }
            val params = obj("cwd" to cwd,"mcpServers" to JSONArray())
            if (session.isEmpty()) {
                session = call("session/new", params).getString("sessionId")
            } else {
                restoring = true
                check(init.getJSONObject("agentCapabilities").optBoolean("loadSession")) { "Restore unsupported" }
                state.update { it.copy(turns=emptyList(),plan="") }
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
        when (update.optString("sessionUpdate")) {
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
                val done = tasks.count { it.optString("status") == "completed" }
                val active = tasks.firstOrNull { it.optString("status") == "in_progress" }
                    ?: tasks.firstOrNull { it.optString("status") == "pending" }
                val progress = if (tasks.isEmpty()) "" else "Plan $done/${tasks.size}" +
                    (active?.let { " · " + it.optString("content").take(160) } ?: "")
                state.update { it.copy(plan=progress) }
            }
            "tool_call", "tool_call_update" -> state.update {
                it.copy(status=update.optString("title").ifBlank { "Working on the project…" }.take(200))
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
        state.value = old.copy(stopping=true,status="Stopping…",approval=null)
        old.approval?.answer?.complete(false)
        val p = child ?: return
        scope.launch {
            if (session.isNotEmpty()) runCatching {
                if (child === p) write(obj("method" to "session/cancel","params" to obj("sessionId" to session)))
            }
        }
        scope.launch {
            delay(1500)
            if (child === p) runCatching { p.outputStream.close() }
            delay(5000)
            if (child === p && p.isAlive) p.destroyForcibly()
        }
    }

    fun newChat() = select(null,"")
}
