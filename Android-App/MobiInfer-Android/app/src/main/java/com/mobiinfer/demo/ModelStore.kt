package com.mobiinfer.demo

import android.app.ActivityManager
import android.app.Application
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors

internal enum class Phase { EMPTY, BUSY, READY, ACTIVE }
internal data class Tuning(
    val context: Int = 4096, val budget: Int = 0, val kv: String = "auto",
    val elastic: Boolean = false, val dma: Boolean = false, val snapshots: Boolean = false,
    val thinking: Boolean = false, val temperature: Float = .6f,
    val compact: Int = 0, val limit: Int = 0, val topK: Int = 0,
    val topP: Float = 0f, val minP: Float = 0f, val penalty: Float = 0f
) {
    fun sampling(): String = JSONObject().apply {
        if (limit > 0) put("max_tokens",limit)
        if (topK > 0) put("top_k",topK)
        if (topP > 0) put("top_p",topP.toDouble())
        if (minP > 0) put("min_p",minP.toDouble())
        if (penalty > 0) put("repeat_penalty",penalty.toDouble())
    }.toString()
    fun needsReload(other: Tuning) = context != other.context || budget != other.budget ||
        kv != other.kv || elastic != other.elastic || dma != other.dma ||
        snapshots != other.snapshots || thinking != other.thinking
}
internal data class ModelState(
    val phase: Phase = Phase.BUSY, val message: String = "",
    val models: List<ModelInfo> = emptyList(), val active: ModelInfo? = null,
    val preview: ModelInfo? = null, val free: Long = 0, val progress: Int? = null,
    val cancellable: Boolean = false, val actualContext: Int = 0, val backend: String = ""
)
internal class LocalAgent : Application() {
    val models by lazy { ModelStore(this) }
    val agent by lazy { AgentSupervisor(AgentRuntime(this), models) }
}

