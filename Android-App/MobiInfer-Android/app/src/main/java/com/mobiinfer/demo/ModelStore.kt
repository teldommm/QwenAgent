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
    private val settings = app.getSharedPreferences("generation", 0)
    var temperature: Float = settings.getFloat("temperature", .6f)
        private set
    fun adjustTemperature(value: Float) {
        temperature = value.coerceIn(0f, 1.5f)
        settings.edit().putFloat("temperature", temperature).apply()
    }

    // Serialize JNI reads with load/unload. No bearer, prompts or request bodies leave the engine.
    suspend fun telemetry(): InferenceStats? = kotlinx.coroutines.suspendCancellableCoroutine { result ->
        worker.execute {
            if (result.isActive) result.resumeWith(Result.success(
                if (session == null) null else runCatching {
                    val json = org.json.JSONObject(engine.getLocalApiTelemetryJsonNative())
                    InferenceStats(json.getInt("total_requests"), json.getInt("last_gen_tokens"),
                        json.getDouble("last_decode_tps"), json.getInt("mem_available_mb"),
                        json.getInt("active_app") + json.getInt("active_external"))
                }.getOrNull()
            ))
        }
    }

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
                state.value = ModelState(current(), e.message ?: "Operation failed")
            } catch (e: LinkageError) {
                state.value = ModelState(current(), "Could not load the native library")
            }
        }
    }

    fun install(uri: Uri) = launch(Phase.EMPTY, "Reading folder…") {
        BundleImport(app.contentResolver, uri).install(root) {
            state.value = ModelState(Phase.BUSY, it)
        }
    }
    fun activate() = launch(Phase.READY, "Loading model…") {
        session = engine.start(app, root)
    }
    fun release() = launch(Phase.ACTIVE, "Unloading model…") {
        engine.stop()
        session = null
    }
    fun delete() = launch(Phase.READY, "Deleting local copy…") {
        val trash = File(app.filesDir, "incoming")
        BundleImport.remove(trash)
        check(root.renameTo(trash)) { "Could not move model" }
        BundleImport.remove(trash)
    }
}

internal data class InferenceStats(val requests: Int, val tokens: Int, val speed: Double, val freeMb: Int, val running: Int)
