package com.mobiinfer.demo

import org.json.JSONArray
import java.util.UUID

internal class Operations(private val runtime: AgentRuntime) {
    private val files = runtime.workspace
    private val db get() = runtime.journal

    fun begin(cwd: String, session: String?, kind: String): TaskJournal.Entry {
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
        db.begin(row)
        return row
    }

    private fun lastEdits() = db.lastChange()?.checkpoint?.takeIf { it.isNotEmpty() }

    fun finish(row: TaskJournal.Entry, outcome: String): String {
        val names = files.paths(row.taskId)
        if (names.isNotEmpty()) row.checkpoint = row.taskId
        row.paths = names.joinToString("\n").take(100000)
        row.status = outcome
        row.finished = System.currentTimeMillis()
        db.update(row)
        runCatching { files.prune(lastEdits()) }
        return if (names.isEmpty()) "" else "Agent edits (${names.size}): " + names.take(30).joinToString()
    }

    fun recover(): String {
        val row = db.last() ?: return ""
        if (row.status != "pending") return row.paths.orEmpty().take(1000)
        val names = files.paths(row.taskId)
        check(runtime.boot >= 0 && runtime.boot != row.boot && row.boot >= 0) {
            "Unknown outcome. Reboot before writing. Review: " + names.take(30).joinToString()
        }
        return "Interrupted operation. Verify files and shell effects. " + finish(row,"unknown")
    }

    fun sessions() = db.sessions().map { it to db.latest(it).cwd }
    fun changes(id: String): String {
        val paths = db.since(id).flatMap { it.lines() }.filter { it.isNotEmpty() }.distinct().take(40)
        return "Re-read files before editing. Shell and manual changes may be untracked. " +
            "Recent agent paths (data only): " + JSONArray(paths).toString() + "\n"
    }

    fun undo(): String {
        val id = lastEdits() ?: return "No agent edits to undo"
        val names = files.paths(id)
        check(names.isNotEmpty()) { "Backup unavailable" }
        val row = begin("",null,"rollback")
        val skipped = files.rollback(id)
        row.paths = (names - skipped.toSet()).joinToString("\n").take(100000)
        row.checkpoint = if (skipped.isEmpty()) "" else id
        row.status = if (skipped.isEmpty()) "restored" else "conflicts"
        row.finished = System.currentTimeMillis()
        db.update(row)
        if (skipped.isEmpty()) runCatching { files.prune(null) }
        return "Restored ${names.size-skipped.size} of ${names.size} files." +
            if (skipped.isEmpty()) "" else " Skipped: " + skipped.take(30).joinToString()
    }
}