/** All filesystem and native work uses the same serial executor. Only a task can hold a lease. */
internal class ModelStore(private val app: Application) {
    private val worker = Executors.newSingleThreadExecutor()
    private val engine = LlamaEngine()
    private val directory = File(app.filesDir, "local-models")
    private val state = MutableStateFlow(ModelState())
    val updates = state.asStateFlow()
    private var installed = listOf<ModelInfo>()
    private var leased = false
    @Volatile private var session: LlamaEngine.Session? = null
    @Volatile private var signal: CancellationSignal? = null
    private var pending: Pair<LocalModelImport.Plan, ModelInfo>? = null
    private val ram = ActivityManager.MemoryInfo().also {
        app.getSystemService(ActivityManager::class.java).getMemoryInfo(it)
    }.totalMem / 1048576
    val maxBudget = (((ram - 3072) / 100) * 100).toInt().coerceAtLeast(3800)
    val autoBudget = minOf(10200, maxBudget)
    val device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} · $ram МиБ RAM"

    private fun prefs(id: String) = app.getSharedPreferences("model-$id", 0)
    fun tuning(id: String): Tuning = with(prefs(id)) {
        val old = if (id == "qwen4") app.getSharedPreferences("generation",0).getFloat("temperature",.6f) else .6f
        Tuning(getInt("context",4096), getInt("budget",0), getString("kv","auto") ?: "auto",
            getBoolean("elastic",false), getBoolean("dma",false), getBoolean("snapshots",false),
            getBoolean("thinking",false), getFloat("temperature",old),
            getInt("compact",0),getInt("limit",0),getInt("topK",0),
            getFloat("topP",0f),getFloat("minP",0f),getFloat("penalty",0f))
    }
    private fun save(id: String, t: Tuning) {
        prefs(id).edit().putInt("context",t.context).putInt("budget",t.budget)
            .putString("kv",t.kv).putBoolean("elastic",t.elastic).putBoolean("dma",t.dma)
            .putBoolean("snapshots",t.snapshots).putBoolean("thinking",t.thinking)
            .putFloat("temperature",t.temperature).putInt("compact",t.compact)
            .putInt("limit",t.limit).putInt("topK",t.topK).putFloat("topP",t.topP)
            .putFloat("minP",t.minP).putFloat("penalty",t.penalty).apply()
    }

    private fun publish(message: String = "") {
        val loaded = session
        val active = installed.find { it.id == loaded?.modelId }
        val phase = when {
            loaded != null -> Phase.ACTIVE
            installed.isEmpty() -> Phase.EMPTY
            else -> Phase.READY
        }
        state.value = ModelState(phase, message, installed, active, pending?.second,
            directory.usableSpace, actualContext = loaded?.context ?: 0, backend = loaded?.backend.orEmpty())
    }

    init {
        worker.execute {
            val errors = mutableListOf<String>()
            runCatching {
                check(directory.mkdirs() || directory.isDirectory)
                val old = File(app.filesDir,"qwen4")
                val roots = mutableListOf<File>()
                if (old.isDirectory) roots += old
                directory.listFiles().orEmpty().sortedBy { it.name }.forEach { dir ->
                    if (dir.name.startsWith(".incoming-") || dir.name.startsWith(".trash-"))
                        LocalModelImport.remove(dir)
                    else if (runCatching { UUID.fromString(dir.name).toString() == dir.name }.getOrDefault(false))
                        roots += dir
                }
                installed = roots.mapNotNull { root ->
                    runCatching { LocalModelImport.read(root) }.onFailure {
                        errors += "Не удалось прочитать ${root.name}: ${it.message}"
                    }.getOrNull()
                }
            }.onFailure { errors += it.message ?: "Ошибка хранилища" }
            publish(errors.joinToString("\n"))
        }
    }

    @Synchronized fun acquire(): LlamaEngine.Session? {
        if (leased || state.value.phase != Phase.ACTIVE || state.value.preview != null) return null
        val current = session ?: return null
        leased = true
        return current
    }
    @Synchronized fun relinquish() { leased = false }

    @Synchronized private fun launch(title: String, importing: Boolean = false,
                                     confirming: Boolean = false, action: () -> String) {
        val old = state.value
        if (leased || old.phase == Phase.BUSY || (old.preview != null) != confirming) return
        signal = if (importing) CancellationSignal() else null
        state.value = old.copy(phase=Phase.BUSY, message=title, preview=null, cancellable=importing)
        worker.execute {
            val result = try { action() }
            catch (_: OperationCanceledException) { "Импорт отменён" }
            catch (e: Exception) {
                if (signal?.isCanceled == true) "Импорт отменён" else e.message ?: "Ошибка операции"
            }
            catch (_: LinkageError) { "Не удалось загрузить библиотеку MobiInfer" }
            signal = null
            publish(result)
        }
    }

    fun inspect(uri: Uri, folder: Boolean) = launch("Проверка модели…", importing=true) {
        val token = checkNotNull(signal)
        val plan = ModelImportDocuments(app.contentResolver,token).inspect(uri,folder)
        val preview = LocalModelImport.inspect(plan,directory,token::throwIfCanceled)
        plan.checkSpace(directory.usableSpace)
        token.throwIfCanceled()
        pending = plan to preview
        ""
    }
    fun cancel() { signal?.cancel() }
    fun confirm(accept: Boolean) = launch("Импорт…", importing=accept, confirming=true) {
        val (plan, preview) = checkNotNull(pending)
        pending = null
        if (accept) {
            val token = checkNotNull(signal)
            val added = LocalModelImport.copy(directory,plan,preview,token::throwIfCanceled) { bytes ->
                val percent = (bytes.toDouble() * 100 / plan.bytes).toInt()
                if (percent != state.value.progress) state.value = state.value.copy(progress=percent,
                    message=if (percent == 100) "Проверка тензоров…" else "Копирование · $percent%")
            }
            installed = installed + added
            "Добавлено · ${added.name}"
        } else ""
    }

    private fun unload() {
        if (session != null) {
            engine.stop()
            session = null
        }
    }
    private fun load(model: ModelInfo, tuning: Tuning) {
        check(model in installed)
        require(LocalModelImport.read(model.root) == model) { "Файлы модели изменились" }
        val t = tuning.copy(context=tuning.context.coerceIn(1,model.contextLimit))
        require(t.kv in listOf("auto","f16","q8_0","tq4_0"))
        val kv = File(app.cacheDir,"kv_cache_type.pref")
        kv.writeText(t.kv)
        val snapshots = File(app.cacheDir, "snapshots-${model.id}")
        if (t.snapshots) check(snapshots.mkdirs() || snapshots.isDirectory)
        unload()
        session = engine.start(app, model.id, model.apiName, model.main.path, model.expertPath,
            if (t.budget == 0) autoBudget else t.budget.coerceIn(3800,maxBudget),
            t.context, t.elastic && model.experts != null, t.dma, t.thinking,
            snapshots.absolutePath, t.snapshots)
    }
    fun activate(model: ModelInfo) = launch("Загрузка модели…") {
        load(model,tuning(model.id))
        ""
    }
    fun configure(model: ModelInfo, t: Tuning) = launch("Применение настроек…") {
        check(model in installed)
        val old = tuning(model.id)
        if (model.id == session?.modelId && old.needsReload(t)) load(model,t)
        save(model.id,t)
        "Настройки сохранены"
    }
    fun release() = launch("Выгрузка…") { unload(); "" }
    fun clearCache() = launch("Очистка снимков…") {
        check(session != null && engine.nativeClearKvSnapshots()) { "Не удалось очистить снимки" }
        "Снимки KV удалены"
    }
    fun delete(model: ModelInfo) = launch("Удаление копии…") {
        check(model in installed && model.id != session?.modelId)
        val trash = File(directory,".trash-${UUID.randomUUID()}")
        check(model.root.renameTo(trash)) { "Не удалось удалить копию" }
        installed = installed - model
        prefs(model.id).edit().clear().apply()
        LocalModelImport.remove(trash)
        LocalModelImport.remove(File(app.cacheDir,"snapshots-${model.id}"))
        ""
    }

    fun export(uri: Uri, report: String) = launch("Запись отчёта…") {
        require(uri.scheme == "content" && report.isNotBlank())
        checkNotNull(app.contentResolver.openOutputStream(uri,"wt")).bufferedWriter().use { it.write(report) }
        "Отчёт сохранён"
    }
    fun benchmark() = launch("Тест скорости · до 64 токенов…") {
        val active = checkNotNull(session)
        benchmarkLocal(active.baseUrl,active.bearer,active.modelName)
        val data = JSONObject(engine.getLocalApiTelemetryJsonNative())
        val speed = data.optDouble("last_decode_tps",0.0)
        if (speed > 0) "Тест · %.1f ток/с".format(speed) else "Тест завершён без замера скорости"
    }

    suspend fun telemetry(): InferenceStats? = kotlinx.coroutines.suspendCancellableCoroutine { result ->
        worker.execute {
            if (result.isActive) result.resumeWith(Result.success(
                if (session == null) null else runCatching {
                    val json = JSONObject(engine.getLocalApiTelemetryJsonNative())
                    val kv = engine.nativeGetKvSnapshotStats()
                    InferenceStats(json.getInt("total_requests"), json.getInt("last_gen_tokens"),
                        json.getDouble("last_decode_tps"), json.getInt("mem_available_mb"),
                        json.getInt("active_app") + json.getInt("active_external"),
                        json.optDouble("last_prefill_tps",0.0),json.optInt("last_prompt_tokens"),
                        json.optInt("total_errors"),json.optInt("last_duration_ms"),
                        json.optInt("moe_slots_cur"),json.optInt("moe_slots_max"),
                        kv[0],kv[2], json.optJSONArray("recent")?.let { log ->
                            (log.length()-1 downTo maxOf(0,log.length()-5)).map { index ->
                                val r = log.getJSONObject(index)
                                "HTTP ${r.optInt("status")} · ${r.optInt("duration_ms")} мс · ${r.optInt("gen_tokens")} ток."
                            }
                        }.orEmpty())
                }.getOrNull()
            ))
        }
    }
}
internal data class InferenceStats(val requests: Int, val tokens: Int, val speed: Double,
    val freeMb: Int, val running: Int, val prefill: Double, val prompt: Int, val errors: Int,
    val duration: Int, val slots: Int, val maxSlots: Int, val snapshotBytes: Long,
    val snapshotCount: Long, val recent: List<String>)
