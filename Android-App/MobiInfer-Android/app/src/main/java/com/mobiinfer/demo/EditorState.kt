package com.mobiinfer.demo

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal class EditorState(app: Application) : AndroidViewModel(app) {
    private val files = (app as LocalAgent).agent.files
    private val resolver = app.contentResolver
    var folder by mutableStateOf("")
        private set
    var path by mutableStateOf("")
        private set
    var body by mutableStateOf("")
        private set
    var original by mutableStateOf<Workspace.Document?>(null)
        private set
    var comparison by mutableStateOf<String?>(null)
        private set
    var dirty by mutableStateOf(false)
        private set
    var pending by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set
    var revision by mutableIntStateOf(0)
        private set

    fun navigate(dir: String) {
        folder=dir
        message=""
        revision++
    }

    private fun <T> io(action: () -> T, done: (T) -> Unit) {
        if (pending) return
        pending=true
        message=""
        viewModelScope.launch {
            try {
                done(withContext(Dispatchers.IO) { action() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message=e.message ?: "File operation failed"
            } finally { pending=false }
        }
    }

    fun mkdir(name: String) = io({ files.mkdir(name) }) { navigate(name) }

    fun open(name: String, checkpoint: String? = null) {
        if (dirty || pending) return
        clear()
        io({
            val doc = files.read(name)
            if (checkpoint != null) require(doc.version != null) { "File no longer exists" }
            doc to checkpoint?.let { files.originalText(it,name) }
        }) { (doc, old) ->
            path=name
            original=doc
            comparison=old
            body=doc.text
        }
    }

    fun edit(value: String) {
        if (pending || original == null) return
        val changed = value != original?.text
        try {
            files.draft(path,changed)
            dirty=changed
            body=value
            message=""
        } catch (_: IllegalStateException) { message="Writes paused" }
    }

    fun clear() {
        if (pending) return
        files.draft(path,false)
        dirty=false
        original=null
        comparison=null
        path=""
        body=""
        message=""
    }

    override fun onCleared() { files.draft(path,false) }

    fun save() {
        val name = path
        val version = original?.version
        val data = body
        io({
            files.save(name,version,data)
            files.read(name)
        }) {
            original=it
            dirty=false
            comparison=null
            message="Saved"
            revision++
        }
    }

    fun compareDisk() {
        val name = path
        io({ files.read(name) }) {
            comparison=it.text
            if (it.version != original?.version) message="Disk changed. Export your draft or reopen the file before saving."
        }
    }

    fun importText(uri: Uri, dir: String) {
        io({
            val filename = resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            } ?: error("No filename provided")
            require(filename.isNotBlank() && '/' !in filename && filename !in listOf(".","..",".git") &&
                filename.none { it.isISOControl() }) { "Invalid filename" }
            val name = relativeName(dir, filename)
            require(files.read(name).version == null) { "A file with this name already exists" }
            val data = resolver.openInputStream(uri)?.use { readTextFile(it) } ?: error("Cannot read document")
            files.save(name,null,data)
            name
        }) {
            message="Imported $it"
            revision++
        }
    }

    fun exportText(uri: Uri) {
        val data=body.toByteArray()
        io({
            resolver.openOutputStream(uri,"wt")?.use { it.write(data) } ?: error("Cannot write document")
        }) { message="Exported a copy" }
    }
}

internal fun relativeName(dir: String, item: String) = if (dir.isEmpty()) item else "$dir/$item"

internal fun readTextFile(input: InputStream): String {
    val result = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        require(result.size()+count <= 262144) { "Choose a UTF-8 file up to 256 KiB" }
        result.write(buffer,0,count)
    }
    return result.toByteArray().decodeToString(throwOnInvalidSequence=true)
}
