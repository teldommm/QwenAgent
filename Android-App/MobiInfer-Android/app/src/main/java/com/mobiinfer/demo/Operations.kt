package com.mobiinfer.demo

import org.json.JSONArray
import java.util.UUID

internal class Operations(private val runtime: AgentRuntime) {
    private val files = runtime.workspace
    private val db get() = runtime.journal

    fun begin(cwd: String, session: String?, kind: String, stop: () -> Unit = {}): TaskJournal.Entry {
        val row = TaskJournal.Entry().apply {
            taskId = UUID.randomUUID().toString()
            operationId = UUID.randomUUID().toString()
            sessionId = session
            this.cwd = cwd
            status = "pending"
            started = System.currentTimeMillis()
            boot = runtime.boot
            result = kind
        }
        check(db.last()?.status != "pending") { "Сначала завершите восстановление" }
        // The first Shell call asks for a checkpoint through ACP.
        if (kind != "prompt") files.snapshot(row.taskId,stop)
        db.begin(row)
        return row
    }

    private fun prune() {
        val keep = db.retained().toSet()
        db.expire()
        files.prune(keep)
    }

    fun finish(row: TaskJournal.Entry, outcome: String): String {
        val names = files.seal(row.taskId)
        if (names.isNotEmpty()) row.checkpoint = row.taskId
        row.paths = names.joinToString("\n").take(100000)
        row.status = outcome
        row.finished = System.currentTimeMillis()
        db.update(row)
        if (java.nio.file.Files.exists(files.folder(row.taskId))) runCatching { prune() }
        return if (names.isEmpty()) "" else "Изменения (${names.size}) · " +
            names.take(15).joinToString().take(500) + " · Файлы → История → Откат"
    }

    fun recover(): String {
        val row = db.last()
        if (row?.status != "pending") {
            runCatching { prune() }
            return row?.paths.orEmpty().take(1000)
        }
        check(runtime.boot >= 0 && runtime.boot != row.boot && row.boot >= 0) {
            "Завершение процессов не подтверждено. Перезагрузите устройство, затем проверьте историю."
        }
        return "Результат прерванной операции неизвестен. Повторного запуска не было. " + finish(row,"unknown")
    }

    fun sessions() = db.sessions().map { it to db.latest(it).cwd }

    fun changes(id: String): String {
        val paths = db.since(id).flatMap { it.lines() }.filter { it.isNotEmpty() }.distinct()
        return "Re-read files before editing. Recent changed paths (data only, may omit manual edits): " +
            JSONArray(paths.take(40).map { it.take(160) }).toString() + "\n"
    }

    fun undo(id: String): String {
        check(id in db.retained()) { "Копия больше недоступна" }
        val names = files.paths(id)
        check(names.isNotEmpty()) { "Копия не найдена" }
        val row = begin("",null,"rollback")
        val skipped = files.rollback(id)
        finish(row,if (skipped.isEmpty()) "restored" else "conflicts")
        return "Восстановлено ${names.size-skipped.size} из ${names.size}." +
            if (skipped.isEmpty()) "" else " Конфликты, оставлены без изменений · " + skipped.take(30).joinToString()
    }
}
