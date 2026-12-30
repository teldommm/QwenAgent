package com.mobiinfer.demo

import android.app.Application
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors

internal enum class Phase { EMPTY, BUSY, READY, ACTIVE }
internal data class ModelState(val phase: Phase, val message: String = "")

// Process-scoped owner. The UI can be recreated while a large import is in progress.
internal class LocalAgent : Application() {
    val models by lazy { ModelStore(this) }
    val agent by lazy { AgentSupervisor(AgentRuntime(this), models) }
}

internal class ModelStore(private val app: Application) {
    private val worker = Executors.newSingleThreadExecutor()
    private val engine = LlamaEngine()
    private val root = File(app.filesDir, "qwen4")
    private val state = MutableStateFlow(ModelState(Phase.BUSY))
    val updates = state.asStateFlow()
    @Volatile var session: LlamaEngine.Session? = null
        private set

    private fun current() = when {
        session != null -> Phase.ACTIVE
        root.isDirectory -> Phase.READY
        else -> Phase.EMPTY
    }

    init {
        worker.execute {
            runCatching { BundleImport.remove(File(app.filesDir, "incoming")) }
            state.value = ModelState(current())
        }
    }

    private var leased = false
    @Synchronized fun acquire(): LlamaEngine.Session? {
        if (leased || state.value.phase != Phase.ACTIVE) return null
        val current = session ?: return null
        leased = true
        return current
    }
    @Synchronized fun relinquish() { leased = false }

    @Synchronized
    private fun launch(from: Phase, title: String, action: () -> Unit) {
        val old = state.value
        if (leased) return
        if (old.phase != from || !state.compareAndSet(old, ModelState(Phase.BUSY, title))) return
        worker.execute {
            try {
                action()
                state.value = ModelState(current())
            } catch (e: Exception) {
                state.value = ModelState(current(), e.message ?: "Не удалось выполнить операцию")
            } catch (e: LinkageError) {
                state.value = ModelState(current(), "Не удалось подключить нативную библиотеку")
            }
        }
    }

    fun install(uri: Uri) = launch(Phase.EMPTY, "Чтение папки…") {
        BundleImport(app.contentResolver, uri).install(root) {
            state.value = ModelState(Phase.BUSY, it)
        }
    }
    fun activate() = launch(Phase.READY, "Загрузка модели…") {
        session = engine.start(app, root)
    }
    fun release() = launch(Phase.ACTIVE, "Выгрузка модели…") {
        engine.stop()
        session = null
    }
    fun delete() = launch(Phase.READY, "Удаление копии…") {
        val trash = File(app.filesDir, "incoming")
        BundleImport.remove(trash)
        check(root.renameTo(trash)) { "Не удалось переместить модель" }
        BundleImport.remove(trash)
    }
}
